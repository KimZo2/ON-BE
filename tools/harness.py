#!/usr/bin/env python3
"""Check ON work without creating issues, committing, pushing or merging."""
import argparse
import json
import re
import subprocess
from pathlib import Path

TAGS = "feat|fix|refactor|test|docs|chore|design|style|perf|build|ci|revert"
BASE = "develop"


def require(condition, message):
    if not condition:
        raise ValueError(message)


def output(*args):
    return subprocess.check_output(args, text=True).strip()


def branch_parts(branch):
    match = re.fullmatch(rf"({TAGS})/([1-9][0-9]*)", branch)
    require(match, "작업 브랜치는 tag/이슈번호 형식이어야 합니다.")
    return match.groups()


def check_title(title, number, tag=None):
    types = tag or TAGS
    require(re.fullmatch(rf"\[#{number}\]; ({types}): \S[^\n]*", title),
            "제목의 이슈 번호, 태그와 설명을 확인하세요.")


def check_pr(base, body, number):
    require(base == BASE, "일반 PR 대상은 develop입니다.")
    require(re.search(rf"^(Refs|Closes) #{number}[ \t]*$", body, re.M),
            "관련 이슈를 Refs #번호 또는 Closes #번호로 한 줄에 기록하세요.")
    require(re.search(r"^## 검증 결과\s*\n- \[[xX]\] \S", body, re.M),
            "검증 결과 첫 줄에 실제 통과한 검사와 결과를 적으세요.")


def check_paths(paths):
    for path in paths:
        name = Path(path).name.lower()
        if name in (".env.example", ".env.sample"):
            continue
        require(not (name == ".env" or name.startswith(".env.") or
                     name.endswith((".env", ".pem", ".key", ".p12", ".jks")) or
                     name in ("application.yml", "application.properties")),
                f"로컬 설정이나 키 파일을 제외하세요. {path}")


def check_issue(number):
    remote = output("git", "remote", "get-url", "origin")
    match = re.fullmatch(r"(?:git@github\.com:|https://github\.com/)(KimZo2/ON-(?:BE|FE))(?:\.git)?", remote)
    require(match, "origin이 ON 저장소인지 확인하세요.")
    repo = match.group(1)
    issue = json.loads(output("gh", "api", f"repos/{repo}/issues/{number}"))
    require("pull_request" not in issue and issue["state"] == "open", "열린 이슈가 필요합니다.")
    print(issue["html_url"], issue["title"], flush=True)
    return repo


def check_tree():
    require(not output("git", "diff", "--name-only"), "스테이징 후 수정된 파일이 있습니다.")
    require(not output("git", "ls-files", "--others", "--exclude-standard"),
            "추적하지 않은 파일을 확인하세요. 독립 작업은 별도 worktree를 사용하세요.")
    return output("git", "write-tree")


def verify(repo, base, paths):
    subprocess.run(["git", "-c", "core.whitespace=cr-at-eol", "diff", "--cached", "--check", base],
                   check=True)
    check_paths(paths)
    if any(p.startswith("tools/") for p in paths):
        subprocess.run(["python3", "-B", "-m", "unittest", "discover", "-s", "tools"], check=True)
    if all(p.endswith(".md") or p in ("tools/harness.py", "tools/test_harness.py") for p in paths):
        print("문서·하네스 범위만 변경됨. 앱 테스트는 별도로 실행하지 않습니다.")
    elif repo.endswith("-BE"):
        subprocess.run(["bash", "dev/local.sh", "test"] if Path("dev/local.sh").is_file()
                       else ["bash", "gradlew", "test"], check=True)
    else:
        subprocess.run(["npm", "run", "build"], cwd="on-fe", check=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="step", required=True)
    commands.add_parser("issue")
    commands.add_parser("test")
    commands.add_parser("commit").add_argument("title")
    pr = commands.add_parser("pr")
    pr.add_argument("--title", required=True)
    pr.add_argument("--base", required=True)
    pr.add_argument("--body-file", required=True, type=Path)
    args = parser.parse_args()

    require(not output("git", "rev-parse", "--show-prefix"), "저장소 루트에서 실행하세요.")
    branch = output("git", "branch", "--show-current")
    tag, number = branch_parts(branch)
    repo = check_issue(number)
    if args.step == "issue":
        return
    base = output("git", "merge-base", "HEAD", f"origin/{BASE}")
    tree = check_tree()
    stamp = Path(output("git", "rev-parse", "--git-path", "on-verified.json"))
    state = [repo, branch, base, tree]
    if args.step == "test":
        stamp.unlink(missing_ok=True)
        paths = output("git", "-c", "core.quotePath=false", "diff", "--cached",
                       "--name-only", "--no-renames", base).splitlines()
        require(paths, "검증할 변경이 없습니다.")
        verify(repo, base, paths)
        require(check_tree() == tree, "검사 중 변경이 발생했습니다. 다시 검증하세요.")
        stamp.write_text(json.dumps(state), encoding="utf8")
    else:
        require(stamp.exists() and json.loads(stamp.read_text()) == state,
                "현재 변경의 검증 기록이 없습니다. test부터 실행하세요.")
        if args.step == "commit":
            require(tree != output("git", "rev-parse", "HEAD^{tree}"), "커밋할 변경이 없습니다.")
            check_title(args.title, number)
        else:
            require(tree == output("git", "rev-parse", "HEAD^{tree}"), "먼저 커밋하세요.")
            check_title(args.title, number, tag)
            check_pr(args.base, args.body_file.read_text(encoding="utf8"), number)
            subjects = output("git", "log", "--no-merges", "--format=%s", f"{base}..HEAD").splitlines()
            require(subjects, "PR에 포함할 커밋이 없습니다.")
            for title in subjects:
                check_title(title, number)
    print(f"{args.step} OK · {branch} · tree {tree[:10]}")


if __name__ == "__main__":
    try:
        main()
    except (ValueError, OSError, subprocess.CalledProcessError) as exc:
        raise SystemExit(str(exc))
