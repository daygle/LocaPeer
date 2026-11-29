#!/usr/bin/env python3
"""Report components in this repository that trail their latest stable release.

Covers the Gradle wrapper, every versioned library/plugin in the version
catalog, the JDK toolchain and the commit-pinned CI actions. Writes a Markdown
report for the dependency-freshness workflow and sets the ``outdated`` and
``incomplete`` step outputs; it never edits the repository.
"""

from __future__ import annotations

import argparse
import json
import os
import re
import sys
import tomllib
import urllib.request
from pathlib import Path

GOOGLE_MAVEN = "https://dl.google.com/android/maven2"
MAVEN_CENTRAL = "https://repo.maven.apache.org/maven2"
ADOPTIUM_RELEASES = "https://api.adoptium.net/v3/info/available_releases"
GRADLE_CURRENT = "https://services.gradle.org/versions/current"
GITHUB_API = "https://api.github.com"
TIMEOUT_SECONDS = 30
USER_AGENT = "locapeer-dependency-freshness"

# Prerelease markers used by Maven, Gradle, AndroidX and MapLibre. "globe" is
# MapLibre's date-versioned preview channel.
PRERELEASE = re.compile(
    r"(?i)(?:^|[._-])(alpha|beta|rc|snapshot|dev|pre|preview|ea|milestone|glob)\d*"
)
MILESTONE = re.compile(r"(?i)[._-]m\d+$")

# The version catalog's plugin aliases use plugin ids, which are not Maven
# coordinates. These are the artifacts whose release track the plugin follows.
PLUGIN_COORDINATES = {
    "com.android.application": ("com.android.tools.build", "gradle"),
    "com.google.dagger.hilt.android": ("com.google.dagger", "hilt-android"),
    "com.google.devtools.ksp": ("com.google.devtools.ksp", "symbol-processing-gradle-plugin"),
}

# Version keys that no catalog entry references directly (they are wired up in
# build.gradle.kts instead).
EXTRA_COORDINATES = {
    "guava": ("com.google.guava", "guava"),
}

USES = re.compile(
    r"uses:\s*([A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+)(?:/[^@\s]+)?"
    r"@[0-9a-fA-F]{40}\s*#\s*(v\d+\.\d+\.\d+)"
)


def fetch(url: str, token: str | None = None) -> str:
    request = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
    if token:
        request.add_header("Authorization", f"Bearer {token}")
    with urllib.request.urlopen(request, timeout=TIMEOUT_SECONDS) as response:
        return response.read().decode("utf-8", "replace")


def version_key(version: str) -> tuple[int, ...]:
    """Ordering key for versions; ignores quantifiers such as ``-jre``."""
    match = re.match(r"\d+(?:\.\d+)*", version.lstrip("v"))
    if not match:
        raise ValueError(f"unrecognised version {version!r}")
    return tuple(int(part) for part in match.group(0).split("."))


def is_stable(version: str) -> bool:
    return not PRERELEASE.search(version) and not MILESTONE.search(version)


def maven_base(group: str) -> str:
    if group.startswith(("androidx.", "com.android.", "com.google.android.")):
        return GOOGLE_MAVEN
    return MAVEN_CENTRAL


def latest_maven(group: str, artifact: str, current: str) -> str:
    url = f"{maven_base(group)}/{group.replace('.', '/')}/{artifact}/maven-metadata.xml"
    versions = re.findall(r"<version>([^<]+)</version>", fetch(url))
    candidates = [version for version in versions if is_stable(version)]
    # Guava publishes parallel -jre/-android lines; stay on the current one.
    if "-" in current:
        qualifier = current[current.index("-") :]
        candidates = [version for version in candidates if version.endswith(qualifier)]
    if not candidates:
        raise LookupError(f"no stable versions at {url}")
    return max(candidates, key=version_key)


def latest_action(repo: str, token: str | None) -> str:
    releases = json.loads(
        fetch(f"{GITHUB_API}/repos/{repo}/releases?per_page=100", token)
    )
    tags = [
        release["tag_name"]
        for release in releases
        if not release.get("draft")
        and not release.get("prerelease")
        and re.fullmatch(r"v\d+\.\d+\.\d+", release["tag_name"])
    ]
    if not tags:
        # Some actions only publish tags; fall back to those.
        tags = [
            tag["name"]
            for tag in json.loads(
                fetch(f"{GITHUB_API}/repos/{repo}/tags?per_page=100", token)
            )
            if re.fullmatch(r"v\d+\.\d+\.\d+", tag["name"])
        ]
    if not tags:
        raise LookupError(f"no stable release tags for {repo}")
    return max(tags, key=version_key)


def catalog_coordinates(catalog: dict) -> dict[str, tuple[str, str]]:
    coordinates: dict[str, tuple[str, str]] = {}
    for entry in (catalog.get("libraries") or {}).values():
        ref = (entry.get("version") or {}).get("ref")
        if not ref:
            continue
        if "module" in entry:
            group, artifact = entry["module"].split(":", 1)
        elif "group" in entry and "name" in entry:
            group, artifact = entry["group"], entry["name"]
        else:
            continue
        coordinates.setdefault(ref, (group, artifact))
    for entry in (catalog.get("plugins") or {}).values():
        ref = (entry.get("version") or {}).get("ref")
        coordinate = PLUGIN_COORDINATES.get(entry.get("id", ""))
        if ref and coordinate:
            coordinates.setdefault(ref, coordinate)
    for ref, coordinate in EXTRA_COORDINATES.items():
        if ref in (catalog.get("versions") or {}):
            coordinates.setdefault(ref, coordinate)
    return coordinates


