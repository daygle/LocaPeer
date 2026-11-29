"""Regression tests for the resolved dependency graph task."""

import os
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

SCRIPTS = Path(__file__).resolve().parent
ROOT = SCRIPTS.parents[1]
FIXTURE = SCRIPTS / "tests" / "fixtures" / "gradle-unresolved"
INIT_SCRIPT = SCRIPTS / "dependency-graph.gradle"
JAVA_AVAILABLE = shutil.which("java") or os.environ.get("JAVA_HOME")


@unittest.skipUnless(JAVA_AVAILABLE, "requires a JDK")
class ResolvedDependencyGraphTests(unittest.TestCase):
    def test_unresolved_dependency_fails_the_graph(self):
        with tempfile.TemporaryDirectory(ignore_cleanup_errors=True) as temp:
            project = Path(temp) / "fixture"
            shutil.copytree(FIXTURE, project)
            gradlew = ROOT / ("gradlew.bat" if os.name == "nt" else "gradlew")
            command = (
                [str(gradlew)]
                if os.name == "nt"
                else ["sh", str(gradlew)]
            )
            result = subprocess.run(
                command
                + [
                    "-p",
                    str(project),
                    "--offline",
                    "--no-daemon",
                    "--no-configuration-cache",
                    "--init-script",
                    str(INIT_SCRIPT),
                    "writeResolvedDependencies",
                    "--console=plain",
                ],
                cwd=ROOT,
                capture_output=True,
                text=True,
                timeout=300,
            )

            output = result.stdout + result.stderr
            self.assertNotEqual(result.returncode, 0, output)
            self.assertIn("Could not resolve runtime classpaths:", output)
            self.assertIn(
                "unresolved dependencies: com.example:absent:1.0", output
            )
            self.assertNotIn("BUILD SUCCESSFUL", output)
            self.assertFalse(
                (project / "app" / "build" / "resolved-dependencies.txt").exists(),
                output,
            )
