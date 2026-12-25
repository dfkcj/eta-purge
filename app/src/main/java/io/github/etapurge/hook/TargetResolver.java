package io.github.etapurge.hook;

import android.content.SharedPreferences;
import android.util.Log;

import org.luckypray.dexkit.DexKitBridge;
import org.luckypray.dexkit.query.FindMethod;
import org.luckypray.dexkit.query.enums.StringMatchType;
import org.luckypray.dexkit.query.matchers.MethodMatcher;
import org.luckypray.dexkit.result.MethodData;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.zip.ZipFile;

/**
 * 目标方法定位：已知版本映射 → 未混淆类名 → DexKit 字符串锚点。
 *
 * <p>Eta release 经过 R8 混淆，类名不可依赖；方法体里的字符串常量仍然保留，
 * 因此字符串锚点 + 形态校验是最稳定的定位方式。</p>
 */
public final class TargetResolver {
    private TargetResolver() {}

    public static final String GROUP_PROMPT = "prompt";
    public static final String GROUP_RETRY = "retry";
    public static final String GROUP_COMPACTION = "compaction";
    public static final String GROUP_PERMISSION = "permission";
    public static final String GROUP_SUBAGENT = "subagent";

    private static final long KNOWN_VERSION_CODE = 2026121601L; // Eta 4.0.2

    private static final Map<String, String> KNOWN_402 = new HashMap<>();
    static {
        KNOWN_402.put("prompt.messages",
                "Lnu;->a(Lsp;Ld66;Lzn;ZLli5;Lcp6;Ljava/lang/String;Lrj;Ljava/util/Set;)Lwu3;");
        KNOWN_402.put("retry.complete",
                "Ldf7;->h(ILba5;Lou;Lzu;Ld8;Lkn;Li5;)Ldr;");
        KNOWN_402.put("compaction.compact",
                "Ldi;->a(Ldi;I)V");
        KNOWN_402.put("permission.permissions",
                "Lcg2;->X(Landroid/content/SharedPreferences;)Lxw;");
        KNOWN_402.put("subagent.envelope",
                "Lv15;->C(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;ZZZZLcp6;)Ljava/lang/String;");
    }

    public static final class Context {
        public ClassLoader classLoader;
        public String apkPath;
        public File cacheDir;
        public long versionCode;
    }

    public static Method resolvePromptMessages(Context ctx) {
        return resolve(ctx, "prompt.messages", "prompt", "系统提示词注入点",
                new Validator() {
                    @Override
                    public boolean ok(Method m) {
                        return m.getParameterCount() == 9
                                && Collection.class.isAssignableFrom(m.getReturnType());
                    }
                },
                "io.github.mangi.eta.agent.model.AgentPromptBuilder", "buildSystemMessages", 9,
                new String[][] {
                        { "<identity>", "<principles>" },
                        { "<principles>", "<tool_routing>" },
                        { "</gui>", "</style>" },
                        { "手机状态、个人记录或实时信息" },
                        // eta-flat（二改版）4.7.x：提示词构建被拆到私有方法，
                        // 这里用 buildSystemMessages 方法体内必然存在的字面量兜底
                        { "memory_get", "skills_read" },
                        { "roleplay_boundary" },
                        { "memory_core" },
                });
    }

    /**
     * 提示词文本构建器兜底（eta-flat 4.7.x）：
     * 该版本把提示词正文拆进私有方法，buildSystemMessages 里只剩调用，
     * 此时直接 Hook 返回 String 的构建器，在文本层做清洗与追加注入。
     */
    public static Method resolvePromptString(Context ctx) {
        return resolve(ctx, "prompt.string", "prompt", "系统提示词文本构建器",
                new Validator() {
                    @Override
                    public boolean ok(Method m) {
                        return m.getReturnType() == String.class && m.getParameterCount() >= 3;
                    }
                },
                "io.github.mangi.eta.agent.model.AgentPromptBuilder", "buildCoreSystemPrompt", 10,
                new String[][] {
                        { "<identity>", "<principles>" },
                        { "<principles>", "<tool_routing>" },
                        { "<tool_routing>", "</gui>" },
                });
    }

    public static Method resolveModelRetry(Context ctx) {
        return resolve(ctx, "retry.complete", "retry", "模型响应重试点",
                new Validator() {
                    @Override
                    public boolean ok(Method m) {
                        Class<?>[] p = m.getParameterTypes();
                        return p.length == 7 && p[0] == int.class && m.getReturnType() != void.class;
                    }
                },
                "io.github.mangi.eta.agent.model.provider.AgentModelRetry", "complete", 7,
                new String[][] {
                        { "已重试", "已保留此前完成的工具结果" },
                        { "已重试" },
                        { "MODEL_RETRY" },
                        // eta-flat（二改版）4.7.x：MODEL_RETRY 已移除，按提示语定位
                        { "已重试", "次仍未恢复" },
                });
    }

