"""Optional real systemd detach test on disposable user-level state."""

import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import time
import unittest
import uuid


LAUNCH = """
import subprocess, sys, time
unit, python, worker, directory, operation = sys.argv[1:]
subprocess.run(["/usr/bin/systemd-run", "--user", "--quiet", "--collect",
                "--service-type=exec", "--unit=" + unit, python, "-c", worker,
                directory, operation], check=True, timeout=10)
print(operation, flush=True)
time.sleep(30)
"""

WORK = """
import json, pathlib, sys, time
folder = pathlib.Path(sys.argv[1])
deadline = time.monotonic() + 15
while not (folder / "release").is_file() and time.monotonic() < deadline:
    time.sleep(.05)
if (folder / "release").is_file():
    pending = folder / "result.pending"
    pending.write_text(json.dumps({"id": sys.argv[2], "status": "succeeded"}))
    pending.replace(folder / "result.json")
"""


@unittest.skipUnless(os.environ.get("NEXORA_TEST_USER_SYSTEMD") == "1", "Opt in to the disposable systemd fixture")
class SystemdDetachTest(unittest.TestCase):
    def test_worker_finishes_after_the_submitter_terminates(self):
        identifier = uuid.uuid4().hex
        unit = "nexora-test-background-" + identifier
        with tempfile.TemporaryDirectory() as scratch:
            folder = Path(scratch)
            with subprocess.Popen([sys.executable, "-c", LAUNCH, unit, sys.executable, WORK, scratch, identifier],
                                  stdout=subprocess.PIPE, text=True) as launcher:
                try:
                    self.assertEqual(launcher.stdout.readline().strip(), identifier)
                    launcher.terminate()
                    launcher.wait(timeout=5)
                    self.assertNotEqual(launcher.returncode, 0)
                    (folder / "release").touch()
                    result = folder / "result.json"
                    for _ in range(100):
                        if result.is_file() and result.stat().st_size:
                            break
                        time.sleep(.05)
                    self.assertEqual(json.loads(result.read_text()), {"id": identifier, "status": "succeeded"})
                finally:
                    if launcher.poll() is None:
                        launcher.terminate()
                    subprocess.run(["/usr/bin/systemctl", "--user", "stop", unit], capture_output=True, check=False,
                                   timeout=5)


if __name__ == "__main__":
    unittest.main()
