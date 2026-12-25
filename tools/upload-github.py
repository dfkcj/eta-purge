#!/usr/bin/env python3
"""把本地目录一次性提交到 GitHub 仓库（GitHub 手机 App 不支持上传文件夹，用这个）。

用法（在 Eta 的 Linux 终端或本机 Ubuntu）：
    python3 upload-github.py --owner <用户名> --repo eta-purge --token <PAT> \
        --dir /root/workspace/etapurge-github

依赖：仅 Python 标准库，无需安装任何东西。
Token：GitHub → Settings → Developer settings → Personal access tokens → Tokens (classic)，
勾选 repo 作用域。Token 只在本次运行使用，不会写入文件。

行为：
- 仓库不存在则新建（默认 public；--private 建私有）；
- 已存在则把内容作为一次新提交追加到 main；
- 目录中的 .git、build、dist 等会被自动忽略（与仓库 .gitignore 一致）。
"""
import argparse
import base64
import json
import os
import sys
import urllib.error
import urllib.request

API = "https://api.github.com"
SKIP_DIRS = {".git", "build", "dist", "build-local", ".gradle", ".idea", "libs"}


def call(method, path, token, body=None, expect=(200, 201)):
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(API + path, data=data, method=method)
    req.add_header("Authorization", "Bearer " + token)
    req.add_header("Accept", "application/vnd.github+json")
    req.add_header("Content-Type", "application/json")
    req.add_header("User-Agent", "eta-purge-uploader")
    try:
        with urllib.request.urlopen(req, timeout=60) as r:
            raw = r.read()
            return r.status, (json.loads(raw) if raw else {})
    except urllib.error.HTTPError as e:
        raw = e.read().decode(errors="replace")
        return e.code, {"message": raw[:500]}


