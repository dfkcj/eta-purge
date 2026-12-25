package io.github.etapurge;

import android.content.SharedPreferences;
import android.util.Log;

import java.util.ArrayList;
import java.util.List;

import io.github.etapurge.hook.ContextHooks;
import io.github.etapurge.hook.HookInstaller;
import io.github.etapurge.hook.HookRuntime;
import io.github.libxposed.api.XposedInterface.HookHandle;
import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam;
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam;

/**
 * Eta Purge 模块入口（libxposed API 102）。
 *
 * <p>作用域：io.github.mangi.eta（原版 Eta）与 io.github.mangi.eta.coexist（二改版
 * eta-flat 共存包）。仅在目标主进程安装 Prompt / 重试 / 压缩 / 权限 / 子代理相关 Hook；
 * :voice、:recognition 等辅助进程只读取配置，不安装 Hook。</p>
 */
public class ModuleMain extends XposedModule {
    private static final String TAG = "EtaPurge";
    private final List<HookHandle> handles = new ArrayList<>();

    @Override
    public void onModuleLoaded(ModuleLoadedParam param) {
        HookRuntime.setModule(this);
        try {
            HookRuntime.setModuleInfo(getModuleApplicationInfo());
            HookRuntime.loadDefaultPromptFromModuleApk();
            HookRuntime.loadPatchTableFromModuleApk();
            HookRuntime.migrateLegacyFiles();
        } catch (Throwable ignored) {
        }
        String process = param.getProcessName();
        HookRuntime.setProcessName(process);
        if (PurgeConfig.isTargetPackage(process)) HookRuntime.setTargetPackage(PurgeConfig.basePackage(process));
        HookRuntime.setModuleLoaded(true);
        HookRuntime.recordHook("module.loaded", "core", "模块已在进程加载",
                HookRuntime.STATE_INSTALLED, "process=" + process);
        try {
            SharedPreferences remote = getRemotePreferences(PurgeConfig.GROUP);
            HookRuntime.setPrefs(remote);
        } catch (Throwable t) {
            log(Log.WARN, TAG, "RemotePreferences unavailable: " + t.getClass().getSimpleName());
        }
        // 尽早尝试获取宿主 Context 并广播一条“模块已加载”状态；失败不影响后续安装。
        try {
            HookRuntime.resolveHostContext();
            HookRuntime.broadcastStatus();
        } catch (Throwable t) {
            log(Log.WARN, TAG, "early status failed: " + t.getClass().getSimpleName());
        }
        // 兜底：此刻目录/Context 可能都还没就绪，延迟再落一次盘，保证状态文件一定有内容
        HookRuntime.scheduleStatusWrite();
        log(Log.INFO, TAG, "loaded process=" + process + " framework=" + getFrameworkName()
                + " api=" + getApiVersion());
    }

    @Override
    public void onPackageReady(PackageReadyParam param) {
        String targetPackage = param.getPackageName();
        if (!PurgeConfig.isTargetPackage(targetPackage)) return;
        HookRuntime.setTargetPackage(targetPackage);
        String process = HookRuntime.processName();
        if (!PurgeConfig.isTargetMainProcess(process)) {
            log(Log.INFO, TAG, "skip hooks in secondary process " + process);
            return;
        }
        try {
            ContextHooks.install(this);
        } catch (Throwable t) {
            log(Log.WARN, TAG, "context fallback hooks failed: " + t.getClass().getSimpleName());
        }
        try {
            List<HookHandle> installed = HookInstaller.install(
                    this, param.getApplicationInfo(), param.getClassLoader(), process);
            handles.addAll(installed);
            log(Log.INFO, TAG, "Eta hooks installed: " + installed.size());
        } catch (Throwable t) {
            HookRuntime.setInstallError(t.getClass().getSimpleName() + ": " + t.getMessage());
            HookRuntime.recordHook("install.error", "core", "Hook 安装异常",
                    HookRuntime.STATE_FAILED, HookRuntime.installError());
            HookRuntime.broadcastStatus();
            log(Log.ERROR, TAG, "hook install failed", t);
        }
    }
}
