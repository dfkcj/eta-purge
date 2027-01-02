#!/usr/bin/env python3
"""静态检查构建出的 Eta Purge APK 结构（不依赖设备）。"""
import re
import struct
import sys
import zipfile


def _dex_defined_classes(dex):
    """解析 dex 的 class_defs，返回真正「定义」在 dex 里的类描述符集合。"""
    try:
        if len(dex) < 0x70 or dex[:4] != b"dex\n":
            return set()
        string_ids_size, string_ids_off = struct.unpack_from("<II", dex, 56)
        type_ids_size, type_ids_off = struct.unpack_from("<II", dex, 64)
        class_defs_size, class_defs_off = struct.unpack_from("<II", dex, 96)

        def read_string(idx):
            off = struct.unpack_from("<I", dex, string_ids_off + idx * 4)[0]
            while dex[off] & 0x80:      # uleb128 长度前缀
                off += 1
            off += 1
            end = dex.index(b"\x00", off)
            return dex[off:end].decode("utf-8", "replace")

        out = set()
        for i in range(class_defs_size):
            type_idx = struct.unpack_from("<I", dex, class_defs_off + i * 32)[0]
            str_idx = struct.unpack_from("<I", dex, type_ids_off + type_idx * 4)[0]
            out.add(read_string(str_idx))
        return out
    except Exception:
        return set()



def main():
    if len(sys.argv) < 2:
        print("用法: python3 scripts/check-apk.py dist/etapurge-1.0.0.apk")
        return 2
    apk = sys.argv[1]
    z = zipfile.ZipFile(apk)
    names = set(z.namelist())
    errors = []

    # 1.7.5 起 staticScope=false，scope.list 已按设计移除，不再作为必需项
    required = [
        "AndroidManifest.xml",
        "resources.arsc",
        "classes.dex",
        "META-INF/xposed/module.prop",
        "META-INF/xposed/java_init.list",
        "META-INF/xposed/scope.list",
        "lib/arm64-v8a/libdexkit.so",
        "assets/webui/index.html",
        "assets/patches.json",
        "assets/default_prompt.txt",
    ]
    for r in required:
        if r not in names:
            errors.append(f"缺少 {r}")

    if "classes.dex" in names:
        dex = z.read("classes.dex")
        for needle in [
            b"Lio/github/etapurge/ModuleMain;",
            b"Lio/github/etapurge/MainActivity;",
            b"Lio/github/etapurge/hook/TargetResolver;",
            b"Lorg/luckypray/dexkit/DexKitBridge;",
            b"Lio/github/libxposed/service/XposedProvider;",
            b"Lio/github/libxposed/api/XposedModule;",
            b"etapurge.prompt.messages",
            b"etapurge.retry.complete",
            b"etapurge.compaction.compact",
            b"etapurge.permission.permissions",
            b"statusWriteError",
            b"moduleVersionSource",
        ]:
            if needle not in dex:
                errors.append(f"dex 缺少 {needle.decode()}")

    if "META-INF/xposed/java_init.list" in names:
        init = z.read("META-INF/xposed/java_init.list").decode().strip()
        if init != "io.github.etapurge.ModuleMain":
            errors.append(f"java_init.list 内容异常: {init}")

    if "META-INF/xposed/module.prop" in names:
        prop = z.read("META-INF/xposed/module.prop").decode()
        m_min = re.search(r"^minApiVersion=(\d+)$", prop, re.M)
        m_tgt = re.search(r"^targetApiVersion=(\d+)$", prop, re.M)
        if not m_min or m_min.group(1) not in ("100", "102"):
            errors.append("module.prop 缺少 minApiVersion=100（低版）或 102（标准版）")
        if not m_tgt or m_tgt.group(1) not in ("100", "102"):
            errors.append("module.prop 缺少 targetApiVersion=100（低版）或 102（标准版）")
        # staticScope=true + scope.list：LSPosed 锁定作用域，只能且默认勾选这些项。
        if "staticScope=true" not in prop:
            errors.append("module.prop 不是 staticScope=true（静态作用域要求锁定）")
        for meta in ("name", "description", "author", "version", "versionCode"):
            if not re.search(rf"(?m)^{meta}=", prop):
                errors.append(f"module.prop 缺少 {meta}=（LSPosed 列表显示不全）")

    if "META-INF/xposed/scope.list" in names:
        scope = [x.strip() for x in
                 z.read("META-INF/xposed/scope.list").decode().splitlines() if x.strip()]
        # 1.9.0 起同时支持二改版 eta-flat 的共存包名
        allowed = ["io.github.mangi.eta", "io.github.mangi.eta.coexist"]
        if scope != allowed:
            errors.append(f"scope.list 内容异常: {scope}（应为 {allowed}）")

    # Android 11+（targetSdk 30+）硬性要求：resources.arsc 必须 STORED 未压缩，
    # 且按 4 字节对齐；否则全新安装会报 INSTALL_FAILED_INVALID_APK / -124。
    if "resources.arsc" in names:
        zi = z.getinfo("resources.arsc")
        if zi.compress_type != zipfile.ZIP_STORED:
            errors.append("resources.arsc 被压缩存储（需 ZIP_STORED），"
                          "Android 11+ 全新安装会报 -124")
        else:
            name_len = len(zi.filename.encode("utf-8"))
            data_start = zi.header_offset + 30 + name_len + len(zi.extra)
            if data_start % 4 != 0:
                errors.append(f"resources.arsc 未 4 字节对齐（偏移 {data_start}）")

    # libxposed-api 必须是 compileOnly：LSPosed 加载模块时会用自己的类加载器
    # 提供 io.github.libxposed.api.*，dex 里再定义一份会冲突导致模块加载失败。
    # 注意：仅按字符串匹配会误报（引用 api 类的字符串也会留在字符串池里），
    # 这里必须解析 dex 的 class_defs 判断是否真的「定义」了这些类。
    if "classes.dex" in names:
        defined = _dex_defined_classes(z.read("classes.dex"))
        leaked = sorted(c for c in defined if "Lio/github/libxposed/api/" in c)
        print(f"  [INFO] dex 定义的 libxposed-api 类: {len(leaked)} 个")
        if leaked:
            errors.append(
                f"dex 里定义了 {len(leaked)} 个 io.github.libxposed.api.* 类"
                f"（如 {leaked[0]}）：libxposed-api 必须是 compileOnly，"
                "d8 输入不能包含 libxposed-api jar"
            )

    print(f"APK: {apk} ({len(names)} 个条目)")
    if errors:
        for e in errors:
            print("  [FAIL]", e)
        return 1
    print("  [OK] 结构、Xposed 元数据、关键 dex 符号全部存在（staticScope=true 已校验）")
    return 0


if __name__ == "__main__":
    sys.exit(main())
