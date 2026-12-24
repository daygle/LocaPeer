#!/usr/bin/env python3
"""Report components in this repository that trail their latest stable release.

Covers the Gradle wrapper, every versioned library/plugin in the version
catalog, the Kotlin Gradle plugin version in gradle.properties, the JDK
toolchain and the commit-pinned CI actions. Pinned Maven packages, the resolved
Gradle runtime graph and CI actions are also checked against OSV advisories. Writes a Markdown report for the dependency-freshness
workflow and sets the ``outdated``, ``vulnerable`` and ``incomplete`` step
outputs; it never edits the repository.
"""

from __future__ import annotations

import argparse
import json
import math
import os
import re
import sys
import tomllib
import urllib.request
from pathlib import Path
from urllib.parse import quote

GOOGLE_MAVEN = "https://dl.google.com/android/maven2"
MAVEN_CENTRAL = "https://repo.maven.apache.org/maven2"
ADOPTIUM_RELEASES = "https://api.adoptium.net/v3/info/available_releases"
GRADLE_CURRENT = "https://services.gradle.org/versions/current"
GITHUB_API = "https://api.github.com"
OSV_QUERYBATCH = "https://api.osv.dev/v1/querybatch"
OSV_VULNERABILITY = "https://api.osv.dev/v1/vulns"
TIMEOUT_SECONDS = 30
USER_AGENT = "locapeer-dependency-freshness"
SEVERITY_ORDER = {
    "CRITICAL": 4,
    "HIGH": 3,
    "MEDIUM": 2,
    "LOW": 1,
    "UNKNOWN": 0,
}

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

# Dependencies pinned in gradle.properties instead of the catalog. The Kotlin
# Gradle plugin version lives there so -PkotlinVersion can override it (see
# settings.gradle.kts), which also keeps it out of Dependabot's reach: without
# this mapping, nothing reported it and the whole build rode on an unlooked-at
# release.
PROPERTY_COORDINATES = {
    "kotlinVersion": ("org.jetbrains.kotlin", "kotlin-gradle-plugin"),
}

USES = re.compile(
    r"uses:\s*([A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+)(?:/[^@\s]+)?"
    r"@([0-9a-fA-F]{40})\s*#\s*(v\d+\.\d+\.\d+)"
)


def fetch(url: str, token: str | None = None, data: dict | None = None) -> str:
    headers = {"User-Agent": USER_AGENT}
    body = None
    if data is not None:
        body = json.dumps(data).encode("utf-8")
        headers["Content-Type"] = "application/json"
    request = urllib.request.Request(url, data=body, headers=headers)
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


def cvss_v3_score(vector: str) -> float | None:
    """Base score for a CVSS v3.x vector, or ``None`` if it cannot be read."""
    metrics: dict[str, str] = {}
    for part in vector.split("/"):
        if ":" in part:
            key, value = part.split(":", 1)
            metrics[key] = value

    scope_changed = metrics.get("S") == "C"
    try:
        attack_vector = {"N": 0.85, "A": 0.62, "L": 0.55, "P": 0.2}[metrics["AV"]]
        attack_complexity = {"L": 0.77, "H": 0.44}[metrics["AC"]]
        privileges = (
            {"N": 0.85, "L": 0.68, "H": 0.5}
            if scope_changed
            else {"N": 0.85, "L": 0.62, "H": 0.27}
        )[metrics["PR"]]
        user_interaction = {"N": 0.85, "R": 0.62}[metrics["UI"]]
        impact_weight = {"H": 0.56, "L": 0.22, "N": 0.0}
        confidentiality = impact_weight[metrics["C"]]
        integrity = impact_weight[metrics["I"]]
        availability = impact_weight[metrics["A"]]
    except KeyError:
        return None

    iss = 1 - (1 - confidentiality) * (1 - integrity) * (1 - availability)
    if iss <= 0:
        return 0.0
    exploitability = 8.22 * attack_vector * attack_complexity * privileges * user_interaction
    if scope_changed:
        impact = 7.52 * (iss - 0.029) - 3.25 * (iss - 0.02) ** 15
    else:
        impact = 6.42 * iss
    return min(math.ceil((impact + exploitability) * 10) / 10, 10.0)