def collect(root):
    files = []
    for dp, dn, fs in os.walk(root):
        dn[:] = [d for d in dn if d not in SKIP_DIRS]
        for f in fs:
            if f.endswith(".apk") or f.endswith(".idsig") or f.endswith(".aab"):
                continue
            p = os.path.join(dp, f)
            rel = os.path.relpath(p, root).replace(os.sep, "/")
            files.append((rel, p))
    return sorted(files)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--owner", required=True)
    ap.add_argument("--repo", default="eta-purge")
    ap.add_argument("--token", required=True)
    ap.add_argument("--dir", default=".")
    ap.add_argument("--branch", default="main")
    ap.add_argument("--message", default="Upload Eta Purge source")
    ap.add_argument("--private", action="store_true")
    args = ap.parse_args()

    root = os.path.abspath(args.dir)
    files = collect(root)
    if not files:
        print("目录为空：" + root)
        return 2
    print(f"待上传文件 {len(files)} 个（来自 {root}）")

    # 1) 仓库
    status, info = call("GET", f"/repos/{args.owner}/{args.repo}", args.token)
    if status == 404:
        status, info = call("POST", "/user/repos", args.token, {
            "name": args.repo, "private": bool(args.private),
            "auto_init": False, "description": "Eta Purge - LSPosed prompt/rule module for Eta",
        })
        if status not in (200, 201):
            print("创建仓库失败：", info.get("message"))
            return 1
        print("已创建仓库", args.owner + "/" + args.repo)
        # 空仓库还没有分支，先建一个空提交树
        status, tree = call("POST", f"/repos/{args.owner}/{args.repo}/git/trees", args.token,
                            {"tree": []})
        status, cm = call("POST", f"/repos/{args.owner}/{args.repo}/git/commits", args.token,
                          {"message": args.message, "tree": tree["sha"]})
        call("POST", f"/repos/{args.owner}/{args.repo}/git/refs", args.token,
             {"ref": "refs/heads/" + args.branch, "sha": cm["sha"]})
    elif status != 200:
        print("访问仓库失败：", info.get("message"))
        return 1

    # 2) 读取当前分支（可能不存在）
    status, ref = call("GET", f"/repos/{args.owner}/{args.repo}/git/ref/heads/{args.branch}", args.token)
    parent = None
    base_tree = None
    if status == 200:
        parent = ref["object"]["sha"]
        status, cm = call("GET", f"/repos/{args.owner}/{args.repo}/git/commits/{parent}", args.token)
        if status == 200:
            base_tree = cm.get("tree", {}).get("sha")
    else:
        # 空仓库或别的默认分支：尝试建分支
        status, ref = call("GET", f"/repos/{args.owner}/{args.repo}/git/ref/heads/main", args.token)
        if status == 200:
            parent = ref["object"]["sha"]
            status, cm = call("GET", f"/repos/{args.owner}/{args.repo}/git/commits/{parent}", args.token)
            if status == 200:
                base_tree = cm.get("tree", {}).get("sha")

    # 2.5) 空仓库：Git Data API 需要至少一个提交，先用 Contents API 引导出初始分支
    if not parent:
        boot = call("PUT", f"/repos/{args.owner}/{args.repo}/contents/.gitkeep", args.token, {
            "message": "init repository", "content": base64.b64encode(b"eta-purge\n").decode(),
        })
        if boot[0] not in (200, 201):
            # 可能默认分支不是 main，再查一次默认分支
            print("引导初始提交失败：", boot[1].get("message"))
            return 1
        status, ref = call("GET", f"/repos/{args.owner}/{args.repo}/git/ref/heads/{args.branch}", args.token)
        if status != 200:
            status, ref = call("GET", f"/repos/{args.owner}/{args.repo}/git/ref/heads/main", args.token)
        if status == 200:
            parent = ref["object"]["sha"]
            status, cm = call("GET", f"/repos/{args.owner}/{args.repo}/git/commits/{parent}", args.token)
            if status == 200:
                base_tree = cm.get("tree", {}).get("sha")

    # 3) 逐个上传 blob
    entries = []
    for i, (rel, path) in enumerate(files):
        with open(path, "rb") as fh:
            data = fh.read()
        status, blob = call("POST", f"/repos/{args.owner}/{args.repo}/git/blobs", args.token,
                            {"content": base64.b64encode(data).decode(), "encoding": "base64"})
        if status not in (200, 201):
            print(f"上传失败 {rel}: {blob.get('message')}")
            return 1
        mode = "100755" if os.access(path, os.X_OK) else "100644"
        entries.append({"path": rel, "mode": mode, "type": "blob", "sha": blob["sha"]})
        if (i + 1) % 10 == 0 or i + 1 == len(files):
            print(f"  blob {i + 1}/{len(files)}")

    # 4) tree → commit → 更新 ref
    tree_body = {"tree": entries}
    if base_tree:
        tree_body["base_tree"] = base_tree
    status, tree = call("POST", f"/repos/{args.owner}/{args.repo}/git/trees", args.token, tree_body)
    if status not in (200, 201) and any(e["path"].startswith(".github/workflows/") for e in entries):
        # 经典 PAT 没有 workflow 作用域时，GitHub 拒绝写入 .github/workflows/*（返回 404）
        entries = [e for e in entries if not e["path"].startswith(".github/workflows/")]
        tree_body = {"tree": entries}
        if base_tree:
            tree_body["base_tree"] = base_tree
        status, tree = call("POST", f"/repos/{args.owner}/{args.repo}/git/trees", args.token, tree_body)
        print("注意：Token 缺少 workflow 作用域，已跳过 .github/workflows/*（可稍后在网页补上）")
    if status not in (200, 201):
        print("创建 tree 失败：", tree.get("message"))
        return 1
    commit_body = {"message": args.message, "tree": tree["sha"]}
    if parent:
        commit_body["parents"] = [parent]
    status, cm = call("POST", f"/repos/{args.owner}/{args.repo}/git/commits", args.token, commit_body)
    if status not in (200, 201):
        print("创建 commit 失败：", cm.get("message"))
        return 1
    if parent:
        status, r = call("PATCH", f"/repos/{args.owner}/{args.repo}/git/refs/heads/{args.branch}",
                         args.token, {"sha": cm["sha"], "force": True})
    else:
        status, r = call("POST", f"/repos/{args.owner}/{args.repo}/git/refs", args.token,
                         {"ref": "refs/heads/" + args.branch, "sha": cm["sha"]})
    if status not in (200, 201):
        print("更新分支失败：", r.get("message"))
        return 1
    print("完成：" + f"https://github.com/{args.owner}/{args.repo}/tree/{args.branch}")
    print("提交：" + cm["sha"][:10])
    return 0


if __name__ == "__main__":
    sys.exit(main())
