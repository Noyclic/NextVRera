import importlib.util
import pathlib
import tempfile
import unittest

path = pathlib.Path(__file__).with_name("write-android-evidence.py")
spec = importlib.util.spec_from_file_location("evidence", path)
evidence = importlib.util.module_from_spec(spec)
spec.loader.exec_module(evidence)


class TestAndroidEvidence(unittest.TestCase):
    def test_hash_and_failed_smoke_remain_distinct(self):
        with tempfile.TemporaryDirectory() as temp:
            root = pathlib.Path(temp)
            apk = root / "app-debug.apk"
            apk.write_bytes(b"same shipped bytes")
            entry = evidence.describe_apk(apk, "com.noyclic.questphonexr", "signed")
            self.assertEqual(len(entry["apk_sha256"]), 64)
            self.assertEqual(entry["size_bytes"], 18)
            result = evidence.make_record({"GITHUB_SHA": "a" * 40, "GITHUB_RUN_ID": "42",
                "GITHUB_RUN_ATTEMPT": "2", "SMOKE_OUTCOME": "failure"}, [entry], "2026-12-12T12:00:00Z")
            self.assertEqual(result["head_sha"], "a" * 40)
            self.assertEqual(result["android_emulator_smoke"], "failure")
            self.assertEqual(result["artifacts"][0]["package_id"], "com.noyclic.questphonexr")
            self.assertNotIn(str(root), str(result))

    def test_report_does_not_invent_missing_artifacts_or_pass_status(self):
        missing = pathlib.Path("/nonexistent/artifact.apk")
        self.assertIsNone(evidence.describe_apk(missing, "com.example", "runner_debug"))
        record = evidence.make_record({}, [], "2026-12-12T12:00:00Z")
        self.assertEqual(record["artifacts"], [])
        self.assertEqual(record["android_emulator_smoke"], "unknown")


if __name__ == "__main__":
    unittest.main()
