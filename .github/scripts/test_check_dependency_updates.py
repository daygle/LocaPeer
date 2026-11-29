#!/usr/bin/env python3
"""Fixture-based tests for check_dependency_updates.py.

Every HTTP response comes from a fixture, so the suite runs offline.
"""

from __future__ import annotations

import contextlib
import importlib.util
import io
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

SCRIPT = Path(__file__).with_name("check_dependency_updates.py")
_SPEC = importlib.util.spec_from_file_location("check_dependency_updates", SCRIPT)
checker = importlib.util.module_from_spec(_SPEC)
assert _SPEC.loader is not None
_SPEC.loader.exec_module(checker)

FIXTURES = Path(__file__).parent / "tests" / "fixtures"
REPO_STALE = FIXTURES / "repo-stale"
REPO_CLEAN = FIXTURES / "repo-clean"
HTTP_FIXTURES = FIXTURES / "http"

GRADLE_URL = "https://services.gradle.org/versions/current"
ADOPTIUM_URL = "https://api.adoptium.net/v3/info/available_releases"
CHECKOUT_URL = "https://api.github.com/repos/actions/checkout/releases?per_page=100"
CORE_KTX_URL = (
    "https://dl.google.com/android/maven2/androidx/core/core-ktx/maven-metadata.xml"
)
JUNIT_URL = "https://repo.maven.apache.org/maven2/junit/junit/maven-metadata.xml"
GUAVA_URL = "https://repo.maven.apache.org/maven2/com/google/guava/guava/maven-metadata.xml"
AGP_URL = (
    "https://dl.google.com/android/maven2/com/android/tools/build/gradle/maven-metadata.xml"
)


def http_fixture(name: str) -> str:
    return (HTTP_FIXTURES / name).read_text(encoding="utf-8")


def responses() -> dict[str, str]:
    return {
        GRADLE_URL: http_fixture("gradle-current.json"),
        ADOPTIUM_URL: http_fixture("adoptium.json"),
        CHECKOUT_URL: http_fixture("checkout-releases.json"),
        CORE_KTX_URL: http_fixture("core-ktx.xml"),
        JUNIT_URL: http_fixture("junit.xml"),
        GUAVA_URL: http_fixture("guava.xml"),
        AGP_URL: http_fixture("agp.xml"),
    }


def fetcher(payloads: dict[str, str], failing: set[str] | tuple = ()):
    def fetch(url: str, token: str | None = None) -> str:
        if url in failing:
            raise OSError("simulated outage")
        try:
            return payloads[url]
        except KeyError:
            raise AssertionError(f"unexpected URL: {url}") from None

    return fetch


def run_checker(repo: Path, payloads: dict[str, str], failing=()):
    with mock.patch.object(checker, "fetch", fetcher(payloads, failing)):
        return checker.check(repo, None)


class CheckTests(unittest.TestCase):
    def test_current_repository_reports_nothing(self):
        outdated, failures, checked = run_checker(REPO_CLEAN, responses())

        self.assertEqual(outdated, [])
        self.assertEqual(failures, [])
        self.assertEqual(checked, 7)

    def test_stale_repository_lists_every_outdated_component(self):
        outdated, failures, checked = run_checker(REPO_STALE, responses())

        self.assertEqual(failures, [])
        self.assertEqual(checked, 7)
        self.assertEqual(
            {item["name"]: (item["current"], item["latest"]) for item in outdated},
            {
                "Gradle wrapper": ("9.9.2", "9.9.3"),
                "JDK toolchain (LTS)": ("21", "25"),
                "agp": ("8.0.0", "8.1.0"),
                "coreKtx": ("1.9.0", "1.10.0"),
                "guava": ("32.0.0-jre", "33.8.0-jre"),
                "junit": ("4.12", "4.13.2"),
                "CI action actions/checkout": ("v7.0.0", "v7.0.1"),
            },
        )

    def test_maven_check_ignores_prereleases_and_other_qualifiers(self):
        with mock.patch.object(
            checker, "fetch", lambda url, token=None: http_fixture("guava.xml")
        ):
            latest = checker.latest_maven(
                "com.google.guava", "guava", current="32.0.0-jre"
            )

        self.assertEqual(latest, "33.8.0-jre")

    def test_action_check_uses_latest_stable_release(self):
        with mock.patch.object(
            checker, "fetch", lambda url, token=None: http_fixture("checkout-releases.json")
        ):
            latest = checker.latest_action("actions/checkout", token=None)

        self.assertEqual(latest, "v7.0.1")

    def test_coordinates_come_from_the_catalog(self):
        catalog = checker.tomllib.loads(
            (REPO_STALE / "gradle" / "libs.versions.toml").read_text(encoding="utf-8")
        )

        coordinates = checker.catalog_coordinates(catalog)

        self.assertEqual(coordinates["agp"], ("com.android.tools.build", "gradle"))
        self.assertEqual(coordinates["coreKtx"], ("androidx.core", "core-ktx"))
        self.assertEqual(coordinates["guava"], ("com.google.guava", "guava"))

    def test_total_outage_marks_the_run_incomplete(self):
        payloads = responses()
        outdated, failures, checked = run_checker(
            REPO_CLEAN, payloads, failing=set(payloads)
        )

        self.assertEqual(outdated, [])
        self.assertEqual(checked, 7)
        self.assertEqual(len(failures), 7)

        report = checker.build_report(outdated, failures, checked)
        self.assertIn("cannot confirm", report)
        self.assertNotIn("All checked components are on their latest stable release.", report)

    def test_one_failed_lookup_does_not_claim_everything_is_current(self):
        outdated, failures, checked = run_checker(
            REPO_CLEAN, responses(), failing={JUNIT_URL}
        )

        self.assertEqual(outdated, [])
        self.assertEqual(len(failures), 1)

        report = checker.build_report(outdated, failures, checked)
        self.assertIn("## Could not check", report)
        self.assertIn("junit", report)
        self.assertNotIn("All checked components are on their latest stable release.", report)

    def test_main_writes_step_outputs_for_a_stale_repository(self):
        outputs, report = self.run_main(REPO_STALE, responses())

        self.assertEqual(outputs, ["outdated=true", "incomplete=false"])
        self.assertIn("| Gradle wrapper | 9.9.2 | 9.9.3 |", report)

    def test_main_writes_step_outputs_for_a_clean_repository(self):
        outputs, report = self.run_main(REPO_CLEAN, responses())

        self.assertEqual(outputs, ["outdated=false", "incomplete=false"])
        self.assertIn("All checked components are on their latest stable release.", report)

    def test_main_flags_an_incomplete_run(self):
        payloads = responses()
        outputs, report = self.run_main(
            REPO_CLEAN, payloads, failing=set(payloads)
        )

        self.assertEqual(outputs, ["outdated=false", "incomplete=true"])
        self.assertIn("cannot confirm", report)

    def run_main(self, repo: Path, payloads: dict[str, str], failing=()):
        with tempfile.TemporaryDirectory() as directory:
            output = Path(directory) / "output"
            report = Path(directory) / "report.md"
            argv = [
                "checker",
                "--repo-root",
                str(repo),
                "--github-output",
                str(output),
                "--report",
                str(report),
            ]
            with mock.patch.object(checker, "fetch", fetcher(payloads, failing)), \
                    mock.patch.object(sys, "argv", argv), \
                    contextlib.redirect_stdout(io.StringIO()):
                checker.main()

            return (
                output.read_text(encoding="utf-8").splitlines(),
                report.read_text(encoding="utf-8"),
            )


if __name__ == "__main__":
    unittest.main()
