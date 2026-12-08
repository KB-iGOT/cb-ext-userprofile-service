#!/usr/bin/env python3

import argparse
import csv
import datetime
import functools
import os
import shutil
import subprocess
import sys
import tempfile
from urllib.parse import quote

GITHUB_BASE = "https://github.com"

# A commit counts as present when at least this share of its distinctive
# changes is found in the current release.
CONTENT_THRESHOLD = 0.90
# Below this share the few matching lines are treated as coincidence (lines the
# current release has for other reasons) and the commit counts as missing.
PARTIAL_THRESHOLD = 0.10
MAX_LINES_SHOWN = 5


def run(cmd, cwd=None, check=True):
    result = subprocess.run(
        cmd,
        cwd=cwd,
        text=True,
        errors="replace",
        capture_output=True
    )

    if check and result.returncode != 0:
        if result.stderr.strip():
            print(result.stderr.strip())
        sys.exit(result.returncode)

    return result


def resolve_ref(repo_dir, ref):
    """
    Resolve whether the supplied ref is
    - local branch
    - remote branch
    - tag
    """

    # local branch
    r = run(
        ["git", "rev-parse", "--verify", ref],
        cwd=repo_dir,
        check=False
    )

    if r.returncode == 0:
        return ref

    # remote branch
    r = run(
        ["git", "rev-parse", "--verify", f"origin/{ref}"],
        cwd=repo_dir,
        check=False
    )

    if r.returncode == 0:
        return f"origin/{ref}"

    # tag
    r = run(
        ["git", "rev-parse", "--verify", f"refs/tags/{ref}"],
        cwd=repo_dir,
        check=False
    )

    if r.returncode == 0:
        return f"refs/tags/{ref}"

    return None


def print_header():
    return ["=" * 70, "RELEASE VALIDATION REPORT", "=" * 70]


def get_github_credentials():
    username = os.environ.get("GITHUB_USERNAME") or os.environ.get("GITHUB_USER")
    token = os.environ.get("GITHUB_TOKEN") or os.environ.get("GITHUB_PAT")
    return username, token


def build_repo_url(repo, username=None, token=None):
    if repo.startswith(("http://", "https://", "ssh://", "git@")):
        return repo

    expanded_repo = os.path.expanduser(repo)
    if os.path.exists(expanded_repo) or repo.startswith("/"):
        return os.path.abspath(expanded_repo)

    repo_url = f"{GITHUB_BASE}/{repo}.git"

    if username and token:
        encoded_user = quote(username, safe="")
        encoded_token = quote(token, safe="")
        return f"https://{encoded_user}:{encoded_token}@github.com/{repo}.git"

    return repo_url


def format_repo_display(repo):
    if repo.startswith(("http://", "https://", "ssh://", "git@")):
        return repo

    expanded_repo = os.path.expanduser(repo)
    if os.path.exists(expanded_repo) or repo.startswith("/"):
        return os.path.abspath(expanded_repo)

    return f"{GITHUB_BASE}/{repo}.git"


def parse_comparison_rows(csv_path):
    comparisons = []

    with open(csv_path, newline="", encoding="utf-8") as handle:
        rows = list(csv.reader(handle))

    if not rows:
        return comparisons

    first_row = [cell.strip() for cell in rows[0]]
    normalized_header = [cell.lower().replace(" ", "_") for cell in first_row]

    if any(name in normalized_header for name in ["repo", "repository", "repo_name"]):
        header = normalized_header
        data_rows = rows[1:]
    else:
        header = ["repo", "old", "current"]
        data_rows = rows

    repo_index = None
    old_index = None
    current_index = None

    for name in ["repo", "repository", "repo_name"]:
        if name in header:
            repo_index = header.index(name)
            break

    for name in ["old", "old_release", "previous", "previous_release"]:
        if name in header:
            old_index = header.index(name)
            break

    for name in ["current", "current_release", "new", "new_release"]:
        if name in header:
            current_index = header.index(name)
            break

    if repo_index is None:
        repo_index = 0
    if old_index is None:
        old_index = 1 if len(header) > 1 else None
    if current_index is None:
        current_index = 2 if len(header) > 2 else None

    for row in data_rows:
        if not row:
            continue

        values = [cell.strip() for cell in row]
        repo = values[repo_index] if repo_index is not None and repo_index < len(values) else ""
        old_release = values[old_index] if old_index is not None and old_index < len(values) else ""
        current_release = values[current_index] if current_index is not None and current_index < len(values) else ""

        if repo and old_release and current_release:
            comparisons.append({
                "repo": repo,
                "old": old_release,
                "current": current_release,
            })

    return comparisons


