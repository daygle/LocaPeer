#!/usr/bin/env python3
"""Fixture-based tests for check_dependency_updates.py.

Every HTTP response comes from a fixture, so the suite runs offline.
"""

from __future__ import annotations

import contextlib
import importlib.util
import io
import json
import shutil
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
REPO_ACTION_PINS = FIXTURES / "repo-action-pins"
REPO_ACTION_MISMATCH = FIXTURES / "repo-action-mismatch"
HTTP_FIXTURES = FIXTURES / "http"
RESOLVED_DEPENDENCIES = FIXTURES / "resolved-dependencies.txt"

GITHUB_API = "https://api.github.com"
CHECKOUT_SHA = "3d3c42e5aac5ba805825da76410c181273ba90b1"
CHECKOUT_OLD_SHA = "9c091bb21b7c1c1d1991bb908d89e4e9dddfe3e0"
CHECKOUT_V7_0_1_COMMIT_URL = f"{GITHUB_API}/repos/actions/checkout/commits/v7.0.1"
CHECKOUT_V7_0_0_COMMIT_URL = f"{GITHUB_API}/repos/actions/checkout/commits/v7.0.0"
GRADLE_URL = "https://services.gradle.org/versions/current"
ADOPTIUM_URL = "https://api.adoptium.net/v3/info/available_releases"
CHECKOUT_URL = "https://api.github.com/repos/actions/checkout/releases?per_page=100"
CORE_KTX_URL = (
    "https://dl.google.com/android/maven2/androidx/core/core-ktx/maven-metadata.xml"
)
JUNIT_URL = "https://repo.maven.apache.org/maven2/junit/junit/maven-metadata.xml"
KOTLIN_URL = (
    "https://repo.maven.apache.org/maven2/org/jetbrains/kotlin"
    "/kotlin-gradle-plugin/maven-metadata.xml"
)
GUAVA_URL = "https://repo.maven.apache.org/maven2/com/google/guava/guava/maven-metadata.xml"
AGP_URL = (
    "https://dl.google.com/android/maven2/com/android/tools/build/gradle/maven-metadata.xml"
)
OSV_QUERYBATCH_URL = "https://api.osv.dev/v1/querybatch"
OSV_ADVISORY_URL = "https://api.osv.dev/v1/vulns/GHSA-aaaa-bbbb-cccc"
OSV_UNFIXED_ADVISORY_URL = "https://api.osv.dev/v1/vulns/GHSA-dddd-eeee-ffff"
OSV_OTHER_QUALIFIER_ADVISORY_URL = (
    "https://api.osv.dev/v1/vulns/GHSA-eeee-ffff-0000"
)
OSV_GUAVA_ADVISORY_URL = "https://api.osv.dev/v1/vulns/GHSA-xxph-c9ww-hj94"
OSV_TRANSITIVE_ADVISORY_URL = "https://api.osv.dev/v1/vulns/GHSA-ffff-0000-1111"


def http_fixture(name: str) -> str:
    return (HTTP_FIXTURES / name).read_text(encoding="utf-8")


def responses() -> dict[str, str]:
    return {
        GRADLE_URL: http_fixture("gradle-current.json"),
        ADOPTIUM_URL: http_fixture("adoptium.json"),
        CHECKOUT_URL: http_fixture("checkout-releases.json"),
        CHECKOUT_V7_0_1_COMMIT_URL: http_fixture("checkout-v7.0.1-commit.json"),
        CHECKOUT_V7_0_0_COMMIT_URL: http_fixture("checkout-v7.0.0-commit.json"),
        CORE_KTX_URL: http_fixture("core-ktx.xml"),
        JUNIT_URL: http_fixture("junit.xml"),
        GUAVA_URL: http_fixture("guava.xml"),
        AGP_URL: http_fixture("agp.xml"),
        OSV_QUERYBATCH_URL: http_fixture("osv-querybatch-clean.json"),
    }


def vulnerable_responses() -> dict[str, str]:
    payloads = responses()
    payloads[OSV_QUERYBATCH_URL] = http_fixture("osv-querybatch-vulnerable.json")
    payloads[OSV_ADVISORY_URL] = http_fixture("osv-GHSA-aaaa-bbbb-cccc.json")
    return payloads


