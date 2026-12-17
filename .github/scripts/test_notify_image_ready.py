import copy
import hashlib
import hmac
import http.client
import io
import json
import os
import subprocess
from pathlib import Path
import unittest
from unittest.mock import MagicMock, patch
import urllib.error

import notify_image_ready as notification


ROOT = Path(__file__).resolve().parents[2]
REPOSITORY = "EJCrystal/PrismLLM"
SOURCE_SHA = "a" * 40
IMAGE = "ghcr.io/ejcrystal/prismllm"
DIGEST = "sha256:" + "b" * 64
RECEIVER = "https://webhook.cindy.com.cn/hooks/whk_test"
SECRET = bytes(range(32)).hex()


class NotificationTests(unittest.TestCase):
    def setUp(self):
        self.environment = {
            "GITHUB_REPOSITORY": REPOSITORY,
            "GITHUB_RUN_ID": "1234",
            "GITHUB_RUN_ATTEMPT": "1",
            "SOURCE_SHA": SOURCE_SHA,
            "IMAGE": IMAGE,
            "DIGEST": DIGEST,
            "CINDY_DEPLOY_WEBHOOK_URL": RECEIVER,
            "CINDY_DEPLOY_WEBHOOK_SECRET": SECRET,
        }
        self.pull_request = {
            "number": 355,
            "merged": True,
            "merged_at": "2026-12-16T12:46:26Z",
            "merge_commit_sha": SOURCE_SHA,
            "base": {"ref": "main", "repo": {"full_name": REPOSITORY}},
        }
        self.configuration = {
            "os": "linux",
            "architecture": "amd64",
            "config": {"Labels": {"org.opencontainers.image.revision": SOURCE_SHA}},
        }

    def github(self, path):
        if path.endswith("git/ref/heads/main"):
            return {"object": {"sha": SOURCE_SHA}}
        if "/commits/" in path:
            return [{"number": 355}]
        if path.endswith("/pulls/355"):
            return self.pull_request
        self.fail(f"Unexpected GitHub request: {path}")

    def run_main(self, github=None):
        with (
            patch.dict(os.environ, self.environment),
            patch.object(notification, "github", side_effect=github or self.github) as api,
            patch.object(notification, "verify_image") as verify,
            patch.object(notification, "send_notification") as send,
            patch("sys.stdout", new_callable=io.StringIO),
        ):
            notification.main()
            return api, verify, send

    def test_verified_merged_pr_and_readable_image_send_notification(self):
        api, verify, send = self.run_main()
        verify.assert_called_once_with(IMAGE, DIGEST, SOURCE_SHA)
        arguments = send.call_args.args
        self.assertEqual(arguments[:2], (RECEIVER, SECRET))
        payload = json.loads(arguments[2])
        self.assertEqual(payload["action"], "available")
        self.assertEqual(payload["repository"]["full_name"], REPOSITORY)
        self.assertEqual(payload["check_suite"]["head_sha"], SOURCE_SHA)
        self.assertEqual(payload["pull_request"]["number"], 355)
        self.assertEqual(payload["check_suite"]["conclusion"], f"prism-image-v1:1234:1:{DIGEST}")
        self.assertEqual(api.call_count, 4)

    def test_unmerged_closed_other_branch_or_other_repo_pr_cannot_notify(self):
        variants = [
            {"merged": False},
            {"merged_at": None},
            {"merge_commit_sha": "c" * 40},
            {"base": {"ref": "release", "repo": {"full_name": REPOSITORY}}},
            {"base": {"ref": "main", "repo": {"full_name": "other/repository"}}},
        ]
        original = copy.deepcopy(self.pull_request)
        for changes in variants:
            with self.subTest(changes=changes):
                self.pull_request = {**copy.deepcopy(original), **changes}
                _, verify, send = self.run_main()
                verify.assert_not_called()
                send.assert_not_called()

    def test_direct_push_without_associated_pr_cannot_notify(self):
        def github(path):
            return [] if "/commits/" in path else self.github(path)

        _, verify, send = self.run_main(github)
        verify.assert_not_called()
        send.assert_not_called()

    def test_outdated_source_cannot_notify(self):
        _, verify, send = self.run_main(lambda path: {"object": {"sha": "c" * 40}})
        verify.assert_not_called()
        send.assert_not_called()

    def test_main_advancing_during_verification_cannot_notify(self):
        reads = 0

        def github(path):
            nonlocal reads
            if path.endswith("git/ref/heads/main"):
                reads += 1
                return {"object": {"sha": SOURCE_SHA if reads == 1 else "c" * 40}}
            return self.github(path)

        _, verify, send = self.run_main(github)
        verify.assert_called_once()
        send.assert_not_called()

    def test_api_errors_fail_closed(self):
        with self.assertRaises(notification.NotificationError):
            self.run_main(lambda path: (_ for _ in ()).throw(notification.NotificationError("failed")))

    def test_failed_image_verification_never_posts_notification(self):
        with (
            patch.dict(os.environ, self.environment),
            patch.object(notification, "github", side_effect=self.github),
            patch.object(notification, "verify_image", side_effect=notification.NotificationError("missing")),
            patch.object(notification, "send_notification") as send,
            self.assertRaises(notification.NotificationError),
        ):
            notification.main()
        send.assert_not_called()

    def test_untrusted_image_or_commit_is_rejected_before_api_access(self):
        for field, value in (
            ("SOURCE_SHA", "main; exit 0"),
            ("IMAGE", "ghcr.io/other/repo"),
            ("DIGEST", "sha256:not-a-digest"),
            ("GITHUB_RUN_ID", "0"),
            ("GITHUB_RUN_ID", "1" * 21),
            ("GITHUB_RUN_ATTEMPT", "1:2"),
        ):
            with self.subTest(field=field):
                original = self.environment[field]
                self.environment[field] = value
                with self.assertRaises(notification.NotificationError):
                    self.run_main()
                self.environment[field] = original

    def test_sha_tag_and_digest_revision_must_match(self):
        with patch.object(notification, "command_json", side_effect=[
            {"digest": DIGEST}, self.configuration,
        ]) as command:
            notification.verify_image(IMAGE, DIGEST, SOURCE_SHA)
        self.assertIn(f"{IMAGE}:sha-{SOURCE_SHA}", command.call_args_list[0].args[0])
        self.assertIn(f"{IMAGE}@{DIGEST}", command.call_args_list[1].args[0])

    def test_amd64_configuration_map_is_supported(self):
        with patch.object(notification, "command_json", side_effect=[
            {"digest": DIGEST}, {"linux/amd64": self.configuration},
        ]):
            notification.verify_image(IMAGE, DIGEST, SOURCE_SHA)

    def test_digest_revision_and_platform_mismatch_fail_closed(self):
        variants = [
            ({"digest": "sha256:" + "c" * 64}, self.configuration),
            ({"digest": DIGEST}, {**self.configuration, "architecture": "arm64"}),
            ({"digest": DIGEST}, {**self.configuration, "config": {"Labels": {}}}),
        ]
        for manifest, configuration in variants:
            with (
                self.subTest(manifest=manifest, configuration=configuration),
                patch.object(notification.time, "sleep") as sleep,
                patch.object(notification, "command_json", side_effect=[manifest, configuration]) as command,
                self.assertRaises(notification.NotificationError),
            ):
                notification.verify_image(IMAGE, DIGEST, SOURCE_SHA)
            sleep.assert_not_called()
            self.assertEqual(command.call_count, 1 if manifest["digest"] != DIGEST else 2)

    def test_unavailable_image_retries_before_notifying(self):
        with (
            patch.object(notification.time, "sleep"),
            patch.object(notification, "command_json", side_effect=[
                notification.VerificationUnavailable("not visible"), {"digest": DIGEST}, self.configuration,
            ]) as command,
        ):
            notification.verify_image(IMAGE, DIGEST, SOURCE_SHA)
        self.assertEqual(command.call_count, 3)

    def test_delivery_identity_is_stable_for_retries_but_new_for_reruns(self):
        arguments = (REPOSITORY, SOURCE_SHA, IMAGE, DIGEST, 355, 1234)
        first = notification.notification_payload(*arguments, 1)
        self.assertEqual(first, notification.notification_payload(*arguments, 1))
        second = notification.notification_payload(*arguments, 2)
        self.assertNotEqual(first[1], second[1])
        first_payload = json.loads(first[0])
        second_payload = json.loads(second[0])
        self.assertEqual(first_payload["check_suite"]["head_sha"], second_payload["check_suite"]["head_sha"])
        self.assertTrue(first_payload["check_suite"]["conclusion"].endswith(DIGEST))
        self.assertTrue(second_payload["check_suite"]["conclusion"].endswith(DIGEST))
        self.assertNotEqual(first_payload["check_suite"]["conclusion"], second_payload["check_suite"]["conclusion"])

    def test_image_inspection_timeouts_retry_manifest_and_configuration(self):
        for results in (
            [subprocess.TimeoutExpired("docker", 90), {"digest": DIGEST}, self.configuration],
            [{"digest": DIGEST}, subprocess.TimeoutExpired("docker", 90), {"digest": DIGEST}, self.configuration],
        ):
            with (
                self.subTest(results=results),
                patch.object(notification.time, "sleep") as sleep,
                patch.object(notification, "command_json", side_effect=results) as command,
            ):
                notification.verify_image(IMAGE, DIGEST, SOURCE_SHA)
            self.assertEqual(command.call_count, len(results))
            sleep.assert_called_once_with(2)

    def test_unavailable_image_exhausts_bounded_retries(self):
        with (
            patch.object(notification.time, "sleep") as sleep,
            patch.object(notification, "command_json", side_effect=notification.VerificationUnavailable("offline")) as command,
            self.assertRaises(notification.NotificationError),
        ):
            notification.verify_image(IMAGE, DIGEST, SOURCE_SHA)
        self.assertEqual(command.call_count, len(notification.RETRY_DELAYS))
        self.assertEqual([call.args[0] for call in sleep.call_args_list], [2, 4, 8, 16])

    def test_command_errors_are_sanitized_and_authentication_is_terminal(self):
        for message, expected in (
            ("unauthorized: sensitive-token", notification.NotificationError),
            ("denied: sensitive-token", notification.NotificationError),
            ("HTTP 403: sensitive-token", notification.NotificationError),
            ("network timeout: sensitive-token", notification.VerificationUnavailable),
        ):
            result = subprocess.CompletedProcess(["docker"], 1, "", message)
            with self.subTest(message=message), patch.object(notification.subprocess, "run", return_value=result):
                with self.assertRaises(expected) as caught:
                    notification.command_json(["docker"])
                self.assertIs(type(caught.exception), expected)
                self.assertNotIn("sensitive-token", str(caught.exception))
        with (
            patch.object(notification.time, "sleep") as sleep,
            patch.object(notification, "command_json", side_effect=notification.NotificationError("authentication failed")) as command,
            self.assertRaises(notification.NotificationError),
        ):
            notification.verify_image(IMAGE, DIGEST, SOURCE_SHA)
        command.assert_called_once()
        sleep.assert_not_called()

    def opener(self, status=202):
        response = MagicMock()
        response.__enter__.return_value.status = status
        opener = MagicMock()
        opener.open.return_value = response
        return opener

    def test_payload_is_signed_as_github_webhook(self):
        opener = self.opener()
        body = b'{"action":"available"}'
        notification.send_notification(RECEIVER, SECRET, body, "delivery", opener)
        request = opener.open.call_args.args[0]
        self.assertEqual(request.data, body)
        self.assertEqual(request.get_header("X-github-event"), notification.EVENT)
        self.assertEqual(request.get_header("X-github-delivery"), "delivery")
        self.assertEqual(
            request.get_header("X-hub-signature-256"),
            "sha256=" + hmac.new(SECRET.encode(), body, hashlib.sha256).hexdigest(),
        )

    def test_temporary_http_failure_retries_identical_body_and_delivery(self):
        opener = self.opener()
        success = opener.open.return_value
        opener.open.side_effect = [
            urllib.error.HTTPError(RECEIVER, 503, "unavailable", {}, None), success,
        ]
        with patch.object(notification.time, "sleep"):
            notification.send_notification(RECEIVER, SECRET, b"{}", "delivery", opener)
        requests = [call.args[0] for call in opener.open.call_args_list]
        self.assertEqual(len(requests), 2)
        self.assertEqual(requests[0].data, requests[1].data)
        self.assertEqual(requests[0].headers, requests[1].headers)

    def test_invalid_signature_and_redirect_are_not_retried(self):
        for status in (301, 307, 400, 401, 403, 404):
            with self.subTest(status=status):
                opener = self.opener()
                opener.open.side_effect = urllib.error.HTTPError(RECEIVER, status, "rejected", {}, None)
                with self.assertRaises(notification.NotificationError):
                    notification.send_notification(RECEIVER, SECRET, b"{}", "delivery", opener)
                opener.open.assert_called_once()
        self.assertIsNone(notification.NoRedirect().redirect_request(None, None, 302, "", {}, "https://other"))

    def test_connection_failures_retry_identical_body_headers_and_delivery(self):
        failures = (
            http.client.RemoteDisconnected("closed before response"),
            ConnectionResetError("connection reset"),
            TimeoutError("response timeout"),
            urllib.error.URLError("network timeout"),
            http.client.IncompleteRead(b""),
        )
        for failure in failures:
            with self.subTest(failure=type(failure).__name__):
                opener = self.opener()
                opener.open.side_effect = [failure, opener.open.return_value]
                with patch.object(notification.time, "sleep") as sleep:
                    notification.send_notification(RECEIVER, SECRET, b"{}", "delivery", opener)
                requests = [call.args[0] for call in opener.open.call_args_list]
                self.assertEqual(len(requests), 2)
                self.assertEqual(requests[0].headers, requests[1].headers)
                self.assertEqual(requests[0].data, requests[1].data)
                sleep.assert_called_once_with(2)

    def test_retryable_http_status_and_transport_failure_are_bounded(self):
        for failure in (
            ConnectionResetError("connection reset"),
            *(urllib.error.HTTPError(RECEIVER, status, "retry", {}, None) for status in (408, 425, 429, 500, 503)),
        ):
            with self.subTest(failure=str(failure)):
                opener = self.opener()
                opener.open.side_effect = failure
                with patch.object(notification.time, "sleep") as sleep, self.assertRaises(notification.NotificationError):
                    notification.send_notification(RECEIVER, SECRET, b"{}", "delivery", opener)
                self.assertEqual(opener.open.call_count, 5)
                self.assertEqual([call.args[0] for call in sleep.call_args_list], [2, 4, 8, 16])

    def test_invalid_receivers_or_short_signing_keys_are_rejected_before_posting(self):
        for url, secret in (
            ("http://webhook.cindy.com.cn/hooks/whk_test", SECRET),
            ("https://webhook.cindy.com.cn.attacker.example/hooks/whk_test", SECRET),
            ("https://webhook.cindy.com.cn/hooks/whk_test?redirect=elsewhere", SECRET),
            (RECEIVER, "too-short"),
        ):
            opener = self.opener()
            with self.subTest(url=url), self.assertRaises(notification.NotificationError):
                notification.send_notification(url, secret, b"{}", "delivery", opener)
            opener.open.assert_not_called()

    def test_existing_unsigned_receiver_can_accept_image_ready_event(self):
        opener = self.opener()
        notification.send_notification(RECEIVER, "", b"{}", "delivery", opener)
        request = opener.open.call_args.args[0]
        self.assertIsNone(request.get_header("X-hub-signature-256"))
        self.assertNotIn("x-hub-signature-256", {key.lower() for key in request.headers})

    def test_workflow_only_notifies_after_successful_publication(self):
        workflow = (ROOT / ".github/workflows/publish-image.yml").read_text()
        step = workflow.split("      - name: Notify Cindy after verifying the published image", 1)[1]
        self.assertIn("steps.source.outputs.publish == 'true'", step)
        self.assertIn("steps.build.outcome == 'success' || steps.build_retry.outcome == 'success'", step)
        self.assertIn("secrets.CINDY_DEPLOY_WEBHOOK_SECRET", step)
        self.assertIn("run: python3 .github/scripts/notify_image_ready.py", step)
        for mapping in (
            "GH_TOKEN: ${{ github.token }}",
            "IMAGE: ${{ steps.source.outputs.image }}",
            "DIGEST: ${{ steps.build.outcome == 'success' && steps.build.outputs.digest || steps.build_retry.outputs.digest }}",
            "CINDY_DEPLOY_WEBHOOK_URL: ${{ secrets.CINDY_DEPLOY_WEBHOOK_URL }}",
            "CINDY_DEPLOY_WEBHOOK_SECRET: ${{ secrets.CINDY_DEPLOY_WEBHOOK_SECRET }}",
        ):
            self.assertIn(mapping, step)
        self.assertIn("SOURCE_SHA: ${{ github.event.workflow_run.head_sha || github.sha }}", workflow)
        self.assertNotIn("continue-on-error", step)
        self.assertLess(workflow.index("Promote current source to main"), workflow.index("Notify Cindy"))
        self.assertIn("pull-requests: read", workflow)
        self.assertIn(
            "python3 .github/scripts/test_notify_image_ready.py", (ROOT / ".github/workflows/ci.yml").read_text()
        )
        self.assertIn(
            "python3 .github/scripts/test_verify_image_ready.py", (ROOT / ".github/workflows/ci.yml").read_text()
        )


if __name__ == "__main__":
    unittest.main()