    public static Method resolveCompactor(Context ctx) {
        return resolve(ctx, "compaction.compact", "compaction", "上下文压缩兜底点",
                new Validator() {
                    @Override
                    public boolean ok(Method m) {
                        if (m.getReturnType() != void.class) return false;
                        Class<?>[] p = m.getParameterTypes();
                        if (p.length == 2 && p[1] == int.class) return true;      // R8 默认参数桥接
                        if (p.length == 3 && p[0] == boolean.class
                                && p[1] == boolean.class && p[2] == boolean.class) return true; // 未混淆
                        return false;
                    }
                },
                "io.github.mangi.eta.agent.model.AgentContextSession", "compact", 3,
                new String[][] {
                        { "CONTEXT_CHECKPOINT_FAILED" },
                        { "CONTEXT_SUMMARY_FAILED" },
                        { "CONTEXT_NOT_COMPACTABLE" },
                });
    }

    public static Method resolvePermissions(Context ctx) {
        return resolve(ctx, "permission.permissions", "permission", "运行时权限策略点",
                new Validator() {
                    @Override
                    public boolean ok(Method m) {
                        Class<?>[] p = m.getParameterTypes();
                        if (p.length != 1 || p[0] != SharedPreferences.class) return false;
                        return Reflect.countFieldsOfType(m.getReturnType(), boolean.class) >= 6;
                    }
                },
                "io.github.mangi.eta.agent.runtime.AgentRuntimePolicy", "permissions", 1,
                new String[][] {
                        { "agent_terminal_tools", "agent_browser_tools", "agent_subagent_enabled" },
                        { "agent_terminal_tools", "agent_browser_tools" },
                        { "agent_auto_compaction_enabled", "agent_subagent_enabled" },
                });
    }

    public static Method resolveSubagentEnvelope(Context ctx) {
        Method m = resolve(ctx, "subagent.envelope", "subagent", "子代理上下文信封",
                new Validator() {
                    @Override
                    public boolean ok(Method m) {
                        return m.getParameterCount() >= 8
                                && m.getReturnType() == String.class;
                    }
                },
                "io.github.mangi.eta.agent.subagent.SubagentContextEnvelope",
                "wrapInitialPrompt", 9,
                new String[][] {
                        { "delegation_depth: 1/1" },
                        { "delegation_depth:" },
                        { "subagent_context>" },
                });
        if (m == null) {
            // eta-flat（二改版）4.7.x 已移除子代理信封构建器：这是版本差异，不是锚点漂移
            HookRuntime.recordResolution("subagent.envelope", "subagent", "子代理上下文信封",
                    HookRuntime.STATE_UNSUPPORTED, "当前版本未提供子代理信封（eta-flat 已移除）",
                    null, "none");
        }
        return m;
    }

    public static Method resolveSubagentGuard(Context ctx) {
        Method m = resolve(ctx, "subagent.guard", "subagent", "子代理嵌套守卫",
                new Validator() {
                    @Override
                    public boolean ok(Method m) {
                        return m.getParameterCount() == 3
                                && m.getParameterTypes()[0] == String.class
                                && m.getParameterTypes()[1] == String.class
                                && m.getParameterTypes()[2] == boolean.class;
                    }
                },
                "io.github.mangi.eta.agent.subagent.SubagentToolGuard", "evaluate", 3,
                new String[][] { null });
        if (m == null) {
            HookRuntime.recordResolution("subagent.guard", "subagent", "子代理嵌套守卫",
                    HookRuntime.STATE_UNSUPPORTED, "Eta release 中守卫被内联，仅 Debug 可 Hook",
                    null, "none");
        }
        return m;
    }

    public static Method resolveSystemMessageConstructor(Class<?> systemClass) {
        return null;
    }

    private interface Validator {
        boolean ok(Method m);
    }

