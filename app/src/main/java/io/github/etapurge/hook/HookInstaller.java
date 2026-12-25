package io.github.etapurge.hook;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.util.Log;

import java.io.File;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

import io.github.etapurge.PurgeConfig;
import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;

/** 在 Eta 进程里解析目标并安装全部 Hook。 */
public final class HookInstaller {
    private HookInstaller() {}

    private static SharedPreferences.OnSharedPreferenceChangeListener prefsListener;

    public static List<XposedInterface.HookHandle> install(XposedModule module,
                                                           ApplicationInfo targetInfo,
                                                           ClassLoader classLoader,
                                                           String processName) {
        List<XposedInterface.HookHandle> handles = new ArrayList<>();
        HookRuntime.setProcessName(processName);
        HookRuntime.setTargetLoader(classLoader);
        HookRuntime.setTargetInfo(targetInfo);
        HookRuntime.resetStartedAt();

        HookRuntime.recordHook("eta.packageReady", "core", "Eta 进程收到 PackageReady",
                HookRuntime.STATE_INSTALLED, "process=" + processName);
        // 先载入上一轮（可能另一条进程）留下的累计命中，再开始本轮计数
        try {
            PatchEngine.loadStats(processName);
        } catch (Throwable ignored) {
        }
        Context host = HookRuntime.resolveHostContext();
        if (host != null) {
            HookRuntime.setHostContext(host);
            HookRuntime.registerStatusReceiver();
        } else {
            HookRuntime.recordHook("context", "core", "宿主 Context", HookRuntime.STATE_MISSING,
                    "ActivityThread 反射不可用，等待 Activity.onResume 兜底");
        }

        File cacheDir = new File(targetInfo.dataDir == null ? "/data/local/tmp" : targetInfo.dataDir,
                "cache/etapurge");
        if (!cacheDir.exists()) cacheDir.mkdirs();

        TargetResolver.Context ctx = new TargetResolver.Context();
        ctx.classLoader = classLoader;
        ctx.apkPath = targetInfo.sourceDir;
        ctx.cacheDir = cacheDir;
        ctx.versionCode = 0L;
        try {
            ctx.versionCode = host.getPackageManager()
                    .getPackageInfo(HookRuntime.targetPackage(), 0).getLongVersionCode();
        } catch (Throwable ignored) {
        }

        try {
            String flavor = TargetResolver.detectFlavor(ctx);
            HookRuntime.recordHook("target.flavor", "core", "目标版本识别",
                    HookRuntime.STATE_INSTALLED,
                    "package=" + HookRuntime.targetPackage() + ", flavor=" + flavor
                            + ", version=" + HookRuntime.targetVersionName());
        } catch (Throwable ignored) {
        }

        Method prompt = TargetResolver.resolvePromptMessages(ctx);
        if (prompt != null) {
            tryAdd(handles, () -> PromptHook.install(module, prompt), "prompt.messages", "prompt",
                    "系统提示词注入");
        } else {
            // eta-flat 4.7.x 把提示词正文拆进私有构建器：改在文本层注入同一套内容
            Method promptString = TargetResolver.resolvePromptString(ctx);
            if (promptString != null) {
                tryAdd(handles, () -> PromptHook.installString(module, promptString),
                        "prompt.string", "prompt", "系统提示词注入（文本构建器）");
                HookRuntime.recordHook("prompt.messages", "prompt", "系统提示词注入",
                        HookRuntime.STATE_SKIPPED, "改由 prompt.string 文本层注入");
            } else {
                recordMissing("prompt.messages", "prompt", "系统提示词注入");
            }
        }

        Method envelope = TargetResolver.resolveSubagentEnvelope(ctx);
        Method guard = TargetResolver.resolveSubagentGuard(ctx);
        XposedInterface.HookHandle guardHandle = null;
        if (guard != null) {
            try {
                guardHandle = SubagentHook.installGuard(module, guard);
            } catch (Throwable t) {
                HookRuntime.log(Log.WARN, "subagent guard hook failed", t);
            }
            if (guardHandle != null) {
                add(handles, guardHandle, "subagent.guard", "subagent", "子代理嵌套守卫");
            }
        } else {
            HookRuntime.recordHook("subagent.guard", "subagent", "子代理嵌套守卫",
                    HookRuntime.STATE_UNSUPPORTED,
                    "release 包中守卫已内联，无法单独 Hook；深度提升不可用");
        }
        if (envelope != null) {
            tryAdd(handles, () -> SubagentHook.installEnvelope(module, envelope), "subagent.envelope",
                    "subagent", "子代理上下文信封");
        } else {
            // eta-flat 等版本已移除信封构建器：记为“不支持”，不算安装失败
            HookRuntime.recordHook("subagent.envelope", "subagent", "子代理上下文信封",
                    HookRuntime.STATE_UNSUPPORTED, "当前版本未提供子代理信封（eta-flat 已移除）");
        }

        Method retry = TargetResolver.resolveModelRetry(ctx);
        if (retry != null) {
            tryAdd(handles, () -> RetryHook.install(module, retry), "retry.complete", "retry",
                    "拒绝重试 / 继续重试 / 预填充引导");
        } else {
            recordMissing("retry.complete", "retry", "拒绝重试 / 继续重试 / 预填充引导");
        }

        Method compactor = TargetResolver.resolveCompactor(ctx);
        if (compactor != null) {
            tryAdd(handles, () -> CompactionHook.install(module, compactor), "compaction.compact",
                    "compaction", "上下文压缩兜底");
        } else {
            recordMissing("compaction.compact", "compaction", "上下文压缩兜底");
        }

        Method permissions = TargetResolver.resolvePermissions(ctx);
        if (permissions != null) {
            tryAdd(handles, () -> PermissionHook.install(module, permissions), "permission.permissions",
                    "permission", "运行权限策略放宽");
        } else {
            recordMissing("permission.permissions", "permission", "运行权限策略放宽");
        }

        int overrideCount = TargetOverrides.size();
        if (overrideCount > 0) {
            HookRuntime.recordHook("targets.override", "core", "外部锚点覆盖 targets.json",
                    HookRuntime.STATE_INSTALLED, "entries=" + overrideCount);
        }
        int patchCount = io.github.etapurge.PatchTable.items().size();
        HookRuntime.recordHook("patches.loaded", "patches", "注入/清洗补丁表",
                patchCount >= 56 ? HookRuntime.STATE_INSTALLED : HookRuntime.STATE_FAILED,
                "count=" + patchCount);

        List<String> missingIds = new ArrayList<>();
        for (HookRuntime.Resolution r : HookRuntime.resolutions()) {
            if (HookRuntime.STATE_MISSING.equals(r.state)) missingIds.add(r.id);
        }
        if (!missingIds.isEmpty()) {
            HookRuntime.writeRepairFiles(targetInfo.sourceDir, missingIds);
        }

        attachPrefsListener(module);
        int installed = 0, failed = 0;
        for (HookRuntime.Entry e : HookRuntime.entries().values()) {
            if (HookRuntime.STATE_INSTALLED.equals(e.state)) installed++;
            else if (!"core".equals(e.group)
                    && !HookRuntime.STATE_UNSUPPORTED.equals(e.state)
                    && !HookRuntime.STATE_SKIPPED.equals(e.state)) failed++;
        }
        HookRuntime.recordHook("install.summary", "core", "Hook 安装汇总",
                failed == 0 ? HookRuntime.STATE_INSTALLED : HookRuntime.STATE_FAILED,
                "installed=" + installed + ", problem=" + failed);
        try {
            PatchEngine.saveStats();
        } catch (Throwable ignored) {
        }
        HookRuntime.broadcastStatus();
        HookRuntime.log(Log.INFO, "hooks installed: " + handles.size(), null);
        return handles;
    }

