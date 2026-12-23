"""Release cache and transport regression coverage."""
from email.message import Message
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch
from urllib.error import HTTPError

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "deploy" / "apps"))
import app_releases as releases


class ReleaseCacheTest(unittest.TestCase):
    def test_conditional_refresh_reuses_verified_metadata(self):
        saved = {"version": "v4.0.1", "notes": "Fixes", "assets": {}, "etag": 'W/"abc"', "checkedAt": 20}
        with tempfile.TemporaryDirectory() as scratch:
            path = Path(scratch) / "release.json"
            releases.save(path, saved)
            with (patch.object(releases.time, "time", return_value=50),
                  patch.object(releases, "latest", return_value=None) as fetch):
                self.assertEqual(releases.get(path)["checkedAt"], 20)
                fetch.assert_not_called()
                result = releases.get(path, refresh=True)
                fetch.assert_called_once_with('W/"abc"')
                self.assertEqual(result, saved | {"checkedAt": 50})

    def test_rate_limit_blocks_forced_retries_and_preserves_cached_metadata(self):
        with tempfile.TemporaryDirectory() as scratch:
            path = Path(scratch) / "release.json"
            saved = {"version": "v4.0.1", "notes": "Fixes", "assets": {}, "etag": '"abc"', "checkedAt": 20}
            releases.save(path, saved)
            with (patch.object(releases.time, "time", return_value=50),
                  patch.object(releases, "latest", side_effect=releases.ReleaseUnavailable("rate limit", 100)) as fetch):
                self.assertEqual(releases.get(path, refresh=True)["version"], "v4.0.1")
                self.assertEqual(releases.get(path, refresh=True)["error"], "rate limit")
                fetch.assert_called_once()

    def test_http_429_supplies_retry_delay(self):
        headers = Message()
        headers["Retry-After"] = "120"
        response = HTTPError(releases.API, 429, "Too many requests", headers, None)
        with (patch.object(releases.time, "time", return_value=50),
              patch.object(releases, "build_opener") as opener):
            opener.return_value.open.side_effect = response
            with self.assertRaises(releases.ReleaseUnavailable) as limited:
                releases.latest()
        self.assertEqual(limited.exception.retry_at, 170)


if __name__ == "__main__":
    unittest.main()