def get_identical_patch_shas(repo_dir, current_ref, old_ref):
    """Commits of old_ref that `git cherry` matches to an identical patch in current_ref."""

    result = run(["git", "cherry", current_ref, old_ref], cwd=repo_dir, check=False)
    return {
        line[1:].strip().split(None, 1)[0]
        for line in result.stdout.splitlines()
        if line.startswith("-")
    }


def grep_commits(repo_dir, rev_range, text):
    """Commits in rev_range whose message contains text (fixed string)."""

    result = run(
        ["git", "log", "--format=%H", "-F", f"--grep={text}", rev_range],
        cwd=repo_dir,
        check=False
    )
    return result.stdout.split()


@functools.lru_cache(maxsize=None)
def file_lines(repo_dir, ref, path):
    """Stripped lines of path at ref as a set; None when the file does not exist there."""

    result = run(["git", "show", f"{ref}:{path}"], cwd=repo_dir, check=False)
    if result.returncode != 0:
        return None
    return {line.strip() for line in result.stdout.splitlines()}


def blob_id(repo_dir, ref, path):
    result = run(["git", "rev-parse", "--verify", "-q", f"{ref}:{path}"], cwd=repo_dir, check=False)
    return result.stdout.strip() or None


def is_significant(line):
    return len(line) > 3 and any(char.isalnum() for char in line)


def check_commit_content(repo_dir, sha, old_ref, current_ref):
    """
    Verify by content whether the changes of commit `sha` are in current_ref,
    independent of how they got there (cherry-pick, squash, merge, manual).

    Only distinctive changes that still hold at the tip of old_ref are expected,
    so a commit that was later reverted or rewritten inside the old release
    does not count against the current release:
      - a line the commit added (not in the file before it) that is still in
        old_ref must be in current_ref
      - a line the commit removed (not in the file after it) that is still
        gone in old_ref must not be in current_ref

    Returns {"expected", "satisfied", "problems": {path: [text]}, "unverifiable": [path]}.
    """

    expected = 0
    satisfied = 0
    problems = {}
    unverifiable = []

    names = run(
        ["git", "diff-tree", "-r", "--root", "--no-commit-id", "--no-renames", "--name-only", sha],
        cwd=repo_dir,
        check=False
    )

    for path in names.stdout.splitlines():
        if not path.strip():
            continue

        diff = run(
            ["git", "show", "--pretty=", "-U0", "--no-color", "--no-renames", sha, "--", path],
            cwd=repo_dir,
            check=False
        )

        added = set()
        removed = set()
        in_hunks = False
        binary = False

        for line in diff.stdout.splitlines():
            if line.startswith("@@"):
                in_hunks = True
            elif not in_hunks:
                binary = binary or line.startswith("Binary files")
            elif line.startswith("+"):
                added.add(line[1:].strip())
            elif line.startswith("-"):
                removed.add(line[1:].strip())

        if binary:
            # No lines to compare: the file must be the same blob in both releases.
            if blob_id(repo_dir, old_ref, path) != blob_id(repo_dir, current_ref, path):
                unverifiable.append(path)
            continue

        before = file_lines(repo_dir, f"{sha}^", path) or set()
        after = file_lines(repo_dir, sha, path) or set()
        old = file_lines(repo_dir, old_ref, path) or set()
        current = file_lines(repo_dir, current_ref, path)
        current_set = current or set()

        want = {l for l in added if is_significant(l) and l not in before and l in old}
        unwanted = {l for l in removed if is_significant(l) and l not in after and l not in old}

        missing = sorted(want - current_set)
        stale = sorted(unwanted & current_set)

        expected += len(want) + len(unwanted)
        satisfied += len(want) + len(unwanted) - len(missing) - len(stale)

        details = []
        if missing and current is None:
            details.append(f"file does not exist in current release ({len(missing)} added line(s) missing)")
        else:
            details.extend(f"missing : {l}" for l in missing)
        details.extend(f"not removed : {l}" for l in stale)

        if details:
            problems[path] = details

    return {
        "expected": expected,
        "satisfied": satisfied,
        "problems": problems,
        "unverifiable": unverifiable,
    }


