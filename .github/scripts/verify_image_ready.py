import json
import re
import subprocess
import sys
import time

from notify_image_ready import (
    EVENT, REFERENCE_PREFIX, RETRY_DELAYS, WORKFLOW_PATH, NotificationError,
    VerificationUnavailable, github, merged_pull_request,
)


REPOSITORY = "EJCrystal/PrismLLM"
IMAGE = f"ghcr.io/{REPOSITORY.lower()}"
REFERENCE = re.compile(
    rf"{REFERENCE_PREFIX}:([1-9][0-9]{{0,19}}):([1-9][0-9]{{0,19}}):(sha256:[0-9a-f]{{64}})"
)


class SkipDeployment(NotificationError):
    pass


def parse_event(metadata):
    if not isinstance(metadata, dict):
        raise NotificationError("Expected Cindy webhook metadata")
    if (
        metadata.get("event") != EVENT
        or metadata.get("action") != "available"
        or str(metadata.get("repository", "")).lower() != REPOSITORY.lower()
    ):
        raise NotificationError("Unexpected image-ready event or repository")
    number = metadata.get("number")
    source_sha = metadata.get("headSha")
    reference = metadata.get("conclusion")
    if type(number) is not int or not 0 < number <= 9007199254740991:
        raise NotificationError("Invalid pull request number")
    if not isinstance(source_sha, str) or not re.fullmatch(r"[0-9a-f]{40}", source_sha):
        raise NotificationError("Invalid image source SHA")
    match = REFERENCE.fullmatch(reference) if isinstance(reference, str) else None
    if not match:
        raise NotificationError("Invalid image publication reference")
    run_id, attempt, digest = match.groups()
    return {
        "repository": REPOSITORY,
        "sha": source_sha,
        "pr_number": number,
        "run_id": int(run_id),
        "run_attempt": int(attempt),
        "image": IMAGE,
        "tag": f"sha-{source_sha}",
        "digest": digest,
        "deployment_key": f"{REPOSITORY.lower()}:{source_sha}@{digest}",
    }


def verify_publication(target):
    run_path = f"repos/{REPOSITORY}/actions/runs/{target['run_id']}/attempts/{target['run_attempt']}"
    for delay in RETRY_DELAYS:
        if delay:
            time.sleep(delay)
        try:
            run = github(run_path)
            if (
                run.get("id") != target["run_id"]
                or run.get("run_attempt") != target["run_attempt"]
                or run.get("repository", {}).get("full_name", "").lower() != REPOSITORY.lower()
                or run.get("head_repository", {}).get("full_name", "").lower() != REPOSITORY.lower()
                or run.get("path") != WORKFLOW_PATH
                or run.get("event") not in ("workflow_run", "workflow_dispatch")
                or run.get("head_branch") != "main"
                or run.get("head_sha") != target["sha"]
                or run.get("status") not in ("in_progress", "completed")
                or run.get("conclusion") not in (None, "success")
                or run.get("status") == "completed" and run.get("conclusion") != "success"
            ):
                raise NotificationError("Publication run does not match the image-ready reference")
            result = github(f"{run_path}/jobs?per_page=100")
            jobs = result.get("jobs", [])
            if result.get("total_count") != len(jobs):
                raise NotificationError("Incomplete publication job list")
            for job in jobs:
                if (
                    job.get("name") != "Build and publish image"
                    or job.get("run_id") != target["run_id"]
                    or job.get("head_sha") != target["sha"]
                    or job.get("conclusion") not in (None, "success")
                ):
                    continue
                successful = {
                    step.get("name") for step in job.get("steps", [])
                    if step.get("status") == "completed" and step.get("conclusion") == "success"
                }
                if "Verify source and successful CI" in successful and successful.intersection({
                    "Build and push image", "Retry build and push image",
                }):
                    return
            if run.get("status") == "completed":
                raise NotificationError("No successful publication build for this attempt")
        except (VerificationUnavailable, subprocess.TimeoutExpired):
            pass
    raise NotificationError("Publication evidence unavailable after retries")


def verify_event(metadata):
    target = parse_event(metadata)
    main_path = f"repos/{REPOSITORY}/git/ref/heads/main"
    if github(main_path)["object"]["sha"] != target["sha"]:
        raise SkipDeployment("main has advanced")
    if merged_pull_request(REPOSITORY, target["sha"], [{"number": target["pr_number"]}]) is None:
        raise SkipDeployment("not a verified merged main PR")
    verify_publication(target)
    if github(main_path)["object"]["sha"] != target["sha"]:
        raise SkipDeployment("main advanced during publication verification")
    return {"status": "github_verified", **target}


if __name__ == "__main__":
    try:
        print(json.dumps(verify_event(json.load(sys.stdin)), sort_keys=True))
    except SkipDeployment as error:
        print(json.dumps({"status": "skipped", "reason": str(error)}))
        sys.exit(2)
    except (NotificationError, subprocess.TimeoutExpired, KeyError, TypeError, ValueError, AttributeError, OSError):
        print(json.dumps({"status": "rejected", "reason": "Image-ready verification failed"}))
        sys.exit(1)
