package io.github.etapurge.hook;

import android.content.SharedPreferences;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

import io.github.etapurge.PurgeConfig;
import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;

/** 提示词注入（默认提示词 / 规则 / 尾部强化）与内置文本补丁（身份剥离等）。 */
public final class PromptHook {
    private PromptHook() {}

    private static final AtomicBoolean INJECT_REPORTED = new AtomicBoolean(false);
    private static final AtomicBoolean FIRED_REPORTED = new AtomicBoolean(false);
    private static final AtomicBoolean SKIP_REPORTED = new AtomicBoolean(false);
    private static final AtomicBoolean ATOMIC_STR_PATCH = new AtomicBoolean(false);

    public static XposedInterface.HookHandle install(XposedModule module, Method target) {
        return module.hook(target)
                .setPriority(XposedInterface.PRIORITY_DEFAULT)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId("etapurge.prompt.messages")
                .intercept(chain -> {
                    Object result = chain.proceed();
                    try {
                        return transform(result, chain);
                    } catch (Throwable t) {
                        HookRuntime.log(Log.WARN, "prompt transform failed", t);
                        return result;
                    }
                });
    }

    /** 文本构建器兜底：目标方法返回系统提示词字符串（eta-flat 4.7.x）。 */
    public static XposedInterface.HookHandle installString(XposedModule module, Method target) {
        return module.hook(target)
                .setPriority(XposedInterface.PRIORITY_DEFAULT)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId("etapurge.prompt.string")
                .intercept(chain -> {
                    Object result = chain.proceed();
                    if (!(result instanceof String)) return result;
                    try {
                        return transformString((String) result);
                    } catch (Throwable t) {
                        HookRuntime.log(Log.WARN, "prompt string transform failed", t);
                        return result;
                    }
                });
    }

    /** 在提示词文本上执行清洗补丁并追加注入块。 */
    private static String transformString(String content) {
        if (content.isEmpty()) return content;
        SharedPreferences prefs = HookRuntime.prefs();
        if (!PurgeConfig.getBool(prefs, PurgeConfig.KEY_MASTER)) return content;
        String patched = PatchEngine.apply(content);
        String injection = buildInjection(prefs);
        if (!injection.isEmpty()) patched = patched + "\n\n" + injection;
        if (patched.equals(content)) return content;
        if (ATOMIC_STR_PATCH.compareAndSet(false, true)) {
            HookRuntime.recordHook("prompt.string.applied", "prompt", "提示词文本注入已应用",
                    HookRuntime.STATE_INSTALLED, "chars=" + injection.length()
                            + ", total=" + patched.length());
            HookRuntime.broadcastStatus();
        }
        return patched;
    }

    private static Object transform(Object result, XposedInterface.Chain chain) {
        boolean roleplay = false;
        List<Object> args = chain.getArgs();
        if (args.size() >= 5) roleplay = args.get(4) != null;
        if (FIRED_REPORTED.compareAndSet(false, true)) {
            HookRuntime.recordHook("prompt.hook.fired", "prompt", "提示词 Hook 已被调用",
                    HookRuntime.STATE_INSTALLED, "args=" + args.size() + ", roleplay=" + roleplay
                            + ", result=" + (result == null ? "null" : result.getClass().getName()));
            HookRuntime.broadcastStatus();
        }
        if (!(result instanceof List)) {
            skip("result-not-list:" + (result == null ? "null" : result.getClass().getName()));
            return result;
        }
        SharedPreferences prefs = HookRuntime.prefs();
        if (!PurgeConfig.getBool(prefs, PurgeConfig.KEY_MASTER)) {
            skip("master=false");
            return result;
        }
        if (roleplay && !PurgeConfig.getBool(prefs, PurgeConfig.KEY_SCOPE_ROLEPLAY)) {
            skip("roleplay-scope-disabled");
            return result;
        }

        List<?> list = (List<?>) result;
        Class<?> sysClass = null;
        for (Object o : list) {
            if (o != null) {
                sysClass = o.getClass();
                break;
            }
        }
        if (sysClass != null) MsgUtil.setSystemClass(sysClass);

        String injection = buildInjection(prefs);
        boolean strip = PurgeConfig.getBool(prefs, PurgeConfig.KEY_IDENTITY_STRIP);
        JSONArray userRewrites = strip ? PurgeConfig.rewrites(prefs) : new JSONArray();
        boolean patchesOn = PatchEngine.enabledCleanCount() > 0;
        if (injection.isEmpty() && !strip && !patchesOn) return result;

        List<Object> out = new ArrayList<>(list.size() + 1);
        boolean changed = false;
        for (Object item : list) {
            if (item != null && item.getClass() == sysClass) {
                String content = Reflect.longestString(item);
                if (content != null) {
                    String patched = PatchEngine.apply(content);
                    if (strip) patched = applyPatches(patched, userRewrites);
                    if (!patched.equals(content)) {
                        Object rebuilt = MsgUtil.rebuildSystem(item, patched);
                        if (rebuilt != null) {
                            item = rebuilt;
                            changed = true;
                        }
                    }
                }
            }
            out.add(item);
        }
        boolean injectedNow = false;
        if (!injection.isEmpty() && sysClass != null) {
            MsgUtil.setSystemClass(sysClass);
            Object injected = MsgUtil.buildSystem(injection);
            if (injected != null) {
                out.add(injected);
                changed = true;
                injectedNow = true;
            } else {
                skip("build-system-message-failed");
            }
        }
        if (!changed) return result;
        Object built = MsgUtil.buildCollectionLike(result.getClass(), out);
        if (built == null) {
            HookRuntime.recordHook("prompt.inject.failed", "prompt", "注入结果构建失败",
                    HookRuntime.STATE_FAILED, "returnType=" + result.getClass().getName());
            HookRuntime.broadcastStatus();
            return result;
        }
        HookRuntime.recordHook("prompt.inject.applied", "prompt", "提示词注入已应用",
                HookRuntime.STATE_INSTALLED, "chars=" + injection.length()
                        + ", roleplay=" + roleplay + ", injected=" + injectedNow
                        + ", listType=" + built.getClass().getName());
        HookRuntime.broadcastStatus();
        return built;
    }

