#!/usr/bin/env python3
"""从 CHANGELOG.md 抽出指定版本的段落，输出为 Release 说明。"""
import re
import sys


def main():
    want = (sys.argv[1] if len(sys.argv) > 1 else "").lstrip("v")
    try:
        text = open("CHANGELOG.md", encoding="utf-8").read()
    except Exception:
        print("（仓库里没有 CHANGELOG.md）")
        return 0
    for block in re.split(r"^## ", text, flags=re.M)[1:]:
        title = block.splitlines()[0].strip()
        # 标题可能带后缀，如 "1.8.0（最终版）"，只取开头的版本号部分
        m = re.match(r"v?(\d+(?:\.\d+)*)", title)
        version = m.group(1) if m else title.split()[0].lstrip("v")
        if version == want:
            print("## " + block.strip())
            return 0
    print("## v%s\n\n详见本仓库提交记录。" % want)
    return 0


if __name__ == "__main__":
    sys.exit(main())