def fetcher(payloads: dict[str, str], failing: set[str] | tuple = (), requests=None):
    def fetch(url: str, token: str | None = None, data: dict | None = None) -> str:
        if requests is not None:
            requests.append((url, data))
        if url in failing:
            raise OSError("simulated outage")
        try:
            return payloads[url]
        except KeyError:
            raise AssertionError(f"unexpected URL: {url}") from None

    return fetch


def run_checker(
    repo: Path, payloads: dict[str, str], failing=(), requests=None, resolved=None
):
    with mock.patch.object(checker, "fetch", fetcher(payloads, failing, requests)):
        return checker.check(repo, None, resolved)


class CheckTests(unittest.TestCase):
    def test_incomplete_osv_batch_cannot_report_a_clean_scan(self):
        payloads = responses()
        payloads[OSV_QUERYBATCH_URL] = json.dumps({"results": [{}]})

        _, vulnerabilities, failures, _ = run_checker(REPO_CLEAN, payloads)

        self.assertEqual(vulnerabilities, [])
        self.assertEqual(failures, ["OSV vulnerability scan: expected one result per query"])

    def test_empty_osv_result_is_reported_alongside_known_findings(self):
        payloads = vulnerable_responses()
        batch = json.loads(payloads[OSV_QUERYBATCH_URL])
        clean = next(i for i, result in enumerate(batch["results"]) if not result.get("vulns"))
        batch["results"][clean] = None
        payloads[OSV_QUERYBATCH_URL] = json.dumps(batch)

        _, vulnerabilities, failures, _ = run_checker(REPO_CLEAN, payloads)

        self.assertEqual(len(vulnerabilities), 1)
        self.assertEqual(len(failures), 1)
        self.assertIn("malformed result", failures[0])

    def test_osv_continuation_is_reported_alongside_known_findings(self):
        payloads = vulnerable_responses()
        batch = json.loads(payloads[OSV_QUERYBATCH_URL])
        next(result for result in batch["results"] if result.get("vulns"))["next_page_token"] = "more"
        payloads[OSV_QUERYBATCH_URL] = json.dumps(batch)

        _, vulnerabilities, failures, _ = run_checker(REPO_CLEAN, payloads)

        self.assertEqual(len(vulnerabilities), 1)
        self.assertEqual(len(failures), 1)
        self.assertIn("more results are available", failures[0])

    def test_current_repository_reports_nothing(self):
        outdated, vulnerabilities, failures, checked = run_checker(
            REPO_CLEAN, responses()
        )

        self.assertEqual(outdated, [])
        self.assertEqual(vulnerabilities, [])
        self.assertEqual(failures, [])
        self.assertEqual(checked, 7)

    def test_stale_repository_lists_every_outdated_component(self):
        outdated, vulnerabilities, failures, checked = run_checker(
            REPO_STALE, responses()
        )

        self.assertEqual(vulnerabilities, [])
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

    def test_action_pins_are_tracked_per_workflow(self):
        pins = checker.read_pinned_actions(REPO_ACTION_PINS)

        self.assertEqual(
            [
                (pin["workflow"], pin["tag"], pin["sha"])
                for pin in pins
            ],
            [
                (
                    ".github/workflows/example.yml",
                    "v7.0.1",
                    CHECKOUT_SHA,
                ),
                (
                    ".github/workflows/legacy.yml",
                    "v7.0.0",
                    CHECKOUT_OLD_SHA,
                ),
            ],
        )

        requests: list[tuple[str, dict | None]] = []
        payloads = responses()
        payloads[OSV_QUERYBATCH_URL] = json.dumps({"results": [{}] * 6})
        outdated, vulnerabilities, failures, checked = run_checker(
            REPO_ACTION_PINS, payloads, requests=requests
        )

        self.assertEqual(vulnerabilities, [])
        self.assertEqual(failures, [])
        self.assertEqual(checked, 8)
        self.assertEqual(
            [
                (item["current"], item["latest"], item["where"])
                for item in outdated
            ],
            [("v7.0.0", "v7.0.1", ".github/workflows/legacy.yml")],
        )
        batch = next(data for url, data in requests if url == OSV_QUERYBATCH_URL)
        # One query per pin, by name only: each pin's version is then matched
        # against the advisory ranges locally (see version_affected).
        checkout_queries = [
            query
            for query in batch["queries"]
            if query["package"]["name"] == "actions/checkout"
        ]
        self.assertEqual(len(checkout_queries), 2)
        self.assertTrue(all("version" not in query for query in checkout_queries))

        report = checker.build_report(outdated, vulnerabilities, failures, checked)
        self.assertIn(
            "| CI action actions/checkout | v7.0.0 | v7.0.1 "
            "| `.github/workflows/legacy.yml` |",
            report,
        )

    def test_action_pin_sha_must_match_tag_comment(self):
        outdated, vulnerabilities, failures, checked = run_checker(
            REPO_ACTION_MISMATCH, responses()
        )

        self.assertEqual(vulnerabilities, [])
        self.assertEqual(checked, 7)
        self.assertEqual(len(failures), 1)
        self.assertIn("SHA does not match tag v7.0.0", failures[0])
        self.assertIn(CHECKOUT_SHA, failures[0])
        self.assertIn(CHECKOUT_OLD_SHA, failures[0])
        self.assertIn(".github/workflows/example.yml", failures[0])

        report = checker.build_report(outdated, vulnerabilities, failures, checked)
        self.assertIn("## Could not check", report)
        self.assertIn("SHA does not match tag v7.0.0", report)

    def test_coordinates_come_from_the_catalog(self):
        catalog = checker.tomllib.loads(
            (REPO_STALE / "gradle" / "libs.versions.toml").read_text(encoding="utf-8")
        )

        coordinates = checker.catalog_coordinates(catalog)

        self.assertEqual(coordinates["agp"], ("com.android.tools.build", "gradle"))
        self.assertEqual(coordinates["coreKtx"], ("androidx.core", "core-ktx"))
        self.assertEqual(coordinates["guava"], ("com.google.guava", "guava"))

    def test_kotlin_version_in_gradle_properties_is_checked(self):
        # The Kotlin plugin version is pinned in gradle.properties, not the catalog
        # (so -PkotlinVersion can override it), and Dependabot does not read that
        # file: the checker is the only thing that reports it.
        with tempfile.TemporaryDirectory() as directory:
            repo = Path(directory) / "repo"
            shutil.copytree(REPO_CLEAN, repo)
            (repo / "gradle.properties").write_text(
                "# Kotlin Gradle plugin version (override with -PkotlinVersion).\n"
                "kotlinVersion=2.4.21\n"
                "appVersionName=1.1.45\n"
                "appVersionCode=10145\n",
                encoding="utf-8",
            )
            payloads = responses()
            payloads[KOTLIN_URL] = http_fixture("kotlin-gradle-plugin.xml")
            payloads[OSV_QUERYBATCH_URL] = json.dumps({"results": [{}] * 6})

            outdated, vulnerabilities, failures, checked = run_checker(repo, payloads)

        self.assertEqual(vulnerabilities, [])
        self.assertEqual(failures, [])
        # Seven checks as in the clean fixture, plus the property-pinned version.
        self.assertEqual(checked, 8)
        self.assertEqual(
            [
                (item["name"], item["current"], item["latest"], item["where"])
                for item in outdated
            ],
            [("kotlinVersion", "2.4.21", "2.5.0", "gradle.properties")],
        )

        report = checker.build_report(outdated, vulnerabilities, failures, checked)
        self.assertIn(
            "| kotlinVersion | 2.4.21 | 2.5.0 | `gradle.properties` |", report
        )

    def test_current_repository_with_vulnerable_package_reports_the_finding(self):
        outdated, vulnerabilities, failures, checked = run_checker(
            REPO_CLEAN, vulnerable_responses()
        )

        self.assertEqual(outdated, [])
        self.assertEqual(failures, [])
        self.assertEqual(checked, 7)
        self.assertEqual(len(vulnerabilities), 1)
        finding = vulnerabilities[0]
        self.assertEqual(finding["package"], "com.google.guava:guava")
        self.assertEqual(finding["version"], "33.8.0-jre")
        self.assertEqual(finding["severity"], "HIGH")
        # The higher fix is on the -android line and must not be proposed.
        self.assertEqual(finding["fixed"], "33.9.0-jre")
        self.assertEqual(finding["advisory"], "GHSA-aaaa-bbbb-cccc")
        self.assertEqual(finding["aliases"], ["CVE-2026-0001"])

    def test_vulnerable_report_lists_severity_and_escapes_cells(self):
        outdated, vulnerabilities, failures, checked = run_checker(
            REPO_CLEAN, vulnerable_responses()
        )

        report = checker.build_report(outdated, vulnerabilities, failures, checked)

        self.assertIn("## Known vulnerabilities", report)
        self.assertIn(
            "| `com.google.guava:guava` | 33.8.0-jre | HIGH | 33.9.0-jre "
            "| [GHSA-aaaa-bbbb-cccc](https://osv.dev/vulnerability/GHSA-aaaa-bbbb-cccc) "
            "(CVE-2026-0001) |",
            report,
        )
        self.assertIn("with a \\| pipe", report)
        self.assertIn(
            "No outdated components were found, but the known vulnerabilities above "
            "need attention.",
            report,
        )
        self.assertNotIn(
            "All checked components are on their latest stable release.", report
        )

    def test_finding_without_a_fix_reports_no_upgrade_target(self):
        payloads = responses()
        payloads[OSV_QUERYBATCH_URL] = http_fixture("osv-querybatch-unfixed.json")
        payloads[OSV_UNFIXED_ADVISORY_URL] = http_fixture(
            "osv-GHSA-dddd-eeee-ffff.json"
        )
        outdated, vulnerabilities, failures, checked = run_checker(REPO_CLEAN, payloads)

        self.assertEqual(outdated, [])
        self.assertEqual(failures, [])
        self.assertEqual(len(vulnerabilities), 1)
        self.assertIsNone(vulnerabilities[0]["fixed"])
        self.assertEqual(vulnerabilities[0]["severity"], "MEDIUM")

        report = checker.build_report(outdated, vulnerabilities, failures, checked)
        self.assertIn("| No fix available |", report)
        self.assertIn("GHSA-dddd-eeee-ffff", report)

    def test_fix_only_on_another_qualifier_line_is_not_proposed(self):
        payloads = responses()
        payloads[OSV_QUERYBATCH_URL] = http_fixture(
            "osv-querybatch-other-qualifier.json"
        )
        payloads[OSV_OTHER_QUALIFIER_ADVISORY_URL] = http_fixture(
            "osv-GHSA-eeee-ffff-0000.json"
        )
        outdated, vulnerabilities, failures, checked = run_checker(REPO_CLEAN, payloads)

        self.assertEqual(outdated, [])
        self.assertEqual(failures, [])
        self.assertEqual(len(vulnerabilities), 1)
        self.assertIsNone(vulnerabilities[0]["fixed"])

        report = checker.build_report(outdated, vulnerabilities, failures, checked)
        self.assertIn("| No fix available |", report)
        self.assertNotIn("34.0.0-android", report)

    def test_unqualified_osv_fix_is_qualified_for_the_pinned_line(self):
        payloads = responses()
        payloads[OSV_QUERYBATCH_URL] = http_fixture(
            "osv-querybatch-guava-unqualified-fix.json"
        )
        payloads[OSV_GUAVA_ADVISORY_URL] = http_fixture(
            "osv-GHSA-xxph-c9ww-hj94.json"
        )
        outdated, vulnerabilities, failures, checked = run_checker(REPO_STALE, payloads)

        self.assertEqual(failures, [])
        finding = next(
            item
            for item in vulnerabilities
            if item["advisory"] == "GHSA-xxph-c9ww-hj94"
        )
        self.assertEqual(finding["package"], "com.google.guava:guava")
        self.assertEqual(finding["version"], "32.0.0-jre")
        self.assertEqual(finding["fixed"], "33.7.2-jre")

        report = checker.build_report(outdated, vulnerabilities, failures, checked)
        self.assertIn("| 32.0.0-jre | HIGH | 33.7.2-jre |", report)
        self.assertNotIn("No fix available", report)

    def test_resolved_graph_adds_transitive_packages_to_the_scan(self):
        payloads = responses()
        payloads[OSV_QUERYBATCH_URL] = http_fixture("osv-querybatch-transitive.json")
        payloads[OSV_TRANSITIVE_ADVISORY_URL] = http_fixture(
            "osv-GHSA-ffff-0000-1111.json"
        )
        requests: list[tuple[str, dict | None]] = []
        outdated, vulnerabilities, failures, checked = run_checker(
            REPO_CLEAN,
            payloads,
            requests=requests,
            resolved=RESOLVED_DEPENDENCIES,
        )

        self.assertEqual(outdated, [])
        self.assertEqual(failures, [])
        batch = next(data for url, data in requests if url == OSV_QUERYBATCH_URL)
        self.assertEqual(len(batch["queries"]), 6)
        self.assertEqual(
            sum(
                1
                for query in batch["queries"]
                if query["package"]["name"] == "com.google.guava:guava"
            ),
            1,
        )
        self.assertIn(
            {
                "package": {
                    "ecosystem": "Maven",
                    "name": "org.apache.logging.log4j:log4j-core",
                },
                "version": "2.14.1",
            },
            batch["queries"],
        )

        finding = next(
            item
            for item in vulnerabilities
            if item["advisory"] == "GHSA-ffff-0000-1111"
        )
        self.assertEqual(finding["package"], "org.apache.logging.log4j:log4j-core")
        self.assertEqual(finding["version"], "2.14.1")
        self.assertEqual(finding["fixed"], "2.15.0")

        report = checker.build_report(outdated, vulnerabilities, failures, checked)
        self.assertIn("| 2.14.1 | HIGH | 2.15.0 |", report)

    def test_missing_resolved_graph_marks_the_run_incomplete(self):
        outdated, vulnerabilities, failures, checked = run_checker(
            REPO_CLEAN,
            responses(),
            resolved=REPO_CLEAN / "missing-resolved-dependencies.txt",
        )

        self.assertEqual(vulnerabilities, [])
        self.assertEqual(len(failures), 1)
        self.assertIn("Resolved dependency graph", failures[0])

        report = checker.build_report(outdated, vulnerabilities, failures, checked)
        self.assertIn("cannot confirm", report)

    def test_osv_scan_queries_every_pinned_maven_package_and_action(self):
        requests: list[tuple[str, dict | None]] = []
        run_checker(REPO_CLEAN, vulnerable_responses(), requests=requests)

        batch = next(data for url, data in requests if url == OSV_QUERYBATCH_URL)
        self.assertEqual(len(batch["queries"]), 5)
        self.assertIn(
            {
                "package": {
                    "ecosystem": "Maven",
                    "name": "com.google.guava:guava",
                },
                "version": "33.8.0-jre",
            },
            batch["queries"],
        )
        self.assertIn(
            {
                "package": {
                    "ecosystem": "GitHub Actions",
                    "name": "actions/checkout",
                },
            },
            batch["queries"],
        )

    def test_action_advisory_ranges_are_matched_locally(self):
        # OSV returns no match for a versioned GitHub Actions query, so actions
        # are queried by name and only advisories covering the pin are kept.
        payloads = responses()
        payloads[OSV_QUERYBATCH_URL] = http_fixture("osv-querybatch-action.json")
        for advisory in ("GHSA-act1-act1-act1", "GHSA-act2-act2-act2"):
            payloads[f"https://api.osv.dev/v1/vulns/{advisory}"] = http_fixture(
                f"osv-{advisory}.json"
            )
        _, vulnerabilities, failures, _ = run_checker(REPO_CLEAN, payloads)

        self.assertEqual(failures, [])
        self.assertEqual(
            [(v["package"], v["advisory"], v["fixed"]) for v in vulnerabilities],
            [("actions/checkout", "GHSA-act1-act1-act1", "7.0.2")],
        )

    def test_version_affected_handles_every_event_kind(self):
        package = {
            "package": "o/a",
            "version": "v2.0.0",
            "ecosystem": "GitHub Actions",
        }

        def advisory(events=None, versions=None):
            entry = {"package": {"ecosystem": "GitHub Actions", "name": "o/a"}}
            if events is not None:
                entry["ranges"] = [{"type": "ECOSYSTEM", "events": events}]
            if versions is not None:
                entry["versions"] = versions
            return {"affected": [entry]}

        affected = checker.version_affected
        self.assertTrue(affected(advisory([{"introduced": "0"}]), package))
        self.assertTrue(affected(advisory([{"introduced": "1.0.0"}, {"fixed": "2.0.1"}]), package))
        self.assertFalse(affected(advisory([{"introduced": "1.0.0"}, {"fixed": "2.0.0"}]), package))
        self.assertTrue(affected(advisory([{"introduced": "0"}, {"last_affected": "2.0.0"}]), package))
        self.assertFalse(affected(advisory([{"introduced": "2.1.0"}]), package))
        self.assertFalse(affected(advisory([{"introduced": "0"}, {"limit": "2.0.0"}]), package))
        self.assertTrue(affected(advisory(versions=["2.0.0"]), package))
        with self.assertRaises(ValueError):
            affected(advisory([{"introduced": "0"}, {"fixed": "abc"}]), package)

    def test_codeql_advisory_respects_the_older_release_line(self):
        advisory = "GHSA-vqf5-2xx6-9wfm"
        payload = http_fixture(f"osv-{advisory}.json")
        cases = {
            "v2.26.10": False,
            "v2.26.11": True,
            "v2.99.0": True,
            "v3.0.0": False,
            "v3.26.11": True,
            "v3.28.2": True,
            "v3.28.3": False,
            "v4.39.5": False,
        }
        packages = [
            {
                "package": "github/codeql-action",
                "version": version,
                "ecosystem": "GitHub Actions",
            }
            for version in cases
        ]
        batch = json.dumps({"results": [{"vulns": [{"id": advisory}]}] * len(cases)})
        with mock.patch.object(checker, "fetch", side_effect=[batch, payload]):
            findings, failures = checker.scan_vulnerabilities(packages)

        self.assertEqual(failures, [])
        self.assertEqual(
            {finding["version"] for finding in findings},
            {version for version, affected in cases.items() if affected},
        )

    def test_action_metadata_upper_bound_can_include_the_endpoint(self):
        advisory = {
            "affected": [{
                "package": {"ecosystem": "GitHub Actions", "name": "o/a"},
                "ranges": [{"type": "ECOSYSTEM", "events": [{"introduced": "1.0.0"}]}],
                "database_specific": {"last_known_affected_version_range": "<= 2.0.0"},
            }]
        }
        package = {"package": "o/a", "version": "v2.0.0", "ecosystem": "GitHub Actions"}
        self.assertTrue(checker.version_affected(advisory, package))
        self.assertFalse(checker.version_affected(advisory, {**package, "version": "v2.0.1"}))

    def test_invalid_action_upper_bound_marks_scan_incomplete(self):
        advisory = "GHSA-vqf5-2xx6-9wfm"
        payload = json.loads(http_fixture(f"osv-{advisory}.json"))
        entry = next(
            entry for entry in payload["affected"]
            if len(entry["ranges"][0]["events"]) == 1
        )
        entry["database_specific"]["last_known_affected_version_range"] = "< unknown"
        package = {
            "package": "github/codeql-action",
            "version": "v4.39.5",
            "ecosystem": "GitHub Actions",
        }
        batch = json.dumps({"results": [{"vulns": [{"id": advisory}]}]})
        with mock.patch.object(checker, "fetch", side_effect=[batch, json.dumps(payload)]):
            findings, failures = checker.scan_vulnerabilities([package])

        self.assertEqual(findings, [])
        self.assertEqual(len(failures), 1)
        self.assertIn("unreadable affected range", failures[0])

    def test_severity_uses_cvss_vector_when_database_severity_is_absent(self):
        advisory = {
            "severity": [
                {
                    "type": "CVSS_V3",
                    "score": "CVSS:3.1/AV:N/AC:L/PR:N/UI:N/S:U/C:H/I:H/A:H",
                }
            ]
        }

        self.assertEqual(checker.severity_for(advisory), "CRITICAL")
        self.assertEqual(
            checker.severity_for({"database_specific": {"severity": "MODERATE"}}),
            "MEDIUM",
        )
        self.assertEqual(checker.severity_for({}), "UNKNOWN")

    def test_total_outage_marks_the_run_incomplete(self):
        payloads = responses()
        outdated, vulnerabilities, failures, checked = run_checker(
            REPO_CLEAN, payloads, failing=set(payloads)
        )

        self.assertEqual(outdated, [])
        self.assertEqual(vulnerabilities, [])
        self.assertEqual(checked, 7)
        self.assertEqual(len(failures), 9)
        self.assertTrue(any("OSV vulnerability scan" in failure for failure in failures))

        report = checker.build_report(outdated, vulnerabilities, failures, checked)
        self.assertIn("cannot confirm", report)
        self.assertNotIn("All checked components are on their latest stable release.", report)

    def test_osv_outage_marks_the_run_incomplete(self):
        payloads = responses()
        outdated, vulnerabilities, failures, checked = run_checker(
            REPO_CLEAN, payloads, failing={OSV_QUERYBATCH_URL}
        )

        self.assertEqual(outdated, [])
        self.assertEqual(vulnerabilities, [])
        self.assertEqual(len(failures), 1)
        self.assertIn("OSV vulnerability scan", failures[0])

        report = checker.build_report(outdated, vulnerabilities, failures, checked)
        self.assertIn("## Could not check", report)
        self.assertIn("cannot confirm", report)

    def test_one_failed_lookup_does_not_claim_everything_is_current(self):
        outdated, vulnerabilities, failures, checked = run_checker(
            REPO_CLEAN, responses(), failing={JUNIT_URL}
        )

        self.assertEqual(outdated, [])
        self.assertEqual(vulnerabilities, [])
        self.assertEqual(len(failures), 1)

        report = checker.build_report(outdated, vulnerabilities, failures, checked)
        self.assertIn("## Could not check", report)
        self.assertIn("junit", report)
        self.assertNotIn("All checked components are on their latest stable release.", report)

    def test_main_writes_step_outputs_for_a_stale_repository(self):
        outputs, report = self.run_main(REPO_STALE, responses())

        self.assertEqual(
            outputs, ["outdated=true", "vulnerable=false", "incomplete=false"]
        )
        self.assertIn("| Gradle wrapper | 9.9.2 | 9.9.3 |", report)

    def test_main_writes_step_outputs_for_a_clean_repository(self):
        outputs, report = self.run_main(REPO_CLEAN, responses())

        self.assertEqual(
            outputs, ["outdated=false", "vulnerable=false", "incomplete=false"]
        )
        self.assertIn("All checked components are on their latest stable release.", report)

    def test_main_flags_vulnerabilities_without_calling_them_outdated(self):
        outputs, report = self.run_main(REPO_CLEAN, vulnerable_responses())

        self.assertEqual(
            outputs, ["outdated=false", "vulnerable=true", "incomplete=false"]
        )
        self.assertIn("## Known vulnerabilities", report)
        self.assertIn("GHSA-aaaa-bbbb-cccc", report)
        self.assertNotIn("All checked components are on their latest stable release.", report)

    def test_main_scans_resolved_dependencies(self):
        payloads = responses()
        payloads[OSV_QUERYBATCH_URL] = http_fixture("osv-querybatch-transitive.json")
        payloads[OSV_TRANSITIVE_ADVISORY_URL] = http_fixture(
            "osv-GHSA-ffff-0000-1111.json"
        )
        outputs, report = self.run_main(
            REPO_CLEAN, payloads, resolved=RESOLVED_DEPENDENCIES
        )

        self.assertEqual(
            outputs, ["outdated=false", "vulnerable=true", "incomplete=false"]
        )
        self.assertIn("log4j-core", report)

    def test_main_flags_an_incomplete_run(self):
        payloads = responses()
        outputs, report = self.run_main(
            REPO_CLEAN, payloads, failing=set(payloads)
        )

        self.assertEqual(
            outputs, ["outdated=false", "vulnerable=false", "incomplete=true"]
        )
        self.assertIn("cannot confirm", report)

    def run_main(
        self, repo: Path, payloads: dict[str, str], failing=(), resolved=None
    ):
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
            if resolved is not None:
                argv += ["--resolved-dependencies", str(resolved)]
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