    private static Method resolve(Context ctx, String id, String group, String desc,
                                  Validator validator, String debugClass, String debugMethod, int debugParams,
                                  String[][] anchorSets) {
        if (ctx == null) return null;
        Method m = null;
        String source = null;

        // 0) 外部覆盖 targets.json（Eta 升级后由 reanchor.py 生成，优先级最高）
        String override = TargetOverrides.get(id);
        if (override != null) {
            try {
                Method cand = Reflect.methodFromDescriptor(override, ctx.classLoader);
                if (validator.ok(cand)) {
                    m = cand;
                    source = "override";
                } else {
                    HookRuntime.log(Log.WARN, "override 形态校验失败: " + id, null);
                }
            } catch (Throwable t) {
                HookRuntime.log(Log.WARN, "override 无法解析: " + id + " " + t.getClass().getSimpleName(), null);
            }
        }

        // 1) 缓存
        String cached = m == null ? readCache(ctx, id) : null;
        if (cached != null) {
            try {
                m = Reflect.methodFromDescriptor(cached, ctx.classLoader);
                if (validator.ok(m)) {
                    source = "cache";
                } else {
                    m = null;
                }
            } catch (Throwable ignored) {
                m = null;
            }
        }

        // 2) 已知版本映射（不依赖 versionCode：应用 Android 可能把版本号读成 0；
        //    依赖形态校验防止命错方法）
        if (m == null && KNOWN_402.containsKey(id)) {
            String d = KNOWN_402.get(id);
            try {
                Method cand = Reflect.methodFromDescriptor(d, ctx.classLoader);
                if (validator.ok(cand)) {
                    m = cand;
                    source = "known";
                }
            } catch (Throwable ignored) {
            }
        }

        // 3) 未混淆类名（Debug 构建）
        if (m == null && debugClass != null) {
            try {
                Class<?> c = Class.forName(debugClass, false, ctx.classLoader);
                Method cand = findByNameAndCount(c, debugMethod, debugParams);
                if (cand != null && validator.ok(cand)) {
                    m = cand;
                    source = "debug-name";
                }
            } catch (Throwable ignored) {
            }
        }

        // 4) DexKit 字符串锚点（多组备选：提示词改写时后一组通常仍能命中）
        if (m == null && anchorSets != null) {
            int index = 0;
            for (String[] anchors : anchorSets) {
                index++;
                if (anchors == null || anchors.length == 0 || anchors[0] == null) continue;
                try {
                    Method cand = dexkitResolve(ctx, id, anchors, validator);
                    if (cand != null) {
                        m = cand;
                        source = "dexkit#" + index;
                        break;
                    }
                } catch (Throwable t) {
                    HookRuntime.log(Log.WARN, "DexKit 解析失败: " + id + " set#" + index, t);
                }
            }
        }

        if (m == null) {
            HookRuntime.recordResolution(id, group, desc, HookRuntime.STATE_MISSING,
                    "未找到唯一目标（Eta 版本或结构可能已变化）", null, null);
            return null;
        }
        String key = Reflect.methodKey(m);
        HookRuntime.recordResolution(id, group, desc, HookRuntime.STATE_INSTALLED,
                null, key, source);
        if (!"cache".equals(source)) writeCache(ctx, id, key);
        HookRuntime.log(Log.INFO, "resolve " + id + " via " + source + ": " + key, null);
        return m;
    }

    private static volatile String flavor;

    /** 识别目标是否为二改版：DexKit 里存在 eta-flat 仓库链接即视为二改。 */
    public static String detectFlavor(Context ctx) {
        String cached = flavor;
        if (cached != null) return cached;
        DexKitBridge bridge = getBridge(ctx);
        if (bridge == null) return flavor = "unknown";
        try {
            FindMethod find = new FindMethod();
            MethodMatcher matcher = new MethodMatcher();
            matcher.usingStrings(Arrays.asList("ZhengNan-dev/eta-flat"), StringMatchType.Contains, false);
            find.matcher(matcher);
            List<MethodData> found = bridge.findMethod(find);
            flavor = (found == null || found.isEmpty()) ? "eta" : "eta-flat";
        } catch (Throwable t) {
            HookRuntime.log(Log.WARN, "flavor detect failed", t);
            flavor = "unknown";
        }
        return flavor;
    }

    private static Method findByNameAndCount(Class<?> c, String name, int count) {
        Method match = null;
        for (Method m : c.getDeclaredMethods()) {
            if (!m.getName().equals(name) || m.getParameterCount() != count) continue;
            if (m.isSynthetic() || m.isBridge()) continue;
            if (match != null) return null; // 不唯一时不猜
            match = m;
        }
        return match;
    }