def severity_rating(score: float) -> str:
    if score >= 9.0:
        return "CRITICAL"
    if score >= 7.0:
        return "HIGH"
    if score >= 4.0:
        return "MEDIUM"
    if score > 0.0:
        return "LOW"
    return "UNKNOWN"


# OSV cannot place a version inside a GitHub Actions advisory's range: its
# ranges are ECOSYSTEM-typed with no ordering it knows, so a versioned query
# returns nothing even for a known-vulnerable tag. Actions are queried by name
# and their ranges are evaluated here instead.
VERSIONLESS_ECOSYSTEMS = {"GitHub Actions"}


def within_action_upper_bound(affected: dict, current_key: tuple[int, ...]) -> bool:
    # Some GitHub Actions ranges have only an introduction event; GitHub
    # supplies the end of that release line on the affected entry instead.
    metadata = affected.get("database_specific") or {}
    field = "last_known_affected_version_range"
    if field not in metadata:
        return True
    bound = metadata[field]
    if not isinstance(bound, str):
        raise ValueError(f"unrecognised GitHub Actions upper bound {bound!r}")
    match = re.fullmatch(r"\s*(<=?)\s*(v?[0-9]+(?:\.[0-9]+)*)\s*", bound)
    if not match:
        raise ValueError(f"unrecognised GitHub Actions upper bound {bound!r}")
    operator, version = match.groups()
    upper = version_key(version)
    return current_key <= upper if operator == "<=" else current_key < upper


def version_affected(advisory: dict, package: dict) -> bool:
    """Whether the advisory's ranges or version list cover the pinned version.

    Raises ValueError when a range boundary cannot be ordered, so a range this
    check cannot read marks the run incomplete instead of passing silently.
    """
    current = package["version"]
    current_key = version_key(current)
    for affected in advisory.get("affected") or []:
        affected_package = affected.get("package") or {}
        if (
            affected_package.get("ecosystem") != package["ecosystem"]
            or affected_package.get("name") != package["package"]
        ):
            continue
        listed = {version.lstrip("v") for version in affected.get("versions") or []}
        if current.lstrip("v") in listed:
            return True
        for range_entry in affected.get("ranges") or []:
            if range_entry.get("type") == "GIT":
                continue
            inside = False
            open_ended = False
            for event in range_entry.get("events") or []:
                if "introduced" in event:
                    introduced = event["introduced"]
                    if introduced == "0" or version_key(introduced) <= current_key:
                        inside = True
                        open_ended = True
                elif "fixed" in event:
                    open_ended = False
                    if inside and current_key >= version_key(event["fixed"]):
                        inside = False
                elif "last_affected" in event:
                    open_ended = False
                    if inside and current_key > version_key(event["last_affected"]):
                        inside = False
                elif "limit" in event:
                    open_ended = False
                    if inside and current_key >= version_key(event["limit"]):
                        inside = False
            if inside:
                if (
                    open_ended
                    and package["ecosystem"] == "GitHub Actions"
                    and not within_action_upper_bound(affected, current_key)
                ):
                    continue
                return True
    return False


def first_fixed_version(advisory: dict, package: dict) -> str | None:
    """Earliest fixed release above the pin, qualified for its publication line."""
    candidates: list[str] = []
    qualifier = version_qualifier(package["version"])
    for affected in advisory.get("affected") or []:
        affected_package = affected.get("package") or {}
        if (
            affected_package.get("ecosystem") != package["ecosystem"]
            or affected_package.get("name") != package["package"]
        ):
            continue
        for range_entry in affected.get("ranges") or []:
            for event in range_entry.get("events") or []:
                fixed = event.get("fixed")
                if not fixed:
                    continue
                fixed_qualifier = version_qualifier(fixed)
                if not fixed_qualifier:
                    # OSV sometimes records the fix without a line suffix (for
                    # example 33.7.2 for Guava); apply the pinned line's suffix.
                    fixed += qualifier
                elif fixed_qualifier != qualifier:
                    continue
                try:
                    if version_key(fixed) > version_key(package["version"]):
                        candidates.append(fixed)
                except ValueError:
                    continue
    if not candidates:
        return None
    return min(candidates, key=version_key)


