import hashlib
import hmac
import http.client
import json
import os
import re
import subprocess
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid


EVENT = "prism_image"
WORKFLOW_PATH = ".github/workflows/publish-image.yml"
REFERENCE_PREFIX = "prism-image-v1"
RETRY_DELAYS = (0, 2, 4, 8, 16)


class NotificationError(RuntimeError):
    pass


class VerificationUnavailable(NotificationError):
    pass


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, request, response, code, message, headers, new_url):
        return None


def command_json(arguments):
    result = subprocess.run(arguments, capture_output=True, text=True, timeout=90)
    if result.returncode != 0:
        if re.search(r"unauthorized|denied|authentication required|HTTP 40[13]", result.stderr, re.I):
            raise NotificationError(f"{arguments[0]} authentication failed")
        raise VerificationUnavailable(f"{arguments[0]} verification unavailable")
    try:
        return json.loads(result.stdout)
    except ValueError:
        raise NotificationError(f"{arguments[0]} returned invalid JSON") from None


def github(path):
    return command_json(["gh", "api", "--method", "GET", path])


def merged_pull_request(repository, source_sha, pull_requests):
    for candidate in pull_requests:
        number = candidate.get("number")
        if type(number) is not int or number <= 0:
            raise NotificationError("Invalid associated pull request")
        pull_request = github(f"repos/{repository}/pulls/{number}")
        base = pull_request.get("base", {})
        if (
            pull_request.get("merged") is True
            and pull_request.get("merged_at")
            and pull_request.get("merge_commit_sha") == source_sha
            and base.get("ref") == "main"
            and base.get("repo", {}).get("full_name", "").lower() == repository.lower()
        ):
            return number
    return None


def verify_image(image, digest, source_sha):
    for delay in RETRY_DELAYS:
        if delay:
            time.sleep(delay)
        try:
            manifest = command_json([
                "docker", "buildx", "imagetools", "inspect", f"{image}:sha-{source_sha}",
                "--format", "{{json .Manifest}}",
            ])
            if manifest.get("digest") != digest:
                raise NotificationError("Published image digest does not match the SHA tag")
            configuration = command_json([
                "docker", "buildx", "imagetools", "inspect", f"{image}@{digest}",
                "--format", "{{json .Image}}",
            ])
        except (VerificationUnavailable, subprocess.TimeoutExpired):
            if delay == RETRY_DELAYS[-1]:
                raise NotificationError("Published image unavailable after retries") from None
            continue
        if "linux/amd64" in configuration:
            configuration = configuration["linux/amd64"]
        if (
            configuration.get("os") != "linux"
            or configuration.get("architecture") != "amd64"
            or configuration.get("config", {}).get("Labels", {}).get(
                "org.opencontainers.image.revision"
            ) != source_sha
        ):
            raise NotificationError("Published image platform or revision does not match")
        return


def notification_payload(repository, source_sha, image, digest, number, run_id, attempt):
    identity = f"{repository.lower()}:{source_sha}@{digest}"
    delivery_id = str(uuid.uuid5(uuid.NAMESPACE_URL, f"{identity}:{run_id}:{attempt}"))
    payload = {
        "action": "available",
        "repository": {"full_name": repository},
        "pull_request": {"number": number},
        "check_suite": {
            "head_sha": source_sha,
            "conclusion": f"{REFERENCE_PREFIX}:{run_id}:{attempt}:{digest}",
        },
    }
    return json.dumps(payload, sort_keys=True, separators=(",", ":")).encode(), delivery_id