def read_pinned_actions(root: Path) -> dict[str, str]:
    pinned: dict[str, str] = {}
    for workflow in sorted((root / ".github" / "workflows").glob("*.y*ml")):
        for repo, tag in USES.findall(workflow.read_text(encoding="utf-8")):
            if repo not in pinned or version_key(tag) > version_key(pinned[repo]):
                pinned[repo] = tag
    return pinned


def check(root: Path, token: str | None) -> tuple[list[dict], list[str], int]:
    outdated: list[dict] = []
    failures: list[str] = []

    def record(name: str, current: str, latest: str, where: str) -> None:
        if version_key(latest) > version_key(current):
            outdated.append(
                {"name": name, "current": current, "latest": latest, "where": where}
            )

    wrapper = (root / "gradle" / "wrapper" / "gradle-wrapper.properties").read_text(
        encoding="utf-8"
    )
    wrapper_match = re.search(r"gradle-(\d+(?:\.\d+)+)-bin\.zip", wrapper)
    if not wrapper_match:
        failures.append("Could not read the Gradle version from the wrapper properties.")
        checked = 0
    else:
        checked = 1
        try:
            latest_gradle = json.loads(fetch(GRADLE_CURRENT))["version"]
            record(
                "Gradle wrapper",
                wrapper_match.group(1),
                latest_gradle,
                "gradle/wrapper/gradle-wrapper.properties",
            )
        except Exception as error:  # noqa: BLE001 - report, keep checking
            failures.append(f"Gradle wrapper: {error}")

    catalog_path = root / "gradle" / "libs.versions.toml"
    catalog = tomllib.loads(catalog_path.read_text(encoding="utf-8"))
    coordinates = catalog_coordinates(catalog)
    for ref, current in (catalog.get("versions") or {}).items():
        checked += 1
        coordinate = coordinates.get(ref)
        if not coordinate:
            failures.append(f"{ref}: no Maven coordinate could be mapped.")
            continue
        group, artifact = coordinate
        try:
            latest = latest_maven(group, artifact, current)
            record(ref, current, latest, f"{group}:{artifact}")
        except Exception as error:  # noqa: BLE001 - report, keep checking
            failures.append(f"{ref} ({group}:{artifact}): {error}")

    jvm_properties = root / "gradle" / "gradle-daemon-jvm.properties"
    jdk_match = re.search(
        r"^toolchainVersion=(\d+)$",
        jvm_properties.read_text(encoding="utf-8"),
        re.MULTILINE,
    )
    if not jdk_match:
        failures.append("Could not read toolchainVersion from gradle-daemon-jvm.properties.")
    else:
        checked += 1
        try:
            latest_lts = json.loads(fetch(ADOPTIUM_RELEASES))["most_recent_lts"]
            record(
                "JDK toolchain (LTS)",
                jdk_match.group(1),
                str(latest_lts),
                "gradle/gradle-daemon-jvm.properties",
            )
        except Exception as error:  # noqa: BLE001 - report, keep checking
            failures.append(f"JDK toolchain: {error}")

    for repo, current in read_pinned_actions(root).items():
        checked += 1
        try:
            latest = latest_action(repo, token)
            record(f"CI action {repo}", current, latest, ".github/workflows")
        except Exception as error:  # noqa: BLE001 - report, keep checking
            failures.append(f"{repo}: {error}")

    return outdated, failures, checked


def build_report(outdated: list[dict], failures: list[str], checked: int) -> str:
    lines = [
        "This issue is maintained automatically by the dependency-freshness "
        "workflow. Everything is compared with the latest stable release; "
        "prereleases, release candidates and preview channels are ignored.",
        "",
    ]
    if outdated:
        lines += [
            "## Outdated components",
            "",
            "| Component | Current | Latest stable | Where |",
            "| --- | --- | --- | --- |",
        ]
        for item in sorted(outdated, key=lambda entry: entry["name"].lower()):
            lines.append(
                f"| {item['name']} | {item['current']} | {item['latest']} "
                f"| `{item['where']}` |"
            )
        lines.append("")
    elif failures:
        # A failed lookup can hide an update, so never claim everything is
        # current when part of the check did not complete.
        lines += [
            "No outdated components were found in the checks that completed, but "
            "some checks failed. This run cannot confirm that every component is "
            "current, so the issue stays open until a clean run.",
            "",
        ]
    else:
        lines += ["All checked components are on their latest stable release.", ""]
    lines.append(f"Checked {checked} components.")
    if failures:
        lines += ["", "## Could not check", ""]
        lines += [f"- {failure}" for failure in failures]
    return "\n".join(lines) + "\n"


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--repo-root", default=".", help="repository root to inspect")
    parser.add_argument("--report", help="write the Markdown report to this path")
    parser.add_argument(
        "--github-output", help="append the outdated step output to this file"
    )
    args = parser.parse_args()

    root = Path(args.repo_root).resolve()
    token = os.environ.get("GH_TOKEN") or os.environ.get("GITHUB_TOKEN")
    outdated, failures, checked = check(root, token)
    report = build_report(outdated, failures, checked)

    print(report)
    if args.report:
        Path(args.report).write_text(report, encoding="utf-8")
    if args.github_output:
        with open(args.github_output, "a", encoding="utf-8") as output:
            output.write(f"outdated={'true' if outdated else 'false'}\n")
            output.write(f"incomplete={'true' if failures else 'false'}\n")
    return 0


if __name__ == "__main__":
    sys.exit(main())
