"""Choose the lightweight CI path only for a verified documentation diff."""

import json
import os
from pathlib import Path
import subprocess
import sys


GUIDES = {"AGENTS.md", "README.md", "readme.md", "CONTRIBUTING.md", "CHANGELOG.md", "GULP.md"}
EXCLUDED = set()


def git(*args):
    return subprocess.check_output(["git", *args], stderr=subprocess.PIPE)


def classify(branch, event, payload):
    if event == "pull_request":
        pr = payload["pull_request"]
        if pr["base"]["ref"] != branch or pr["head"]["ref"].startswith(("release/", "hotfix/")):
            return False, "non-integration or release PR"
        # Test the entire proposed merge against its base, including earlier PR commits.
        parents = git("show", "-s", "--format=%P", "HEAD").decode().split()
        if parents != [pr["base"]["sha"], pr["head"]["sha"]]:
            return False, "unverified PR merge parents"
        before = parents[0]
    elif event == "push":
        if (payload["ref"] != "refs/heads/" + branch or payload["forced"]
                or payload["before"] == "0" * 40
                or payload["after"] != git("rev-parse", "HEAD").decode().strip()):
            return False, "non-ordinary branch push"
        before = payload["before"]
        git("merge-base", "--is-ancestor", before, "HEAD")
    else:
        return False, "manual or unsupported event"

    # Disabling rename detection exposes both paths as a deletion and an addition.
    raw = git("diff", "--raw", "--no-renames", "-z", before, "HEAD", "--")
    if not raw:
        return False, "empty comparison"
    records = raw.removesuffix(b"\0").split(b"\0")
    for i in range(0, len(records), 2):
        old, new, _, _, status = records[i].split()
        path = records[i + 1].decode()
        if (status not in (b"A", b"D", b"M") or old not in (b":100644", b":000000")
                or new not in (b"100644", b"000000")):
            return False, "non-regular file or mode change"
        if path in EXCLUDED or not (path in GUIDES or (path.startswith("docs/") and path.endswith(".md"))):
            return False, "change outside the documentation allowlist"
        if new == b"100644":
            content = Path(path).read_text(encoding="utf-8")
            if "\0" in content:
                return False, "binary content"
    return True, f"verified {len(records) // 2} Markdown paths"


def decide(branch, event, payload):
    try:
        return classify(branch, event, payload)
    except (OSError, ValueError, KeyError, TypeError, IndexError, AttributeError, subprocess.CalledProcessError):
        return False, "comparison unavailable or invalid"


if __name__ == "__main__":
    try:
        data = json.loads(Path(os.environ["GITHUB_EVENT_PATH"]).read_bytes())
    except (OSError, KeyError, ValueError):
        data = {}
    docs, reason = decide(sys.argv[1], os.getenv("GITHUB_EVENT_NAME"), data)
    summary = f"CI selection: {'documentation only' if docs else 'full validation'} ({reason})"
    print(summary)
    with open(os.environ["GITHUB_STEP_SUMMARY"], "a") as report:
        print(summary, file=report)
    with open(os.environ["GITHUB_OUTPUT"], "a") as output:
        print(f"docs={str(docs).lower()}", file=output)