    private static Method dexkitResolve(Context ctx, String id, String[] anchors, Validator validator) {
        DexKitBridge bridge = getBridge(ctx);
        if (bridge == null) return null;
        FindMethod find = new FindMethod();
        MethodMatcher matcher = new MethodMatcher();
        matcher.usingStrings(Arrays.asList(anchors), StringMatchType.Contains, false);
        find.matcher(matcher);
        List<MethodData> found = bridge.findMethod(find);
        Method unique = null;
        String desc = null;
        int count = 0;
        for (MethodData md : found) {
            try {
                Method m = md.getMethodInstance(ctx.classLoader);
                if (!validator.ok(m)) continue;
                count++;
                unique = m;
                desc = md.getDescriptor();
            } catch (Throwable ignored) {
            }
        }
        if (count == 1 && unique != null) {
            HookRuntime.log(Log.INFO, "dexkit " + id + " unique match: " + desc, null);
            return unique;
        }
        HookRuntime.log(Log.WARN, "dexkit " + id + " matches=" + count, null);
        return null;
    }

    private static DexKitBridge bridge;
    private static boolean bridgeFailed;
    private static boolean nativeLoaded;

    private static synchronized DexKitBridge getBridge(Context ctx) {
        if (bridge != null) return bridge;
        if (bridgeFailed) return null;
        try {
            loadNative(ctx);
            DexKitBridge created = DexKitBridge.create(ctx.apkPath);
            if (created == null || !created.isValid()) {
                if (created != null) created.close();
                bridgeFailed = true;
                return null;
            }
            bridge = created;
            return bridge;
        } catch (Throwable t) {
            HookRuntime.log(Log.WARN, "DexKit 初始化失败", t);
            bridgeFailed = true;
            return null;
        }
    }

    private static synchronized void loadNative(Context ctx) throws Exception {
        if (nativeLoaded) return;
        try {
            System.loadLibrary("dexkit");
            nativeLoaded = true;
            return;
        } catch (Throwable ignored) {
        }
        File dir = new File(ctx.cacheDir, "native");
        if (!dir.exists()) dir.mkdirs();
        File out = new File(dir, "libdexkit.so");
        extractNativeFromModuleApk(out);
        System.load(out.getAbsolutePath());
        nativeLoaded = true;
    }

    private static void extractNativeFromModuleApk(File out) throws Exception {
        android.content.pm.ApplicationInfo info = HookRuntime.moduleInfo();
        if (info == null || info.sourceDir == null) throw new IllegalStateException("module apk path unavailable");
        String[] abis;
        if (android.os.Process.is64Bit()) {
            abis = android.os.Build.SUPPORTED_64_BIT_ABIS;
        } else {
            abis = android.os.Build.SUPPORTED_32_BIT_ABIS;
        }
        try (ZipFile zip = new ZipFile(info.sourceDir)) {
            String chosen = null;
            for (String abi : abis) {
                String entry = "lib/" + abi + "/libdexkit.so";
                if (zip.getEntry(entry) != null) {
                    chosen = entry;
                    break;
                }
            }
            if (chosen == null) chosen = "lib/arm64-v8a/libdexkit.so";
            java.util.zip.ZipEntry ze = zip.getEntry(chosen);
            if (ze == null) throw new IllegalStateException("libdexkit.so missing in module apk");
            long expected = ze.getSize();
            if (out.exists() && expected > 0 && out.length() == expected) return;
            try (InputStream in = zip.getInputStream(ze);
                 OutputStream os = new FileOutputStream(out)) {
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
                os.flush();
            }
            out.setReadable(true, false);
            out.setExecutable(true, false);
        }
    }

    private static File cacheFile(Context ctx) {
        if (!ctx.cacheDir.exists()) ctx.cacheDir.mkdirs();
        return new File(ctx.cacheDir, "resolved-" + ctx.versionCode + ".properties");
    }

    private static String readCache(Context ctx, String key) {
        try {
            File f = cacheFile(ctx);
            if (!f.exists()) return null;
            Properties p = new Properties();
            try (InputStream in = new java.io.FileInputStream(f)) {
                p.load(in);
            }
            return p.getProperty(key);
        } catch (Throwable t) {
            return null;
        }
    }

    private static synchronized void writeCache(Context ctx, String key, String value) {
        try {
            File f = cacheFile(ctx);
            Properties p = new Properties();
            if (f.exists()) {
                try (InputStream in = new java.io.FileInputStream(f)) {
                    p.load(in);
                }
            }
            p.setProperty(key, value);
            try (OutputStream out = new FileOutputStream(f)) {
                p.store(out, "eta-purge resolved targets");
            }
        } catch (Throwable ignored) {
        }
    }
}