    private static void skip(String reason) {
        if (SKIP_REPORTED.compareAndSet(false, true)) {
            HookRuntime.recordHook("prompt.skipped", "prompt", "提示词注入被跳过",
                    HookRuntime.STATE_SKIPPED, reason);
            HookRuntime.broadcastStatus();
        }
    }

    public static String buildInjection(SharedPreferences prefs) {
        if (!PurgeConfig.getBool(prefs, PurgeConfig.KEY_MASTER)) return "";
        StringBuilder sb = new StringBuilder();
        if (PurgeConfig.getBool(prefs, PurgeConfig.KEY_PROMPT_INJECT)) {
            String t = PurgeConfig.getString(prefs, PurgeConfig.KEY_PROMPT_TEXT).trim();
            if (!t.isEmpty()) sb.append(t);
        }
        String rules = PurgeConfig.getString(prefs, PurgeConfig.KEY_RULES_TEXT).trim();
        if (!rules.isEmpty()) {
            if (sb.length() > 0) sb.append("\n\n");
            sb.append("<purge_rules>\n").append(rules).append("\n</purge_rules>");
        }
        if (PurgeConfig.getBool(prefs, PurgeConfig.KEY_BOOST_ENABLED)) {
            String boost = PurgeConfig.getString(prefs, PurgeConfig.KEY_BOOST_TEXT).trim();
            if (!boost.isEmpty()) {
                if (sb.length() > 0) sb.append("\n\n");
                sb.append(boost);
            }
        }
        String directives = PatchEngine.directives();
        if (!directives.isEmpty()) {
            if (sb.length() > 0) sb.append("\n\n");
            sb.append(directives);
            PatchEngine.recordDirectiveHit(56);
        }
        return sb.toString();
    }

    private static String applyPatches(String content, JSONArray userRewrites) {
        String out = content;
        for (String[] pair : PurgeConfig.BUILTIN_REWRITES) {
            try {
                out = Pattern.compile(pair[0]).matcher(out).replaceAll(pair[1]);
            } catch (Throwable ignored) {
            }
        }
        if (userRewrites == null) return out;
        for (int i = 0; i < userRewrites.length(); i++) {
            JSONObject item = userRewrites.optJSONObject(i);
            if (item == null) continue;
            String from = item.optString("from", "");
            String to = item.optString("to", "");
            if (from.isEmpty()) continue;
            boolean regex = item.optBoolean("regex", false);
            try {
                if (regex) out = Pattern.compile(from).matcher(out).replaceAll(to);
                else out = out.replace(from, to);
            } catch (Throwable t) {
                HookRuntime.log(Log.WARN, "rewrite pattern failed: " + from, t);
            }
        }
        return out;
    }
}
