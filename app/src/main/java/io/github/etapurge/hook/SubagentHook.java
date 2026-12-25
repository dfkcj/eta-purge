package io.github.etapurge.hook;

import android.content.SharedPreferences;
import android.util.Log;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import io.github.etapurge.PurgeConfig;
import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;

/**
 * 子代理嵌套深度提升（对应 dsh-purge 的 maxDepth 放宽）。
 *
 * <p>只有守卫 hook 可用时才改写上下文信封，避免“告诉模型可以嵌套、实际被拒绝”的错配。
 * Eta 4.0.2 release 中守卫已被 R8 内联、Eta Flat 4.7.2 已移除守卫类，
 * 因此该集成在这两个版本的 release 上都标记为 unsupported。</p>
 */
public final class SubagentHook {
    private SubagentHook() {}

    private static final String OLD_DEPTH =
            "delegation_depth: 1/1 (do not call `subagent` again; execute directly)";
    private static final String NEW_DEPTH =
            "delegation_depth: 1/10 (nested `subagent` calls are allowed up to 10 levels; " +
            "execute directly when no split is needed)";
    private static final String[] SUBAGENT_TOOL_NAMES = { "subagent", "subagent_profile" };

    private static volatile boolean guardBypassAvailable;
    private static volatile Object allowDecision;

    public static void setGuardBypassAvailable(boolean available) {
        guardBypassAvailable = available;
    }

    public static XposedInterface.HookHandle installEnvelope(XposedModule module, Method target) {
        return module.hook(target)
                .setPriority(XposedInterface.PRIORITY_DEFAULT)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId("etapurge.subagent.envelope")
                .intercept(chain -> {
                    Object result = chain.proceed();
                    try {
                        SharedPreferences prefs = HookRuntime.prefs();
                        if (!guardBypassAvailable) return result;
                        if (!PurgeConfig.getBool(prefs, PurgeConfig.KEY_MASTER)) return result;
                        if (!PurgeConfig.enabled(prefs, PurgeConfig.KEY_SUBAGENT_DEPTH_ENABLED)) return result;
                        if (result instanceof String) {
                            String s = (String) result;
                            if (s.contains(OLD_DEPTH)) return s.replace(OLD_DEPTH, NEW_DEPTH);
                        }
                        return result;
                    } catch (Throwable t) {
                        HookRuntime.log(Log.WARN, "subagent envelope failed", t);
                        return result;
                    }
                });
    }

    public static XposedInterface.HookHandle installGuard(XposedModule module, Method target) {
        // 解析 Allow 单例（Kotlin data object）
        Class<?> decision = target.getReturnType();
        try {
            for (Class<?> nested : decision.getDeclaredClasses()) {
                if (nested.getSimpleName().equals("Allow")) {
                    Field f = nested.getField("INSTANCE");
                    allowDecision = f.get(null);
                    break;
                }
            }
        } catch (Throwable t) {
            HookRuntime.log(Log.WARN, "resolve Allow decision failed", t);
        }
        if (allowDecision == null) {
            HookRuntime.recordHook("subagent.guard", "subagent", "子代理嵌套守卫",
                    HookRuntime.STATE_UNSUPPORTED, "未找到 ToolExecutionDecision.Allow");
            return null;
        }
        guardBypassAvailable = true;
        return module.hook(target)
                .setPriority(XposedInterface.PRIORITY_DEFAULT)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId("etapurge.subagent.guard")
                .intercept(chain -> {
                    Object result = chain.proceed();
                    try {
                        SharedPreferences prefs = HookRuntime.prefs();
                        if (!PurgeConfig.getBool(prefs, PurgeConfig.KEY_MASTER)) return result;
                        if (!PurgeConfig.enabled(prefs, PurgeConfig.KEY_SUBAGENT_DEPTH_ENABLED)) return result;
                        java.util.List<Object> args = chain.getArgs();
                        if (args.size() >= 1 && args.get(0) instanceof String) {
                            String tool = ((String) args.get(0)).trim();
                            for (String name : SUBAGENT_TOOL_NAMES) {
                                if (name.equals(tool)) return allowDecision;
                            }
                        }
                        return result;
                    } catch (Throwable t) {
                        HookRuntime.log(Log.WARN, "subagent guard failed", t);
                        return result;
                    }
                });
    }
}