def analyse_commit(repo_dir, sha, subject, old_ref, current_ref, identical_patch_shas):
    """
    Gather every signal for one commit and decide a verdict.

    The content check decides. The commit-level signals (identical patch,
    -x trailer, squash/subject reference, revert) only explain how the change
    arrived, except where there is no distinctive content to check.

    Returns {"verdict", "evidence": [text], "content": {...}}; verdict is one of
    present | not-required | reverted | partial | missing | unverifiable.
    """

    new_commits = f"{old_ref}..{current_ref}"
    evidence = []
    carriers = []

    if sha in identical_patch_shas:
        evidence.append("Identical patch exists in current release (git cherry)")

    picked = grep_commits(repo_dir, current_ref, f"cherry picked from commit {sha}")
    if picked:
        carriers.extend(picked)
        evidence.append("Cherry-picked with -x as " + ", ".join(c[:10] for c in picked))

    # GitHub squash merges list the subject of every squashed commit in the body.
    referenced = grep_commits(repo_dir, new_commits, subject) if len(subject) >= 15 else []
    # A revert quotes the subject too; it is reported as a revert below, not as a carrier.
    revert_commits = set(grep_commits(repo_dir, new_commits, "This reverts commit"))
    referenced = [c for c in referenced if c not in revert_commits]
    if referenced:
        carriers.extend(referenced)
        evidence.append("Subject referenced by (squash/re-commit) " + ", ".join(c[:10] for c in referenced))

    reverts = []
    for target in [sha] + carriers:
        reverts.extend(grep_commits(repo_dir, new_commits, f"This reverts commit {target}"))
    if reverts:
        evidence.append("Reverted in current release by " + ", ".join(sorted({c[:10] for c in reverts})))

    if not evidence:
        evidence.append("No commit in current release refers to this commit")

    content = check_commit_content(repo_dir, sha, old_ref, current_ref)
    expected = content["expected"]
    satisfied = content["satisfied"]

    if content["unverifiable"]:
        verdict = "unverifiable"
    elif expected == 0:
        # Nothing distinctive survives at the tip of the old release: reverted or
        # rewritten there, or the commit only moved/re-added existing lines.
        verdict = "present" if sha in identical_patch_shas or carriers else "not-required"
    elif satisfied / expected >= CONTENT_THRESHOLD:
        verdict = "present"
    elif reverts:
        verdict = "reverted"
    elif satisfied / expected >= PARTIAL_THRESHOLD:
        verdict = "partial"
    else:
        verdict = "missing"

    return {"verdict": verdict, "evidence": evidence, "content": content}


def trial_merge(repo_dir, current_ref, old_ref):
    """
    Merge old_ref into current_ref in memory (needs git >= 2.38).

    Returns (lacking, conflicted) or None when git cannot do it.
    lacking    : files the merge would change without conflict, i.e. the old
                 release has changes there that the current release lacks
    conflicted : files both releases changed differently (inconclusive here,
                 covered by the per-commit content check)
    """

    merge = run(
        ["git", "merge-tree", "--write-tree", "--name-only", "--no-messages", current_ref, old_ref],
        cwd=repo_dir,
        check=False
    )

    if merge.returncode not in (0, 1):
        return None

    lines = merge.stdout.splitlines()
    conflicted = sorted({line for line in lines[1:] if line.strip()})

    diff = run(
        ["git", "diff", "--name-only", f"{current_ref}^{{tree}}", lines[0]],
        cwd=repo_dir,
        check=False
    )
    lacking = [f for f in diff.stdout.splitlines() if f.strip() and f not in conflicted]

    return lacking, conflicted