def severity_for(advisory: dict) -> str:
    """Prefer the database severity; fall back to the advisory's CVSS vector."""
    database_severity = (advisory.get("database_specific") or {}).get("severity")
    if isinstance(database_severity, str):
        normalized = database_severity.strip().upper()
        if normalized == "MODERATE":
            return "MEDIUM"
        if normalized in SEVERITY_ORDER:
            return normalized
    for entry in advisory.get("severity") or []:
        vector = entry.get("score") if isinstance(entry, dict) else None
        if isinstance(vector, str) and vector.startswith("CVSS:3"):
            score = cvss_v3_score(vector)
            if score is not None:
                return severity_rating(score)
    return "UNKNOWN"


def maven_base(group: str) -> str:
    if group.startswith(("androidx.", "com.android.", "com.google.android.")):
        return GOOGLE_MAVEN
    return MAVEN_CENTRAL


def version_qualifier(version: str) -> str:
    """Suffix of a parallel publication line, such as ``-jre`` or ``-android``."""
    return version[version.index("-") :] if "-" in version else ""


def latest_maven(group: str, artifact: str, current: str) -> str:
    url = f"{maven_base(group)}/{group.replace('.', '/')}/{artifact}/maven-metadata.xml"
    versions = re.findall(r"<version>([^<]+)</version>", fetch(url))
    candidates = [version for version in versions if is_stable(version)]
    # Guava publishes parallel -jre/-android lines; stay on the current one.
    qualifier = version_qualifier(current)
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


def action_tag_commit(repo: str, tag: str, token: str | None) -> str:
    """Return the commit a tag currently points at."""
    ref = quote(tag, safe="")
    payload = json.loads(
        fetch(f"{GITHUB_API}/repos/{repo}/commits/{ref}", token)
    )
    sha = payload.get("sha")
    if not isinstance(sha, str) or not re.fullmatch(r"[0-9a-fA-F]{40}", sha):
        raise ValueError(f"no commit SHA for {repo} tag {tag}")
    return sha.lower()


def scan_vulnerabilities(packages: list[dict]) -> tuple[list[dict], list[str]]:
    """Return OSV findings for the pinned versions and any failed lookups."""
    findings: list[dict] = []
    failures: list[str] = []
    if not packages:
        return findings, failures

    queries = []
    for package in packages:
        query: dict = {
            "package": {
                "ecosystem": package["ecosystem"],
                "name": package["package"],
            }
        }
        if package["ecosystem"] not in VERSIONLESS_ECOSYSTEMS:
            query["version"] = package["version"]
        queries.append(query)
    try:
        batch = json.loads(fetch(OSV_QUERYBATCH, data={"queries": queries}))
    except Exception as error:  # noqa: BLE001 - report, keep checking
        return findings, [f"OSV vulnerability scan: {error}"]

    results = batch.get("results") if isinstance(batch, dict) else None
    if not isinstance(results, list) or len(results) != len(queries):
        return findings, ["OSV vulnerability scan: expected one result per query"]

    matches: list[tuple[dict, str]] = []
    advisory_ids: list[str] = []
    for package, result in zip(packages, results, strict=True):
        source = f"OSV vulnerability scan for {package['package']} {package['version']}"
        if not isinstance(result, dict) or not isinstance(result.get("vulns", []), list):
            failures.append(f"{source}: malformed result")
            continue
        if result.get("next_page_token"):
            failures.append(f"{source}: more results are available")
        for entry in result.get("vulns", []):
            advisory_id = entry.get("id") if isinstance(entry, dict) else None
            if not isinstance(advisory_id, str) or not advisory_id:
                failures.append(f"{source}: malformed advisory entry")
                continue
            matches.append((package, advisory_id))
            if advisory_id not in advisory_ids:
                advisory_ids.append(advisory_id)

    advisories: dict[str, dict] = {}
    for advisory_id in advisory_ids:
        try:
            advisories[advisory_id] = json.loads(
                fetch(f"{OSV_VULNERABILITY}/{advisory_id}")
            )
        except Exception as error:  # noqa: BLE001 - report, keep checking
            failures.append(f"OSV advisory {advisory_id}: {error}")

    for package, advisory_id in matches:
        advisory = advisories.get(advisory_id)
        if advisory is None:
            continue
        if package["ecosystem"] in VERSIONLESS_ECOSYSTEMS:
            try:
                if not version_affected(advisory, package):
                    continue
            except ValueError as error:
                failures.append(
                    f"OSV advisory {advisory_id} for {package['package']}: "
                    f"unreadable affected range ({error})"
                )
                continue
        findings.append(
            {
                "package": package["package"],
                "version": package["version"],
                "fixed": first_fixed_version(advisory, package),
                "severity": severity_for(advisory),
                "advisory": advisory_id,
                "aliases": advisory.get("aliases") or [],
                "summary": advisory.get("summary") or advisory.get("details") or "",
                "url": f"https://osv.dev/vulnerability/{advisory_id}",
            }
        )

    findings.sort(
        key=lambda finding: (
            -SEVERITY_ORDER.get(finding["severity"], 0),
            finding["package"].lower(),
            finding["advisory"],
        )
    )
    return findings, failures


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


