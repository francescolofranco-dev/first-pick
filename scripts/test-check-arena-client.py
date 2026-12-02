#!/usr/bin/env python3
import importlib.util
import unittest
from pathlib import Path

spec = importlib.util.spec_from_file_location("check_arena_client", Path(__file__).with_name("check-arena-client.py"))
client = importlib.util.module_from_spec(spec)
spec.loader.exec_module(client)


class ArenaClientCheckTest(unittest.TestCase):
    def test_parse_version_numeric_ordering(self):
        self.assertGreater(client.parse_version("2026.65.20"), client.parse_version("2026.65.9"))
        self.assertGreater(client.parse_version("2026.65.20"), client.parse_version("2026.65.0"))
        self.assertGreater(client.parse_version("2026.66.0"), client.parse_version("2026.65.20"))
        for bad in ("", "2026", "2026.65.20-beta", "abc.1.2"):
            with self.assertRaises(ValueError):
                client.parse_version(bad)

    def test_extract_itunes_release_filters_bundle(self):
        payload = {
            "resultCount": 2,
            "results": [
                {"bundleId": "com.example.other", "version": "99.0.0"},
                {
                    "bundleId": "com.wizards.mtga",
                    "version": "2026.65.20",
                    "currentVersionReleaseDate": "2026-11-17T16:29:06Z",
                },
            ],
        }
        self.assertEqual(
            {"version": "2026.65.20", "release_date": "2026-11-17T16:29:06Z"},
            client.extract_itunes_release(payload),
        )
        with self.assertRaises(ValueError):
            client.extract_itunes_release({"results": [{"bundleId": "com.example.other", "version": "1.0.0"}]})
        with self.assertRaises(ValueError):
            client.extract_itunes_release({"results": [{"bundleId": "com.wizards.mtga", "version": "invalid"}]})

    def test_check_client_update_detects_newer_only(self):
        newer = client.check_client_update("2026.65.0", {"version": "2026.65.20", "release_date": "2026-11-17T16:29:06Z"})
        self.assertTrue(newer["update_available"])
        self.assertEqual("Arena client update: 2026.65.20", newer["issue_title"])

        equal = client.check_client_update("2026.65.20", {"version": "2026.65.20", "release_date": "2026-11-17T16:29:06Z"})
        self.assertFalse(equal["update_available"])

        older = client.check_client_update("2026.66.0", {"version": "2026.65.20", "release_date": "2026-11-17T16:29:06Z"})
        self.assertFalse(older["update_available"])

    def test_format_issue_body_contains_checklist_and_versions(self):
        result = {
            "pinned_version": "2026.65.20",
            "latest_version": "2026.66.0",
            "release_date": "2026-12-10T17:00:00Z",
            "update_available": True,
            "issue_title": "Arena client update: 2026.66.0",
        }
        body = client.format_issue_body(result, owner="francescolofranco-dev")
        self.assertIn("@francescolofranco-dev", body)
        self.assertIn("2026.65.20", body)
        self.assertIn("2026.66.0", body)
        self.assertIn("scripts/verify-arena-layout.py", body)


if __name__ == "__main__":
    unittest.main()