def compare_repo(repo, old_release, current_release, username=None, token=None):
    report_lines = []

    def add(line):
        report_lines.append(line)

    repo_url = build_repo_url(repo, username, token)
    display_repo_url = format_repo_display(repo)

    add("\n".join(print_header()))
    add(f"Repository      : {repo}")
    add(f"Repository URL  : {display_repo_url}")
    add(f"Old Release     : {old_release}")
    add(f"Current Release : {current_release}")
    add("")

    tempdir = tempfile.mkdtemp(prefix="release_validation_")

    try:
        add("Cloning repository...")
        clone_result = run(
            [
                "git",
                "clone",
                "--quiet",
                "--no-single-branch",
                repo_url,
                tempdir
            ],
            check=False
        )

        if clone_result.returncode != 0:
            add("ERROR: Unable to clone the repository.")
            if clone_result.stderr.strip():
                add(clone_result.stderr.strip())
            summary = "Unable to clone"
            if "not found" in clone_result.stderr.lower():
                summary += ", Repository not found"
            return {"status": "error", "summary": summary, "report_lines": report_lines}

        add("Fetching latest branches and tags...")
        fetch_result = run(
            [
                "git",
                "fetch",
                "--all",
                "--tags",
                "--prune"
            ],
            cwd=tempdir,
            check=False
        )

        if fetch_result.returncode != 0:
            add("ERROR: Unable to fetch branches and tags.")
            if fetch_result.stderr.strip():
                add(fetch_result.stderr.strip())
            return {"status": "error", "summary": "Unable to fetch branches and tags", "report_lines": report_lines}

        old_ref = resolve_ref(tempdir, old_release)
        current_ref = resolve_ref(tempdir, current_release)

        if old_ref is None:
            add(f"ERROR: {old_release} not found.")
            return {"status": "error", "summary": f"{old_release} not found", "report_lines": report_lines}

        if current_ref is None:
            add(f"ERROR: {current_release} not found.")
            return {"status": "error", "summary": f"{current_release} not found", "report_lines": report_lines}

        add(f"Old Ref     : {old_ref}")
        add(f"Current Ref : {current_ref}")

        ancestor = subprocess.run(
            [
                "git",
                "merge-base",
                "--is-ancestor",
                old_ref,
                current_ref
            ],
            cwd=tempdir,
            capture_output=True,
            text=True
        )

        if ancestor.returncode == 0:
            add("✓ Previous release is ancestor of current release")
        else:
            add("✗ Previous release is NOT ancestor of current release")

        add("")
        add("Checking missing commits...")
        add("")

        log = run(
            [
                "git",
                "log",
                f"{current_ref}..{old_ref}",
                "--no-merges",
                "--pretty=format:%H|%an|%ad|%s",
                "--date=short"
            ],
            cwd=tempdir,
            check=False
        )

        if not log.stdout.strip():
            add("SUCCESS")
            add("No missing commits found.")
            return {"status": "success", "summary": "No missing commits", "report_lines": report_lines}

        add("Commits not reachable from current release (by hash)")
        add("-" * 70)

        commit_rows = [line for line in log.stdout.splitlines() if line.strip()]

        identical_patch_shas = get_identical_patch_shas(tempdir, current_ref, old_ref)

        verdict_text = {
            "present": "PRESENT - content found in current release",
            "not-required": (
                "NOT REQUIRED - nothing distinctive from this commit remains in the "
                "old release (reverted or rewritten there)"
            ),
            "reverted": "REVERTED - content was reverted in current release",
            "partial": "PARTIALLY PRESENT - some content is missing in current release",
            "missing": "MISSING - content not found in current release",
            "unverifiable": "UNVERIFIABLE - binary file differs between releases, check manually",
        }
        verdict_counts = dict.fromkeys(verdict_text, 0)

        for line in commit_rows:
            sha, author, date, message = line.split("|", 3)

            analysis = analyse_commit(
                tempdir,
                sha,
                message,
                old_ref,
                current_ref,
                identical_patch_shas
            )
            content = analysis["content"]
            verdict_counts[analysis["verdict"]] += 1

            add(f"Commit : {sha}")
            add(f"Author : {author}")
            add(f"Date   : {date}")
            add(f"Message: {message}")
            add(f"Verdict: {verdict_text[analysis['verdict']]}")

            if content["expected"]:
                percent = 100 * content["satisfied"] / content["expected"]
                add(
                    f"Content: {content['satisfied']}/{content['expected']} "
                    f"distinctive changes found in current release ({percent:.0f}%)"
                )
            else:
                add("Content: no distinctive changes to check")

            for item in analysis["evidence"]:
                add(f"Evidence: {item}")

            for path, details in content["problems"].items():
                add(f"   ! {path}")
                for detail in details[:MAX_LINES_SHOWN]:
                    add(f"       {detail}")
                if len(details) > MAX_LINES_SHOWN:
                    add(f"       ... {len(details) - MAX_LINES_SHOWN} more")

            for path in content["unverifiable"]:
                add(f"   ! {path} (binary, differs between releases)")

            files = run(
                [
                    "git",
                    "show",
                    "--pretty=",
                    "--name-only",
                    sha
                ],
                cwd=tempdir,
                check=False
            )

            add("Files Changed")

            for file_name in files.stdout.splitlines():
                if file_name.strip():
                    add(f"   - {file_name}")

            add("-" * 70)

        add("Trial merge of old release into current release")
        add("-" * 70)

        lacking = []
        merge_result = trial_merge(tempdir, current_ref, old_ref)

        if merge_result is None:
            add("Skipped (needs git 2.38 or newer).")
        else:
            lacking, conflicted = merge_result

            if lacking:
                add(f"{len(lacking)} file(s) have old-release changes that current release lacks:")
                for file_name in lacking:
                    add(f"   ! {file_name}")
            else:
                add("No file has old-release changes that would merge cleanly into current release.")

            if conflicted:
                add(
                    f"{len(conflicted)} file(s) changed differently in both releases "
                    "(inconclusive here, covered by the content check above):"
                )
                for file_name in conflicted:
                    add(f"   - {file_name}")

        add("")

        failed = sum(
            verdict_counts[name]
            for name in ["reverted", "partial", "missing", "unverifiable"]
        )

        add("Summary")
        add("-" * 70)
        add(f"Present              : {verdict_counts['present']}")
        add(f"Not required         : {verdict_counts['not-required']}")
        add(f"Partially present    : {verdict_counts['partial']}")
        add(f"Missing              : {verdict_counts['missing']}")
        add(f"Reverted in current  : {verdict_counts['reverted']}")
        add(f"Unverifiable         : {verdict_counts['unverifiable']}")
        add(f"Files lacking changes: {len(lacking)} (trial merge)")
        add("")

        if failed == 0 and not lacking:
            add("SUCCESS")
            add("The content of every old-release commit is in the current release.")
            return {
                "status": "success",
                "summary": f"No missing commits ({len(commit_rows)} verified present by content)",
                "report_lines": report_lines
            }

        add("FAILED")
        if failed:
            add(f"{failed} commit(s) from the old release are not fully in the current release.")
        if lacking:
            add(f"{len(lacking)} file(s) have old-release changes that the current release lacks.")

        summary = (
            f"Missing commits ({verdict_counts['missing']}), "
            f"Partially present ({verdict_counts['partial']}), "
            f"Reverted ({verdict_counts['reverted']}), "
            f"Unverifiable ({verdict_counts['unverifiable']}), "
            f"Present ({verdict_counts['present'] + verdict_counts['not-required']})"
        )
        if lacking:
            summary += f", Files lacking changes ({len(lacking)})"
        return {"status": "missing_commits", "summary": summary, "report_lines": report_lines}

    finally:
        shutil.rmtree(tempdir, ignore_errors=True)


