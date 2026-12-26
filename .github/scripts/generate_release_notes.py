#!/usr/bin/env python3
"""Generate Mygram release notes in the endstone-easybackuper style."""

import argparse
import json
import re
import subprocess
import sys


def run(cmd, check=True):
    return subprocess.run(cmd, check=check, capture_output=True, text=True)


def natural_key(value):
    return [(0, int(part)) if part.isdigit() else (1, part) for part in re.split(r"(\d+)", value) if part]


def get_commits(revision_range):
    fmt = "%H%x1f%s%x1f%an%x1f%ae%x1e"
    try:
        out = run(["git", "log", "--no-merges", f"--pretty=format:{fmt}", revision_range]).stdout
    except subprocess.CalledProcessError:
        return []
    commits = []
    for record in out.split("\x1e"):
        record = record.strip("\n")
        if not record.strip():
            continue
        parts = record.split("\x1f")
        if len(parts) < 4:
            continue
        sha, subject, name, email = parts[:4]
        commits.append({"sha": sha, "subject": subject, "name": name, "email": email})
    return commits


def gh_api_json(endpoint):
    try:
        proc = subprocess.run(["gh", "api", endpoint], capture_output=True, text=True, timeout=30)
        if proc.returncode != 0:
            return None
        return json.loads(proc.stdout)
    except Exception:
        return None


def fetch_login_map(repo, head, compare_base=None):
    login_map = {}
    data = None
    if compare_base:
        data = gh_api_json(f"repos/{repo}/compare/{compare_base}...{head}")
        if data:
            for item in data.get("commits", []):
                author = item.get("author") or {}
                if author.get("login"):
                    login_map[item.get("sha", "")] = author["login"]
    if not login_map:
        data = gh_api_json(f"repos/{repo}/commits?sha={head}&per_page=100")
        if isinstance(data, list):
            for item in data:
                author = item.get("author") or {}
                if author.get("login"):
                    login_map[item.get("sha", "")] = author["login"]
    return login_map


def login_for(commit, login_map):
    login = login_map.get(commit["sha"])
    if login:
        return login
    email_match = re.match(
        r"^(?:\d+\+)?([A-Za-z0-9-]+)@users\.noreply\.github\.com$",
        commit["email"].strip(),
    )
    if email_match:
        return email_match.group(1)
    if re.fullmatch(r"[A-Za-z0-9-]+", commit["name"].strip()):
        return commit["name"].strip()
    return None


def format_author(commit, login_map):
    login = login_for(commit, login_map)
    if login:
        return f"[**@{login}**](https://github.com/{login})"
    return commit["name"]


def categorize(subject):
    low = subject.strip().lower()
    if re.match(r"^(fix|bugfix|hotfix)(\(|!|:| )", low) or "修复" in subject or "bug" in low:
        return "fix"
    if re.match(r"^(feat|feature)(\(|!|:| )", low) or "新增" in subject or "新功能" in subject:
        return "feat"
    return "improve"


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--channel", required=True, choices=["beta", "release"])
    parser.add_argument("--tag", required=True)
    parser.add_argument("--base-version", required=True)
    parser.add_argument("--head", required=True)
    parser.add_argument("--short-sha", required=True)
    parser.add_argument("--version-code", required=True)
    parser.add_argument("--repo", required=True)
    parser.add_argument("--pr-number", default="")
    parser.add_argument("--output", required=True)
    args = parser.parse_args()

    repo_url = f"https://github.com/{args.repo}"
    commit_url = f"{repo_url}/commit/{args.head}"

    prev_release = ""
    compare_base = None
    full_changelog = ""
    if args.channel == "beta":
        try:
            run(["git", "rev-parse", "--verify", "origin/main"])
            main_ref = "origin/main"
        except subprocess.CalledProcessError:
            main_ref = "main"
        revision_range = f"{main_ref}..{args.head}"
        compare_base = "main"
        full_changelog = f"{repo_url}/compare/main...{args.tag}"
    else:
        release_tags = [
            tag
            for tag in run(["git", "tag", "--list"]).stdout.splitlines()
            if re.fullmatch(r"v.+?-release\.\d+", tag) and tag != args.tag
        ]
        if release_tags:
            prev_release = max(release_tags, key=natural_key)
            revision_range = f"{prev_release}..{args.head}"
            compare_base = prev_release
            full_changelog = f"{repo_url}/compare/{prev_release}...{args.tag}"
        else:
            revision_range = args.head

    commits = get_commits(revision_range)
    login_map = fetch_login_map(args.repo, args.head, compare_base)

    fix_lines = []
    feat_lines = []
    improve_lines = []
    raw_lines = []
    contributors = []

    for commit in commits:
        subject = commit["subject"].strip()
        sha = commit["sha"]
        short = sha[:7]
        link = f"{repo_url}/commit/{sha}"
        author_md = format_author(commit, login_map)
        raw_lines.append(f"- {subject} ([{short}]({link})) ({author_md})")

        login = login_for(commit, login_map)
        author_display = f"[**@{login}**](https://github.com/{login})" if login else author_md
        if author_display not in contributors:
            contributors.append(author_display)

        entry = f"- {subject} ([{short}]({link}))"
        category = categorize(subject)
        if category == "fix":
            fix_lines.append(entry)
        elif category == "feat":
            feat_lines.append(entry)
        else:
            improve_lines.append(entry)

    if args.channel == "beta":
        badge = "🧪"
        type_label = "测试版"
        announcement = f"- 🧪 测试版 {args.tag} 发布"
        meta_extra = "累计更新：包含当前 Beta 周期（main...dev）全部改动"
    else:
        badge = "🚀"
        type_label = "正式版"
        announcement = f"- 🎉 正式版 {args.tag} 发布"
        parts = []
        if args.pr_number:
            parts.append(f"合并 PR：#{args.pr_number}")
        if not prev_release:
            parts.append("首次正式发布")
        meta_extra = " · ".join(parts)

    meta_parts = [
        f"编译提交：[{args.short_sha}]({commit_url})",
        f"versionCode {args.version_code}",
    ]
    if meta_extra:
        meta_parts.append(meta_extra)

    lines = [
        f"## **{badge} {type_label}: Mygram {args.tag}**",
        "",
        "> " + " · ".join(meta_parts),
        "",
        "### **📝 更新内容 · Changes**",
        "",
    ]

    if fix_lines:
        lines.extend(["### **🐛 修复**", *fix_lines, ""])

    lines.extend(["### **✨ 新增**", announcement, *feat_lines, ""])

    if improve_lines:
        lines.extend(["### **🔧 改进**", *improve_lines, ""])

    lines.extend(
        [
            "<details>",
            "<summary>📋 原始提交记录</summary>",
            "",
            *(raw_lines or ["- 无新提交"]),
            "",
            "</details>",
            "",
            "### **👥 贡献者 · Contributors**",
            ", ".join(contributors) if contributors else "（暂无）",
        ]
    )

    if full_changelog:
        lines.extend(["", f"**Full Changelog**: {full_changelog}"])

    notes = "\n".join(lines).rstrip() + "\n"
    with open(args.output, "w", encoding="utf-8") as f:
        f.write(notes)

    print(notes)


if __name__ == "__main__":
    sys.exit(main())