def read_resolved_dependencies(path: Path) -> list[dict]:
    """Read the resolved component list written by dependency-graph.gradle."""
    packages: list[dict] = []
    for line in path.read_text(encoding="utf-8").splitlines():
        coordinate = line.strip()
        if not coordinate or coordinate.startswith("#"):
            continue
        parts = coordinate.split(":")
        if len(parts) != 3 or not all(parts):
            raise ValueError(f"malformed component {coordinate!r} in {path}")
        group, artifact, version = parts
        packages.append(
            {
                "package": f"{group}:{artifact}",
                "version": version,
                "ecosystem": "Maven",
            }
        )
    if not packages:
        raise ValueError(f"no Maven components in {path}")
    return packages


def read_pinned_actions(root: Path) -> list[dict]:
    """Return every action pin with its workflow, SHA and tag comment."""
    pins: list[dict] = []
    for workflow in sorted((root / ".github" / "workflows").glob("*.y*ml")):
        where = workflow.relative_to(root).as_posix()
        for repo, sha, tag in USES.findall(workflow.read_text(encoding="utf-8")):
            pins.append(
                {
                    "repo": repo,
                    "sha": sha.lower(),
                    "tag": tag,
                    "workflow": where,
                }
            )
    return pins


def read_pinned_properties(root: Path) -> list[dict]:
    """Return the dependency versions pinned in gradle.properties.

    A missing file or an unknown key is simply not a dependency; only the keys in
    [PROPERTY_COORDINATES] are checked.
    """
    path = root / "gradle.properties"
    if not path.exists():
        return []
    pins: list[dict] = []
    for line in path.read_text(encoding="utf-8").splitlines():
        entry = line.strip()
        if not entry or entry.startswith(("#", "!")) or "=" not in entry:
            continue
        key, _, value = entry.partition("=")
        coordinate = PROPERTY_COORDINATES.get(key.strip())
        if coordinate is None or not value.strip():
            continue
        pins.append(
            {
                "name": key.strip(),
                "version": value.strip(),
                "coordinate": coordinate,
                "where": "gradle.properties",
            }
        )
    return pins


