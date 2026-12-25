#!/usr/bin/env python3
"""Eta Purge 目标锚点自动重定位（供 Eta 自己升级后使用，无需重新编译模块）。

用法（在 Eta 的 Linux 终端里）：
    pip install androguard
    python3 reanchor.py /data/app/~~xxx/io.github.mangi.eta-xxx/base.apk \
        --out /sdcard/io.github.etapurge/targets.json

原理：模块按 Eta versionCode 隔离缓存，升级后缓存失效；随后依次尝试
① targets.json 覆盖 ② 已知版本映射 ③ 未混淆类名 ④ DexKit 字符串锚点。
本脚本把第 ① 步需要的描述符自动算出来并铺好，模块重启 Eta 后即可命中。

退出码：0 = 五项全部定位成功；1 = 有缺失（会打印原因）。
"""
import argparse
import json
import logging
import os
import sys
import zipfile


TARGETS = {
    "prompt.messages": {
        "desc": "系统提示词注入点 (AgentPromptBuilder.buildSystemMessages)",
        "anchors": [["<identity>", "<principles>"], ["<principles>", "<tool_routing>"],
                    ["</gui>", "</style>"], ["手机状态、个人记录或实时信息"]],
    },
    "retry.complete": {
        "desc": "模型响应重试点 (AgentModelRetry.complete)",
        "anchors": [["已重试", "已保留此前完成的工具结果"], ["已重试"], ["MODEL_RETRY"]],
    },
    "compaction.compact": {
        "desc": "上下文压缩兜底点 (AgentContextSession.compact)",
        "anchors": [["CONTEXT_CHECKPOINT_FAILED"], ["CONTEXT_SUMMARY_FAILED"],
                    ["CONTEXT_NOT_COMPACTABLE"]],
    },
    "permission.permissions": {
        "desc": "运行时权限策略点 (AgentRuntimePolicy.permissions)",
        "anchors": [["agent_terminal_tools", "agent_browser_tools", "agent_subagent_enabled"],
                    ["agent_terminal_tools", "agent_browser_tools"],
                    ["agent_auto_compaction_enabled", "agent_subagent_enabled"]],
    },
    "subagent.envelope": {
        "desc": "子代理上下文信封 (SubagentContextEnvelope.wrapInitialPrompt)",
        "anchors": [["delegation_depth: 1/1"], ["delegation_depth:"], ["subagent_context>"]],
    },
}


def parse_desc(desc):
    """Lpkg/Cls;->name(IILjava/lang/String;)V -> (class, name, params, ret)"""
    arrow = desc.index("->")
    cls = desc[:arrow]
    rest = desc[arrow + 2:]
    lp = rest.index("(")
    rp = rest.index(")", lp)
    name = rest[:lp]
    params = rest[lp + 1:rp].replace(" ", "")
    ret = rest[rp + 1:].strip()
    out = []
    i = 0
    while i < len(params):
        start = i
        while params[i] == "[":
            i += 1
        if params[i] == "L":
            i = params.index(";", i) + 1
        else:
            i += 1
        out.append(params[start:i])
    return cls, name, out, ret


def validate(target_id, desc, method_desc, method_name):
    """与模块 TargetResolver 里的 Validator 等价。"""
    try:
        cls, name, params, ret = parse_desc(method_desc if method_desc else "")
    except Exception:
        return False
    if target_id == "prompt.messages":
        return len(params) == 9
    if target_id == "retry.complete":
        return len(params) == 7 and params[0] == "I" and ret != "V"
    if target_id == "compaction.compact":
        if ret == "V" or len(params) < 2 or len(params) > 3:
            return False
        return params[-1] == "I"
    if target_id == "permission.permissions":
        return len(params) == 1 and params[0] == "Landroid/content/SharedPreferences;"
    if target_id == "subagent.envelope":
        return len(params) >= 7 and ret == "Ljava/lang/String;"
    return False


def method_strings(method):
    code = method.get_code()
    if code is None:
        return set()
    try:
        insns = code.get_bc().get_instructions()
    except Exception:
        return set()
    out = set()
    for ins in insns:
        if ins.get_name() not in ("const-string", "const-string/jumbo"):
            continue
        raw = ins.get_output()
        # 输出形如：v0, "<identity>"；字符串里的引号会被转义
        q1 = raw.find('"')
        q2 = raw.rfind('"')
        if q1 < 0 or q2 <= q1:
            continue
        lit = raw[q1 + 1:q2]
        try:
            lit = lit.encode("utf-8").decode("unicode_escape").encode("latin-1").decode("utf-8")
        except Exception:
            pass
        out.add(lit)
    return out


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("apk")
    ap.add_argument("--out",
                    default="/sdcard/Android/data/io.github.etapurge/files/targets.json")
    ap.add_argument("--print-java", action="store_true")
    args = ap.parse_args()

    try:
        from androguard.core.dex import DEX
    except Exception:
        print("缺少 androguard：先执行  pip install androguard")
        return 2

    logging.disable(logging.CRITICAL)
    if not os.path.isfile(args.apk):
        print("找不到 APK：" + args.apk)
        return 2

    z = zipfile.ZipFile(args.apk)
    dex_names = [n for n in z.namelist() if n.endswith(".dex")]
    if not dex_names:
        print("APK 内没有 dex")
        return 2

    # 收集 (方法描述符) -> 字符串集合
    per_method = []  # (descriptor, name, strings)
    for dn in dex_names:
        d = DEX(z.read(dn))
        for c in d.get_classes():
            for m in c.get_methods():
                strings = method_strings(m)
                if not strings:
                    continue
                per_method.append((m.get_class_name() + "->" + m.get_name() + m.get_descriptor(),
                                   m.get_name(), strings))
    print(f"扫描 {len(dex_names)} 个 dex，含字符串常量方法 {len(per_method)} 个")

    result = {}
    problems = []
    for target_id, spec in TARGETS.items():
        found = None
        for anchors in spec["anchors"]:
            hits = [(desc, name) for (desc, name, strings) in per_method
                    if all(any(a in s for s in strings) for a in anchors)
                    and validate(target_id, desc, desc, name)]
            if len(hits) == 1:
                found = hits[0][0]
                break
            elif len(hits) > 1:
                problems.append(f"{target_id}: 锚点 {anchors} 命中 {len(hits)} 个，需人工确认")
                break
        if found:
            result[target_id] = found
            print(f"[OK] {target_id}: {found}")
        else:
            print(f"[MISS] {target_id} ({spec['desc']})：所有锚点组都没唯一命中")

    os.makedirs(os.path.dirname(args.out) or ".", exist_ok=True)
    with open(args.out, "w", encoding="utf-8") as f:
        json.dump(result, f, ensure_ascii=False, indent=1)
    print("已写入 " + args.out)

    if args.print_java:
        print("\n// 可直接替换 TargetResolver.KNOWN_402 的值")
        for k, v in result.items():
            print(f'KNOWN_402.put("{k}",\n        "{v}");')

    for p in problems:
        print("注意：" + p)
    missing = [k for k in TARGETS if k not in result]
    if missing:
        print("缺失项：" + ", ".join(missing) + " —— 把本文件与 hook.log 一起交给维护者")
        return 1
    print("全部 5 项定位成功：强停 Eta 再打开，状态页应显示 source=override")
    return 0


if __name__ == "__main__":
    sys.exit(main())