    private interface Installer {
        XposedInterface.HookHandle install();
    }

    private static void tryAdd(List<XposedInterface.HookHandle> handles, Installer installer,
                               String id, String group, String description) {
        try {
            add(handles, installer.install(), id, group, description);
        } catch (Throwable t) {
            HookRuntime.recordHook(id, group, description, HookRuntime.STATE_FAILED,
                    t.getClass().getSimpleName() + ": " + t.getMessage());
            HookRuntime.log(Log.WARN, "hook install failed: " + id, t);
        }
    }

    private static void add(List<XposedInterface.HookHandle> handles,
                            XposedInterface.HookHandle handle, String id, String group, String description) {
        if (handle == null) {
            HookRuntime.recordHook(id, group, description, HookRuntime.STATE_FAILED, "hook 返回 null");
            return;
        }
        handles.add(handle);
        HookRuntime.recordHook(id, group, description, HookRuntime.STATE_INSTALLED, null);
    }

    private static void recordMissing(String id, String group, String description) {
        HookRuntime.recordHook(id, group, description, HookRuntime.STATE_MISSING, "目标方法未解析到");
    }

    private static void attachPrefsListener(XposedModule module) {
        try {
            SharedPreferences p = HookRuntime.prefs();
            if (p == null) return;
            if (prefsListener != null) {
                try {
                    p.unregisterOnSharedPreferenceChangeListener(prefsListener);
                } catch (Throwable ignored) {
                }
            }
            prefsListener = new SharedPreferences.OnSharedPreferenceChangeListener() {
                @Override
                public void onSharedPreferenceChanged(SharedPreferences sharedPreferences, String key) {
                    HookRuntime.broadcastStatus();
                }
            };
            p.registerOnSharedPreferenceChangeListener(prefsListener);
        } catch (Throwable t) {
            HookRuntime.log(Log.WARN, "attach prefs listener failed", t);
        }
    }
}