def check(
    root: Path, token: str | None, resolved_dependencies: Path | None = None
) -> tuple[list[dict], list[dict], list[str], int]:
    outdated: list[dict] = []
    failures: list[str] = []
    packages: list[dict] = []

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
        packages.append(
            {
                "package": f"{group}:{artifact}",
                "version": current,
                "ecosystem": "Maven",
            }
        )
        try:
            latest = latest_maven(group, artifact, current)
            record(ref, current, latest, f"{group}:{artifact}")
        except Exception as error:  # noqa: BLE001 - report, keep checking
            failures.append(f"{ref} ({group}:{artifact}): {error}")

    for pin in read_pinned_properties(root):
        checked += 1
        group, artifact = pin["coordinate"]
        packages.append(
            {
                "package": f"{group}:{artifact}",
                "version": pin["version"],
                "ecosystem": "Maven",
            }
        )
        try:
            latest = latest_maven(group, artifact, pin["version"])
            record(pin["name"], pin["version"], latest, pin["where"])
        except Exception as error:  # noqa: BLE001 - report, keep checking
            failures.append(f"{pin['name']} ({group}:{artifact}): {error}")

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

    latest_actions: dict[str, str] = {}
    action_failures: set[str] = set()
    tag_commits: dict[tuple[str, str], str | Exception] = {}
    for pin in read_pinned_actions(root):
        repo = pin["repo"]
        current = pin["tag"]
        sha = pin["sha"]
        workflow = pin["workflow"]
        checked += 1
        packages.append(
            {
                "package": repo,
                "version": current,
                "ecosystem": "GitHub Actions",
            }
        )

        if repo not in latest_actions and repo not in action_failures:
            try:
                latest_actions[repo] = latest_action(repo, token)
            except Exception as error:  # noqa: BLE001 - report, keep checking
                action_failures.add(repo)
                failures.append(f"{repo}: {error}")
        if repo in latest_actions:
            record(f"CI action {repo}", current, latest_actions[repo], workflow)

        tag_key = (repo, current)
        if tag_key not in tag_commits:
            try:
                tag_commits[tag_key] = action_tag_commit(repo, current, token)
            except Exception as error:  # noqa: BLE001 - report, keep checking
                tag_commits[tag_key] = error
        actual = tag_commits[tag_key]
        if isinstance(actual, Exception):
            failures.append(
                f"Action pin {repo}@{sha} ({current}) in {workflow}: {actual}"
            )
        elif actual != sha:
            failures.append(
                f"Action pin {repo}@{sha} in {workflow}: SHA does not match "
                f"tag {current} (tag points to {actual})."
            )

    if resolved_dependencies is not None:
        try:
            packages.extend(read_resolved_dependencies(resolved_dependencies))
        except Exception as error:  # noqa: BLE001 - report, keep checking
            failures.append(f"Resolved dependency graph: {error}")

    unique_packages: dict[tuple[str, str, str], dict] = {}
    for package in packages:
        unique_packages[
            (package["ecosystem"], package["package"], package["version"])
        ] = package

    vulnerabilities, vulnerability_failures = scan_vulnerabilities(
        list(unique_packages.values())
    )
    failures.extend(vulnerability_failures)
    return outdated, vulnerabilities, failures, checked


def table_cell(value: str) -> str:
    return " ".join(str(value).split()).replace("|", "\\|")


def build_report(
    outdated: list[dict], vulnerabilities: list[dict], failures: list[str], checked: int
) -> str:
    lines = [
        "This issue is maintained automatically by the dependency-freshness "
        "workflow. Everything is compared with the latest stable release; "
        "prereleases, release candidates and preview channels are ignored. "
        "Pinned packages, the resolved Gradle runtime graph and CI actions "
        "are also checked against OSV advisories for known vulnerabilities.",
        "",
    ]
    if vulnerabilities:
        lines += [
            "## Known vulnerabilities",
            "",
            "| Package | Version | Severity | Fixed in | Advisory | Summary |",
            "| --- | --- | --- | --- | --- | --- |",
        ]
        for item in vulnerabilities:
            summary = table_cell(item["summary"])
            if len(summary) > 140:
                summary = summary[:137].rstrip() + "..."
            advisory = f"[{item['advisory']}]({item['url']})"
            if item["aliases"]:
                advisory += f" ({table_cell(', '.join(item['aliases']))})"
            fixed = table_cell(item["fixed"] or "No fix available")
            lines.append(
                f"| `{item['package']}` | {table_cell(item['version'])} "
                f"| {item['severity']} | {fixed} | {advisory} | {summary} |"
            )
        lines.append("")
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
    elif vulnerabilities:
        lines += [
            "No outdated components were found, but the known vulnerabilities "
            "above need attention.",
            "",
        ]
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
        "--github-output", help="append the step outputs to this file"
    )
    parser.add_argument(
        "--resolved-dependencies",
        help="file of resolved group:artifact:version lines to scan",
    )
    args = parser.parse_args()

    root = Path(args.repo_root).resolve()
    token = os.environ.get("GH_TOKEN") or os.environ.get("GITHUB_TOKEN")
    resolved = (
        Path(args.resolved_dependencies) if args.resolved_dependencies else None
    )
    outdated, vulnerabilities, failures, checked = check(root, token, resolved)
    report = build_report(outdated, vulnerabilities, failures, checked)

    print(report)
    if args.report:
        Path(args.report).write_text(report, encoding="utf-8")
    if args.github_output:
        with open(args.github_output, "a", encoding="utf-8") as output:
            output.write(f"outdated={'true' if outdated else 'false'}\n")
            output.write(f"vulnerable={'true' if vulnerabilities else 'false'}\n")
            output.write(f"incomplete={'true' if failures else 'false'}\n")
    return 0


if __name__ == "__main__":
    sys.exit(main())
