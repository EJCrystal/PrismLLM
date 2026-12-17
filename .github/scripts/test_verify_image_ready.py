import copy
import io
import json
from pathlib import Path
import runpy
import subprocess
import unittest
from unittest.mock import patch

import notify_image_ready as notification
import verify_image_ready as receiver


SOURCE_SHA = "a" * 40
DIGEST = "sha256:" + "b" * 64
ROOT = Path(__file__).resolve().parents[2]


class ReceiverTests(unittest.TestCase):
    def setUp(self):
        self.metadata = {
            "event": "prism_image",
            "action": "available",
            "repository": receiver.REPOSITORY,
            "number": 355,
            "headSha": SOURCE_SHA,
            "conclusion": f"prism-image-v1:1234:1:{DIGEST}",
            "deliveryId": "delivery",
            "receivedAt": 1797465600000,
        }
        self.pull_request = {
            "number": 355,
            "merged": True,
            "merged_at": "2026-12-16T12:46:26Z",
            "merge_commit_sha": SOURCE_SHA,
            "base": {"ref": "main", "repo": {"full_name": receiver.REPOSITORY}},
        }
        self.run = {
            "id": 1234,
            "run_attempt": 1,
            "repository": {"full_name": receiver.REPOSITORY},
            "head_repository": {"full_name": receiver.REPOSITORY},
            "path": ".github/workflows/publish-image.yml",
            "event": "workflow_run",
            "head_branch": "main",
            "head_sha": SOURCE_SHA,
            "status": "in_progress",
            "conclusion": None,
        }
        self.job = {
            "name": "Build and publish image",
            "run_id": 1234,
            "head_sha": SOURCE_SHA,
            "status": "in_progress",
            "conclusion": None,
            "steps": [
                {"name": "Verify source and successful CI", "status": "completed", "conclusion": "success"},
                {"name": "Build and push image", "status": "completed", "conclusion": "success"},
                {"name": "Notify Cindy after verifying the published image", "status": "in_progress", "conclusion": None},
            ],
        }
        self.run_path = f"repos/{receiver.REPOSITORY}/actions/runs/1234/attempts/1"

    def github(self, path):
        if path == f"repos/{receiver.REPOSITORY}/git/ref/heads/main":
            return {"object": {"sha": SOURCE_SHA}}
        if path == f"repos/{receiver.REPOSITORY}/pulls/355":
            return self.pull_request
        if path == self.run_path:
            return self.run
        if path == f"{self.run_path}/jobs?per_page=100":
            return {"total_count": 1, "jobs": [self.job]}
        self.fail(f"Unexpected GitHub request: {path}")

    def verify(self, github=None):
        with (
            patch.object(receiver, "github", side_effect=github or self.github),
            patch.object(notification, "github", side_effect=github or self.github),
        ):
            return receiver.verify_event(self.metadata)

    def test_sender_round_trip_through_github_preset_fields(self):
        targets = []
        for attempt in (1, 2):
            body, delivery = notification.notification_payload(
                receiver.REPOSITORY, SOURCE_SHA, receiver.IMAGE, DIGEST, 355, 1234, attempt
            )
            payload = json.loads(body)
            metadata = {
                "event": notification.EVENT,
                "deliveryId": delivery,
                "action": payload["action"],
                "repository": payload["repository"]["full_name"],
                "number": payload["pull_request"]["number"],
                "headSha": payload["check_suite"]["head_sha"],
                "conclusion": payload["check_suite"]["conclusion"],
            }
            self.assertTrue(all(len(value) <= 200 for value in metadata.values() if isinstance(value, str)))
            targets.append(receiver.parse_event(metadata))
        self.assertEqual(targets[0]["deployment_key"], targets[1]["deployment_key"])
        self.assertEqual(targets[0]["digest"], DIGEST)
        self.assertEqual(targets[1]["run_attempt"], 2)
        self.assertEqual(targets[0]["tag"], f"sha-{SOURCE_SHA}")

    def test_largest_supported_publication_reference_survives_field_limit(self):
        self.metadata["conclusion"] = f"prism-image-v1:{'9' * 20}:{'9' * 20}:{DIGEST}"
        self.assertLessEqual(len(self.metadata["conclusion"]), 200)
        self.assertEqual(receiver.parse_event(self.metadata)["run_id"], int("9" * 20))

    def test_missing_or_malformed_metadata_fails_before_api_access(self):
        variants = [None, [], {}, {"event": "pull_request"}]
        for field, value in (
            ("event", "pull_request"), ("action", "closed"),
            ("repository", "attacker/repository"),
            ("number", True), ("number", "355"), ("number", 0),
            ("number", 1.5), ("number", 9007199254740992),
            ("headSha", "A" * 40), ("headSha", "main; deploy"),
            ("conclusion", f"prism-image-v2:1234:1:{DIGEST}"),
            ("conclusion", f"prism-image-v1:01234:1:{DIGEST}"),
            ("conclusion", f"prism-image-v1:1234:0:{DIGEST}"),
            ("conclusion", f"prism-image-v1:{'1' * 21}:1:{DIGEST}"),
            ("conclusion", f"prism-image-v1:1234:1:{DIGEST[:-1]}"),
            ("conclusion", {"run_id": 1234}),
        ):
            variants.append({**self.metadata, field: value})
        for field in ("event", "action", "repository", "number", "headSha", "conclusion"):
            variants.append({key: value for key, value in self.metadata.items() if key != field})
        for metadata in variants:
            with self.subTest(metadata=metadata), patch.object(receiver, "github") as api:
                with self.assertRaises(notification.NotificationError):
                    receiver.verify_event(metadata)
                api.assert_not_called()

    def test_target_paths_are_fixed_and_unrecognized_payload_fields_cannot_override_them(self):
        self.metadata.update({
            "repository": receiver.REPOSITORY.upper(),
            "image": "ghcr.io/attacker/image",
            "host": "attacker",
            "workflow": {"path": "untrusted.yml"},
            "deployment_key": "untrusted",
        })
        result = self.verify()
        self.assertEqual(result["status"], "github_verified")
        self.assertEqual(result["image"], receiver.IMAGE)
        self.assertEqual(result["repository"], receiver.REPOSITORY)
        self.assertEqual(result["deployment_key"], f"{receiver.REPOSITORY.lower()}:{SOURCE_SHA}@{DIGEST}")

    def test_in_progress_publication_is_accepted_after_source_and_build_succeed(self):
        result = self.verify()
        self.assertEqual(result["status"], "github_verified")
        self.assertEqual(result["pr_number"], 355)
        self.assertEqual(result["sha"], SOURCE_SHA)

    def test_successful_retry_and_completed_manual_publication_are_accepted(self):
        self.run.update({"event": "workflow_dispatch", "status": "completed", "conclusion": "success"})
        self.job.update({"status": "completed", "conclusion": "success"})
        self.job["steps"][1]["conclusion"] = "failure"
        self.job["steps"].append({"name": "Retry build and push image", "status": "completed", "conclusion": "success"})
        self.assertEqual(self.verify()["status"], "github_verified")

    def test_unmerged_or_mismatched_pr_is_skipped(self):
        variants = [
            {"merged": False}, {"merged_at": None}, {"merge_commit_sha": "c" * 40},
            {"base": {"ref": "release", "repo": {"full_name": receiver.REPOSITORY}}},
            {"base": {"ref": "main", "repo": {"full_name": "other/repo"}}},
        ]
        original = copy.deepcopy(self.pull_request)
        for changes in variants:
            with self.subTest(changes=changes), patch.object(receiver, "verify_publication") as publication:
                self.pull_request = {**copy.deepcopy(original), **changes}
                with self.assertRaises(receiver.SkipDeployment):
                    self.verify()
                publication.assert_not_called()

    def test_stale_main_and_main_advancing_during_verification_are_skipped(self):
        for advance_after in (0, 1):
            reads = 0

            def github(path):
                nonlocal reads
                if path.endswith("git/ref/heads/main"):
                    reads += 1
                    return {"object": {"sha": SOURCE_SHA if reads <= advance_after else "c" * 40}}
                return self.github(path)

            with self.subTest(advance_after=advance_after), self.assertRaises(receiver.SkipDeployment):
                self.verify(github)

    def test_run_identity_repository_workflow_and_result_mismatches_fail_without_retry(self):
        variants = [
            {"id": 9999}, {"run_attempt": 2},
            {"repository": {"full_name": "other/repo"}},
            {"head_repository": {"full_name": "other/repo"}},
            {"path": ".github/workflows/ci.yml"}, {"event": "pull_request"},
            {"head_branch": "release"}, {"head_sha": "c" * 40},
            {"status": "queued"}, {"conclusion": "failure"},
            {"status": "completed", "conclusion": None},
            {"status": "completed", "conclusion": "cancelled"},
        ]
        original = copy.deepcopy(self.run)
        for changes in variants:
            self.run = {**copy.deepcopy(original), **changes}
            with self.subTest(changes=changes), patch.object(receiver.time, "sleep") as sleep:
                with self.assertRaises(notification.NotificationError):
                    self.verify()
                sleep.assert_not_called()

    def test_completed_run_requires_matching_job_successful_source_and_successful_build(self):
        self.run.update({"status": "completed", "conclusion": "success"})
        variants = [
            {"name": "Unrelated job"}, {"run_id": 9999}, {"head_sha": "c" * 40},
            {"conclusion": "failure"}, {"steps": []},
            {"steps": [self.job["steps"][0]]},
            {"steps": [self.job["steps"][1]]},
            {"steps": [{**step, "conclusion": "failure"} for step in self.job["steps"]]},
            {"steps": [{**step, "status": "in_progress"} for step in self.job["steps"]]},
        ]
        original = copy.deepcopy(self.job)
        for changes in variants:
            self.job = {**copy.deepcopy(original), **changes}
            with self.subTest(changes=changes), patch.object(receiver.time, "sleep") as sleep:
                with self.assertRaises(notification.NotificationError):
                    self.verify()
                sleep.assert_not_called()

    def test_missing_or_incomplete_job_evidence_fails_closed(self):
        for result in ({"total_count": 2, "jobs": [self.job]}, {"total_count": 0, "jobs": []}):
            self.run.update({"status": "completed", "conclusion": "success"})
            with (
                self.subTest(result=result),
                patch.object(receiver, "github", side_effect=[self.run, result]),
                self.assertRaises(notification.NotificationError),
            ):
                receiver.verify_publication(receiver.parse_event(self.metadata))

    def test_pending_build_evidence_retries_without_waiting_for_workflow_completion(self):
        pending = {"total_count": 1, "jobs": [{**self.job, "steps": [self.job["steps"][0]]}]}
        ready = {"total_count": 1, "jobs": [self.job]}
        with (
            patch.object(receiver, "github", side_effect=[self.run, pending, self.run, ready]) as api,
            patch.object(receiver.time, "sleep") as sleep,
        ):
            receiver.verify_publication(receiver.parse_event(self.metadata))
        self.assertEqual(api.call_count, 4)
        sleep.assert_called_once_with(2)

    def test_temporary_api_failure_and_timeout_retry_but_authentication_does_not(self):
        ready = {"total_count": 1, "jobs": [self.job]}
        for failure in (notification.VerificationUnavailable("offline"), subprocess.TimeoutExpired("gh", 90)):
            with (
                self.subTest(failure=type(failure).__name__),
                patch.object(receiver, "github", side_effect=[failure, self.run, ready]) as api,
                patch.object(receiver.time, "sleep") as sleep,
            ):
                receiver.verify_publication(receiver.parse_event(self.metadata))
            self.assertEqual(api.call_count, 3)
            sleep.assert_called_once_with(2)
        with (
            patch.object(receiver, "github", side_effect=notification.NotificationError("authentication failed")) as api,
            patch.object(receiver.time, "sleep") as sleep,
            self.assertRaises(notification.NotificationError),
        ):
            receiver.verify_publication(receiver.parse_event(self.metadata))
        api.assert_called_once()
        sleep.assert_not_called()

    def test_unavailable_publication_exhausts_bounded_retries(self):
        with (
            patch.object(receiver, "github", side_effect=notification.VerificationUnavailable("offline")) as api,
            patch.object(receiver.time, "sleep") as sleep,
            self.assertRaises(notification.NotificationError),
        ):
            receiver.verify_publication(receiver.parse_event(self.metadata))
        self.assertEqual(api.call_count, 5)
        self.assertEqual([call.args[0] for call in sleep.call_args_list], [2, 4, 8, 16])

    def test_cli_uses_only_read_only_github_api_calls(self):
        def command(arguments, **options):
            self.assertEqual(arguments[:4], ["gh", "api", "--method", "GET"])
            return subprocess.CompletedProcess(arguments, 0, json.dumps(self.github(arguments[4])), "")

        with (
            patch.object(notification.subprocess, "run", side_effect=command) as process,
            patch("sys.stdin", io.StringIO(json.dumps(self.metadata))),
            patch("sys.stdout", new_callable=io.StringIO) as output,
        ):
            runpy.run_path(str(ROOT / ".github/scripts/verify_image_ready.py"), run_name="__main__")
        self.assertEqual(json.loads(output.getvalue())["status"], "github_verified")
        self.assertEqual(process.call_count, 5)

    def test_cli_rejects_bad_input_and_skips_stale_main_without_deploying(self):
        for input_text, response, expected_code, expected_status in (
            ("{invalid", None, 1, "rejected"),
            (json.dumps(self.metadata), {"object": {"sha": "c" * 40}}, 2, "skipped"),
        ):
            with (
                self.subTest(input_text=input_text),
                patch.object(notification, "github", return_value=response) as api,
                patch.object(notification.subprocess, "run") as process,
                patch("sys.stdin", io.StringIO(input_text)),
                patch("sys.stdout", new_callable=io.StringIO) as output,
                self.assertRaises(SystemExit) as caught,
            ):
                runpy.run_path(str(ROOT / ".github/scripts/verify_image_ready.py"), run_name="__main__")
            self.assertEqual(caught.exception.code, expected_code)
            self.assertEqual(json.loads(output.getvalue())["status"], expected_status)
            self.assertEqual(api.call_count, 0 if response is None else 1)
            process.assert_not_called()


if __name__ == "__main__":
    unittest.main()
