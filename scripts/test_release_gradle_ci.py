import os
from pathlib import Path
import subprocess
import tempfile
import unittest

SCRIPT = Path(__file__).with_name('gradle-ci.sh')
BINARY_STORE = ("FAILURE: Build failed with an exception.\n* What went wrong:\nA problem occurred configuring root project 'teamcode'.\n"
                "> Could not resolve all dependencies for configuration 'classpath'.\n"
                "   > Problems writing to Binary store in /home/runner/.gradle/.tmp/gradle1.bin (exist: true)\n")


class GradleCiTest(unittest.TestCase):
    """scripts/gradle-ci.sh retries Gradle once on the runners' configuration-time Binary store failure, and on nothing else."""

    def run_with(self, outputs):
        """Runs the script with a fake gradlew answering `outputs` in turn as (exit status, text); returns its status and the calls."""
        with tempfile.TemporaryDirectory() as directory:
            calls = Path(directory, 'calls')
            fake = Path(directory, 'gradlew')
            cases = '\n'.join(f'  {i + 1}) printf %s {self.quote(text)}; exit {status} ;;' for i, (status, text) in enumerate(outputs))
            fake.write_text(f'#!/usr/bin/env bash\necho "$*" >> {self.quote(str(calls))}\nn=$(wc -l < {self.quote(str(calls))} | tr -d " ")\n'
                            f'case "$n" in\n{cases}\nesac\nexit 99\n')
            fake.chmod(0o755)
            result = subprocess.run([str(SCRIPT), ':app:test', '-Pa=b'], env=dict(os.environ, GRADLEW=str(fake)), capture_output=True, text=True)
            return result.returncode, calls.read_text().splitlines(), result.stdout

    @staticmethod
    def quote(text):
        return "'" + text.replace("'", "'\\''") + "'"

    def test_a_success_runs_once_with_a_stacktrace(self):
        status, calls, _ = self.run_with([(0, 'BUILD SUCCESSFUL\n')])
        self.assertEqual(0, status)
        self.assertEqual(['--stacktrace :app:test -Pa=b'], calls)

    def test_the_binary_store_failure_while_configuring_runs_it_once_more(self):
        status, calls, out = self.run_with([(1, BINARY_STORE), (0, 'BUILD SUCCESSFUL\n')])
        self.assertEqual(0, status)
        self.assertEqual(2, len(calls))
        self.assertIn('::warning::', out)
        status, calls, _ = self.run_with([(1, BINARY_STORE), (1, BINARY_STORE)])
        self.assertEqual(1, status, 'a second failure is returned, never a third attempt')
        self.assertEqual(2, len(calls))

    def test_any_other_failure_is_returned_as_is(self):
        for text in ["FAILURE: Build failed with an exception.\n* What went wrong:\nExecution failed for task ':app:test'.\n",
                     "Execution failed for task ':app:publishImage'.\n> Problems writing to Binary store in /tmp/x.bin (exist: true)\n"]:
            with self.subTest(text=text[:40]):
                status, calls, _ = self.run_with([(1, text)])
                self.assertEqual(1, status)
                self.assertEqual(1, len(calls))


if __name__ == '__main__':
    unittest.main()