def send_notification(url, secret, body, delivery_id, opener=None):
    parsed = urllib.parse.urlsplit(url)
    if (
        parsed.scheme != "https"
        or not re.fullmatch(r"webhook\.cindy\.com\.cn(?::443)?", parsed.netloc)
        or not re.fullmatch(r"/hooks/whk_[A-Za-z0-9_-]+", parsed.path)
        or parsed.query
        or parsed.fragment
    ):
        raise NotificationError("Invalid Cindy webhook receiver")
    headers = {
        "Content-Type": "application/json",
        "X-GitHub-Event": EVENT,
        "X-GitHub-Delivery": delivery_id,
        "User-Agent": "prism-image-ready/1",
    }
    if secret:
        if len(secret) < 32:
            raise NotificationError("Cindy webhook signing secret is too short")
        signature = hmac.new(secret.encode(), body, hashlib.sha256).hexdigest()
        headers["X-Hub-Signature-256"] = f"sha256={signature}"
    opener = opener or urllib.request.build_opener(NoRedirect())
    for delay in RETRY_DELAYS:
        if delay:
            time.sleep(delay)
        request = urllib.request.Request(url, data=body, headers=headers, method="POST")
        try:
            with opener.open(request, timeout=30) as response:
                if 200 <= response.status < 300:
                    return
                raise NotificationError("Unexpected Cindy webhook response")
        except urllib.error.HTTPError as error:
            status = error.code
            error.close()
            if status not in (408, 425, 429) and status < 500:
                raise NotificationError(f"Cindy webhook rejected notification (HTTP {status})") from None
            if delay == RETRY_DELAYS[-1]:
                raise NotificationError("Cindy webhook unavailable after retries") from None
        except (urllib.error.URLError, TimeoutError, ConnectionError, http.client.IncompleteRead):
            if delay == RETRY_DELAYS[-1]:
                raise NotificationError("Cindy webhook request failed after retries") from None


def main():
    repository = os.environ.get("GITHUB_REPOSITORY", "")
    source_sha = os.environ.get("SOURCE_SHA", "")
    image = os.environ.get("IMAGE", "")
    digest = os.environ.get("DIGEST", "")
    run_id = os.environ.get("GITHUB_RUN_ID", "")
    attempt = os.environ.get("GITHUB_RUN_ATTEMPT", "")
    if not re.fullmatch(r"[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+", repository):
        raise NotificationError("Invalid GitHub repository")
    if not re.fullmatch(r"[0-9a-f]{40}", source_sha):
        raise NotificationError("Invalid source SHA")
    if image != f"ghcr.io/{repository.lower()}" or not re.fullmatch(r"sha256:[0-9a-f]{64}", digest):
        raise NotificationError("Invalid image repository or digest")
    if not re.fullmatch(r"[1-9][0-9]{0,19}", run_id) or not re.fullmatch(r"[1-9][0-9]{0,19}", attempt):
        raise NotificationError("Invalid workflow run identity")
    main_sha = github(f"repos/{repository}/git/ref/heads/main")["object"]["sha"]
    if main_sha != source_sha:
        print("Skipping deployment notification: main has advanced")
        return
    pull_requests = github(f"repos/{repository}/commits/{source_sha}/pulls?per_page=100")
    number = merged_pull_request(repository, source_sha, pull_requests)
    if number is None:
        print("Skipping deployment notification: source is not a verified merged main PR")
        return
    verify_image(image, digest, source_sha)
    if github(f"repos/{repository}/git/ref/heads/main")["object"]["sha"] != source_sha:
        print("Skipping deployment notification: main advanced during image verification")
        return
    body, delivery_id = notification_payload(
        repository, source_sha, image, digest, number, int(run_id), int(attempt)
    )
    send_notification(
        os.environ.get("CINDY_DEPLOY_WEBHOOK_URL", ""),
        os.environ.get("CINDY_DEPLOY_WEBHOOK_SECRET", ""),
        body,
        delivery_id,
    )
    print(f"Image-ready notification accepted: PR #{number}, SHA {source_sha}, digest {digest}")


if __name__ == "__main__":
    try:
        main()
    except (NotificationError, subprocess.TimeoutExpired, KeyError, TypeError, ValueError):
        print("::error::Image-ready notification failed; inspect configuration and verification results.")
        sys.exit(1)