def main():
    parser = argparse.ArgumentParser()

    parser.add_argument("--repo")
    parser.add_argument("--old")
    parser.add_argument("--current")
    parser.add_argument("--csv", help="CSV file with repo, old, current columns")
    parser.add_argument("--report-file", help="Optional file to write the combined report")
    parser.add_argument(
        "--csv-output",
        help="Status CSV file to write (default: release_status_<YYYYMMDD_HHMMSS>.csv)"
    )

    args = parser.parse_args()

    username, token = get_github_credentials()

    if args.csv:
        comparisons = parse_comparison_rows(args.csv)
        if not comparisons:
            print("ERROR: No repositories found in CSV input.")
            sys.exit(2)
    else:
        if not args.repo or not args.old or not args.current:
            parser.error("Provide --repo, --old, and --current, or use --csv")
        comparisons = [{"repo": args.repo, "old": args.old, "current": args.current}]

    report_lines = []
    status_rows = []
    success_count = 0
    missing_commits_count = 0
    error_count = 0

    for index, item in enumerate(comparisons, start=1):
        if index > 1:
            report_lines.append("")

        result = compare_repo(item["repo"], item["old"], item["current"], username, token)
        report_lines.extend(result["report_lines"])

        if result["status"] == "success":
            success_count += 1
            status = f"✅ Success — {result['summary']}"
        elif result["status"] == "missing_commits":
            missing_commits_count += 1
            status = f"❌ {result['summary']}"
        else:
            error_count += 1
            status = f"⚠️ Error — {result['summary']}"

        status_rows.append([item["repo"], item["old"], item["current"], status])

    report_lines.append("")
    report_lines.append("SUMMARY")
    report_lines.append("-" * 70)
    report_lines.append(f"Total repositories: {len(comparisons)}")
    report_lines.append(f"Successful: {success_count}")
    report_lines.append(f"Missing commits: {missing_commits_count}")
    report_lines.append(f"Errors: {error_count}")

    for line in report_lines:
        print(line)

    if args.report_file:
        with open(args.report_file, "w", encoding="utf-8") as handle:
            handle.write("\n".join(report_lines))
        print(f"Report written to {args.report_file}")

    csv_output = args.csv_output or (
        f"release_status_{datetime.datetime.now().strftime('%Y%m%d_%H%M%S')}.csv"
    )

    # utf-8-sig so Excel shows the status symbols correctly
    with open(csv_output, "w", newline="", encoding="utf-8-sig") as handle:
        writer = csv.writer(handle)
        writer.writerow(["Repository", "Old Release", "Current Release", "Status"])
        writer.writerows(status_rows)
    print(f"Status CSV written to {csv_output}")

    if error_count:
        sys.exit(2)

    if missing_commits_count:
        sys.exit(1)

    sys.exit(0)


if __name__ == "__main__":
    main()
