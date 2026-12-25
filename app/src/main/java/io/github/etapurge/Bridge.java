package io.github.etapurge;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.webkit.JavascriptInterface;

import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.List;

import io.github.libxposed.service.HookedTarget;
import io.github.libxposed.service.XposedService;

/** WebUI 的 JS 桥。所有方法都在 WebView 的 JavaBridge 线程执行，可做网络操作。 */
public class Bridge {
    private final Context ctx;
    /** 保留 Activity 引用用于 finish()；getApplicationContext() 会丢掉 Activity 身份。 */
    private final Activity activity;

    public Bridge(Context ctx) {
        this.ctx = ctx.getApplicationContext();
        this.activity = ctx instanceof Activity ? (Activity) ctx : null;
    }

    private String ok() {
        return "{\"ok\":true}";
    }

    @JavascriptInterface
    public String ping() {
        return "pong";
    }

    @JavascriptInterface
    public String state() {
        JSONObject out = new JSONObject();
        // 每一项独立 try：单个子系统异常不能拖垮整份状态，
        // 否则 WebUI 首屏会拿到只有 error 字段的对象，渲染成全空白。
        try {
            JSONObject module = new JSONObject();
            module.put("packageName", ctx.getPackageName());
            module.put("versionName", UpdateManager.currentVersion(ctx));
            module.put("versionCode", versionCode(ctx));
            out.put("module", module);
        } catch (Throwable ignored) {
        }

        try {
            JSONObject eta = new JSONObject();
            String pkg = selectedTarget();
            PackageInfo etaInfo = null;
            try {
                etaInfo = ctx.getPackageManager().getPackageInfo(pkg, 0);
            } catch (Throwable ignored) {
            }
            eta.put("packageName", pkg);
            eta.put("label", PurgeConfig.TARGET_PACKAGE_COEXIST.equals(pkg) ? "Eta Flat" : "Eta");
            eta.put("installed", etaInfo != null);
            eta.put("versionName", etaInfo == null ? "" : String.valueOf(etaInfo.versionName));
            eta.put("versionCode", etaInfo == null ? 0L : etaInfo.getLongVersionCode());
            org.json.JSONArray targets = new org.json.JSONArray();
            for (String p : PurgeConfig.TARGET_PACKAGES) {
                JSONObject t = new JSONObject();
                boolean installed = false;
                String vn = "";
                long vc = 0L;
                try {
                    PackageInfo pi = ctx.getPackageManager().getPackageInfo(p, 0);
                    installed = true;
                    vn = String.valueOf(pi.versionName);
                    vc = pi.getLongVersionCode();
                } catch (Throwable ignored) {
                }
                t.put("packageName", p);
                t.put("installed", installed);
                t.put("versionName", vn);
                t.put("versionCode", vc);
                t.put("coexist", PurgeConfig.TARGET_PACKAGE_COEXIST.equals(p));
                t.put("label", PurgeConfig.TARGET_PACKAGE_COEXIST.equals(p) ? "Eta Flat" : "Eta");
                long reported = 0L;
                String rp = "";
                JSONObject rs = statusForTarget(p);
                if (rs != null) {
                    reported = rs.optLong("reportedAt", 0L);
                    rp = rs.optString("process", "");
                }
                if (reported == 0L) {
                    for (String dir : new String[]{PurgeConfig.targetFilesDir(p),
                            PurgeConfig.targetFilesDirAlt(p)}) {
                        File f = new File(dir, "hook-status.json");
                        if (f.exists()) reported = Math.max(reported, f.lastModified());
                    }
                }
                t.put("reportedAt", reported);
                t.put("reportedProcess", rp);
                t.put("selected", p.equals(pkg));
                targets.put(t);
            }
            eta.put("targets", targets);
            out.put("eta", eta);
        } catch (Throwable ignored) {
        }

        try { out.put("lsposed", lsposedJson()); } catch (Throwable ignored) { }
        try { out.put("config", ConfigSync.snapshot(ctx)); } catch (Throwable ignored) { }
        try { out.put("patches", PatchTable.toJson()); } catch (Throwable ignored) { }
        try { out.put("patchCount", PatchTable.items().size()); } catch (Throwable ignored) { }
        try { out.put("patchStats", patchStats(selectedTarget())); } catch (Throwable ignored) { }
        try { out.put("update", updateJson()); } catch (Throwable ignored) { }
        try { out.put("upstream", UpstreamManager.status(ctx)); } catch (Throwable ignored) { }
        try { out.put("etaChange", UpdateManager.etaChange(ctx)); } catch (Throwable ignored) { }
        try { out.put("installResult", installResultJson()); } catch (Throwable ignored) { }

        try {
            SharedPreferences st = ctx.getSharedPreferences(PurgeConfig.PREFS_STATUS, Context.MODE_PRIVATE);
            String selPkg = selectedTarget();
            // 1) 该目标自己的缓存（切回目标时不再空白）
            JSONObject hooks = cachedStatusFor(selPkg);
            if (hooks == null) hooks = new JSONObject();
            // 2) 文件里更新的那份（仍须属于当前目标）
            JSONObject fileStatus = readStatusFile();
            if (fileStatus != null && statusMatches(fileStatus, selPkg)
                    && fileStatus.optLong("reportedAt", 0L) >= hooks.optLong("reportedAt", 0L)) {
                hooks = fileStatus;
                storeStatus(fileStatus.toString());
            }
            // 3) 若手里仍不是当前目标的状态，放到 otherHooks 提示，不串台显示
            if (hooks.length() > 0 && !statusMatches(hooks, selPkg)) {
                out.put("otherHooks", hooks);
                hooks = new JSONObject();
            } else if (hooks.length() == 0) {
                JSONObject latestAny = cachedStatusFor(null);
                if (latestAny != null && !statusMatches(latestAny, selPkg)) out.put("otherHooks", latestAny);
            }
            out.put("hooks", hooks);
            out.put("hooksAt", st.getLong("latestAt", 0L));
        } catch (Throwable ignored) {
        }

        try { out.put("hookStatusFile", statusCandidates()); } catch (Throwable ignored) { }
        try { out.put("backups", BackupManager.list(ctx)); } catch (Throwable ignored) { }
        try { out.put("device", deviceJson()); } catch (Throwable ignored) { }
        return out.toString();
    }

    private long versionCode(Context c) {
        try {
            return c.getPackageManager().getPackageInfo(c.getPackageName(), 0).getLongVersionCode();
        } catch (Throwable t) {
            return PurgeConfig.MODULE_VERSION_CODE;
        }
    }

    private JSONObject deviceJson() {
        JSONObject o = new JSONObject();
        try {
            o.put("android", Build.VERSION.RELEASE);
            o.put("sdk", Build.VERSION.SDK_INT);
            o.put("model", Build.MODEL == null ? "" : Build.MODEL);
            o.put("abis", new JSONArray(java.util.Arrays.asList(Build.SUPPORTED_ABIS)));
        } catch (Throwable ignored) {
        }
        return o;
    }

    private JSONObject lsposedJson() {
        JSONObject o = new JSONObject();
        XposedService s = PurgeApp.service();
        try {
            o.put("bound", s != null);
            if (s == null) return o;
            o.put("framework", s.getFrameworkName());
            o.put("frameworkVersion", s.getFrameworkVersion());
            o.put("frameworkVersionCode", s.getFrameworkVersionCode());
            o.put("api", s.getApiVersion());
            JSONArray scope = new JSONArray();
            List<String> sc = s.getScope();
            if (sc != null) for (String p : sc) scope.put(p);
            o.put("scope", scope);
            JSONArray targets = new JSONArray();
            List<HookedTarget> running = s.getRunningTargets();
            if (running != null) {
                for (HookedTarget t : running) {
                    JSONObject j = new JSONObject();
                    j.put("process", t.getProcessName());
                    j.put("pid", t.getPid());
                    j.put("uid", t.getUid());
                    j.put("loadedVersionCode", t.getLoadedVersionCode());
                    j.put("state", t.getState() == null ? "" : String.valueOf(t.getState()));
                    targets.put(j);
                }
            }
            o.put("runningTargets", targets);
        } catch (Throwable t) {
            try {
                o.put("error", String.valueOf(t.getMessage()));
            } catch (Throwable ignored) {
            }
        }
        return o;
    }

    private JSONObject updateJson() {
        JSONObject o = UpdateManager.status(ctx);
        try {
            SharedPreferences local = ConfigSync.local(ctx);
            o.put("autoCheck", PurgeConfig.getBool(local, PurgeConfig.KEY_UPDATE_AUTO_CHECK));
            o.put("autoInstall", PurgeConfig.getBool(local, PurgeConfig.KEY_UPDATE_AUTO_INSTALL));
            o.put("intervalHours", PurgeConfig.getInt(local, PurgeConfig.KEY_UPDATE_INTERVAL_HOURS));
        } catch (Throwable ignored) {
        }
        return o;
    }

    private JSONObject installResultJson() {
        JSONObject o = new JSONObject();
        try {
            SharedPreferences p = ctx.getSharedPreferences(PurgeConfig.PREFS_UPDATE, Context.MODE_PRIVATE);
            o.put("code", p.getInt(InstallResultReceiver.KEY_INSTALL_STATUS_CODE, Integer.MIN_VALUE));
            o.put("message", p.getString(InstallResultReceiver.KEY_INSTALL_STATUS_MESSAGE, ""));
            o.put("at", p.getLong(InstallResultReceiver.KEY_INSTALL_STATUS_AT, 0L));
        } catch (Throwable ignored) {
        }
        return o;
    }

    @JavascriptInterface
    public String disclaimerState() {
        return Disclaimer.state(ctx).toString();
    }

    /** noMore=true 表示勾选「不再弹出」。 */
    @JavascriptInterface
    public void acceptDisclaimer(boolean noMore) {
        Disclaimer.accept(ctx, noMore);
    }

    @JavascriptInterface
    public void exitApp() {
        try {
            if (activity != null) {
                // 必须回主线程 finish，否则可能抛 CalledFromWrongThreadException
                activity.runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            activity.finish();
                        } catch (Throwable ignored) {
                        }
                    }
                });
            } else {
                Intent i = new Intent(Intent.ACTION_MAIN);
                i.addCategory(Intent.CATEGORY_HOME);
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                ctx.startActivity(i);
            }
        } catch (Throwable ignored) {
        }
    }

    @JavascriptInterface
    public String saveConfig(String json) {
        try {
            return ConfigSync.save(ctx, new JSONObject(json)).toString();
        } catch (Throwable t) {
            return err(t);
        }
    }

    @JavascriptInterface
    public String resetConfig() {
        return ConfigSync.reset(ctx).toString();
    }

    @JavascriptInterface
    public String pushConfig() {
        try {
            JSONObject o = new JSONObject();
            o.put("ok", ConfigSync.pushAll(ctx));
            return o.toString();
        } catch (Throwable t) {
            return err(t);
        }
    }

    @JavascriptInterface
    public String checkUpdate() {
        return UpdateManager.check(ctx, true).toString();
    }

    @JavascriptInterface
    public String clearEtaChange() {
        UpdateManager.clearEtaChange(ctx);
        JSONObject o = new JSONObject();
        try {
            o.put("ok", true);
        } catch (Throwable ignored) {
        }
        return o.toString();
    }

    /**
     * 一键导出诊断包：把状态文件、日志、配置、Eta/模块版本打成一个 zip，
     * 方便在 Eta 升级后把“哪里没对上”整包发出来。
     */
    @JavascriptInterface
    public String exportDiagnostics() {
        JSONObject out = new JSONObject();
        try {
            String stamp = new java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.ROOT)
                    .format(new java.util.Date());
            String name = "diagnostics-" + stamp + ".zip";
            File dir = new File("/sdcard/io.github.etapurge");
            if (!dir.exists()) dir.mkdirs();
            File target = dir.canWrite() ? new File(dir, name) : null;
            if (target == null) {
                File ext = ctx.getExternalFilesDir(null);
                if (ext == null) throw new IllegalStateException("无可写目录");
                target = new File(ext, name);
            }
            try (java.util.zip.ZipOutputStream zos =
                         new java.util.zip.ZipOutputStream(new java.io.FileOutputStream(target))) {
                addEntry(zos, "hook-status.json", readFileBytes("/sdcard/io.github.etapurge/hook-status.json"));
                addEntry(zos, "hook.log", readFileBytes("/sdcard/io.github.etapurge/hook.log"));
                addEntry(zos, "config.json", readFileBytes("/sdcard/io.github.etapurge/config.json"));
                String summary = new org.json.JSONObject()
                        .put("moduleVersion", UpdateManager.currentVersion(ctx))
                        .put("etaVersionName", UpdateManager.etaVersionName(ctx))
                        .put("etaVersionCode", UpdateManager.etaVersionCode(ctx))
                        .put("etaChange", UpdateManager.etaChange(ctx))
                        .put("upstream", UpstreamManager.status(ctx))
                        .put("state", new org.json.JSONObject(state()))
                        .put("exportedAt", System.currentTimeMillis())
                        .toString(2);
                addEntry(zos, "summary.json", summary.getBytes(StandardCharsets.UTF_8));
            }
            out.put("ok", true);
            out.put("path", target.getAbsolutePath());
        } catch (Throwable t) {
            try {
                out.put("ok", false);
                out.put("error", t.getClass().getSimpleName() + ": " + t.getMessage());
            } catch (Throwable ignored) {
            }
        }
        return out.toString();
    }

    private void addEntry(java.util.zip.ZipOutputStream zos, String name, byte[] data) {
        if (data == null) return;
        try {
            zos.putNextEntry(new java.util.zip.ZipEntry(name));
            zos.write(data);
            zos.closeEntry();
        } catch (Throwable ignored) {
        }
    }

    private byte[] readFileBytes(String path) {
        try {
            File f = new File(path);
            if (!f.canRead()) return null;
            byte[] buf = new byte[(int) Math.min(f.length(), 2L * 1024 * 1024)];
            int off = 0, n;
            try (FileInputStream in = new FileInputStream(f)) {
                while (off < buf.length && (n = in.read(buf, off, buf.length - off)) > 0) off += n;
            }
            byte[] out = new byte[off];
            System.arraycopy(buf, 0, out, 0, off);
            return out;
        } catch (Throwable t) {
            return null;
        }
    }

    @JavascriptInterface
    public String openUrl(String url) {
        JSONObject o = new JSONObject();
        try {
            if (url == null || !(url.startsWith("https://github.com/")
                    || url.startsWith("https://kingcharleslzy-ai.github.io/"))) {
                o.put("ok", false);
                o.put("error", "只允许打开 GitHub / 官方页面");
                return o.toString();
            }
            Intent i = new Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(i);
            o.put("ok", true);
        } catch (Throwable t) {
            try {
                o.put("ok", false);
                o.put("error", String.valueOf(t.getMessage()));
            } catch (Throwable ignored) {
            }
        }
        return o.toString();
    }

    /**
     * 打开页面时的自动检测：模块是否有新版本、上游规则是否发生变化。
     * 上游只在「规则文件变化」时才算需要提示；仅发版未改规则不提示。
     */
    @JavascriptInterface
    public String checkUpdateDialog() {
        JSONObject out = new JSONObject();
        try {
            JSONObject module = UpdateManager.check(ctx, true);
            JSONObject upstream = UpstreamManager.check(ctx);
            boolean showModule = module.optBoolean("updateAvailable", false);
            boolean showUpstream = upstream.optBoolean("ok", false)
                    && upstream.optBoolean("rulesChanged", false);
            out.put("ok", true);
            out.put("module", module);
            out.put("upstream", upstream);
            out.put("showModule", showModule);
            out.put("showUpstream", showUpstream);
        } catch (Throwable t) {
            try {
                out.put("ok", false);
                out.put("error", t.getClass().getSimpleName() + ": " + t.getMessage());
            } catch (Throwable ignored) {
            }
        }
        return out.toString();
    }

    /* ---------- 后台任务：网络检测/下载放到工作线程，避免阻塞 WebView 桥 ---------- */

    private final java.util.concurrent.ExecutorService bgExecutor =
            java.util.concurrent.Executors.newSingleThreadExecutor();
    private final java.util.Map<String, JSONObject> bgState =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** 启动一个后台任务；action = dialog / checkAll / checkUpstream / applyUpstream。 */
    @JavascriptInterface
    public String startAsync(String action) {
        JSONObject o = new JSONObject();
        try {
            if (action == null) action = "";
            final String act = action;
            JSONObject prev = bgState.get(act);
            if (prev != null && prev.optBoolean("running", false)) {
                o.put("ok", true);
                o.put("running", true);
                o.put("busy", true);
                return o.toString();
            }
            JSONObject st = new JSONObject();
            st.put("running", true);
            st.put("done", false);
            st.put("startedAt", System.currentTimeMillis());
            bgState.put(act, st);
            bgExecutor.submit(() -> {
                String result;
                long t0 = System.currentTimeMillis();
                try {
                    switch (act) {
                        case "dialog": result = checkUpdateDialog(); break;
                        case "checkAll": result = checkAllUpdates(); break;
                        case "checkUpstream": result = checkUpstream(); break;
                        case "applyUpstream": result = applyUpstream(); break;
                        case "checkUpdate": result = checkUpdate(); break;
                        case "installUpdate": result = installUpdate(); break;
                        case "refreshStatus": result = refreshHookStatus(); break;
                        default: result = "{\"ok\":false,\"error\":\"unknown action\"}";
                    }
                } catch (Throwable t) {
                    result = "{\"ok\":false,\"error\":\""
                            + t.getClass().getSimpleName() + "\"}";
                }
                JSONObject done = new JSONObject();
                try {
                    done.put("running", false);
                    done.put("done", true);
                    done.put("result", result);
                    done.put("elapsedMs", System.currentTimeMillis() - t0);
                    done.put("finishedAt", System.currentTimeMillis());
                } catch (Throwable ignored) {
                }
                bgState.put(act, done);
            });
            o.put("ok", true);
            o.put("running", true);
            o.put("busy", false);
        } catch (Throwable t) {
            try {
                o.put("ok", false);
                o.put("error", t.getClass().getSimpleName() + ": " + t.getMessage());
            } catch (Throwable ignored) {
            }
        }
        return o.toString();
    }

    /** 查询后台任务状态；未启动过返回 running=false, done=false。 */
    @JavascriptInterface
    public String asyncState(String action) {
        JSONObject o = new JSONObject();
        try {
            JSONObject st = bgState.get(action == null ? "" : action);
            if (st == null) {
                o.put("running", false);
                o.put("done", false);
            } else {
                o.put("running", st.optBoolean("running", false));
                o.put("done", st.optBoolean("done", false));
                if (st.has("result")) o.put("result", st.optString("result", ""));
                if (st.has("elapsedMs")) o.put("elapsedMs", st.optLong("elapsedMs", 0L));
            }
        } catch (Throwable t) {
            try {
                o.put("error", String.valueOf(t.getMessage()));
            } catch (Throwable ignored) {
            }
        }
        return o.toString();
    }

    @JavascriptInterface
    public String applyUpstream() {
        return UpstreamManager.apply(ctx).toString();
    }

    @JavascriptInterface
    public String checkUpstream() {
        return UpstreamManager.check(ctx).toString();
    }

    @JavascriptInterface
    public String checkAllUpdates() {
        return UpstreamManager.checkAll(ctx).toString();
    }

    @JavascriptInterface
    public String installUpdate() {
        return UpdateManager.downloadAndInstall(ctx).toString();
    }

    @JavascriptInterface
    public String backupNow(String label) {
        return BackupManager.backup(ctx, label).toString();
    }

    @JavascriptInterface
    public String listBackups() {
        return BackupManager.list(ctx).toString();
    }

    @JavascriptInterface
    public String restoreBackup(String id) {
        return BackupManager.restore(ctx, id).toString();
    }

    @JavascriptInterface
    public String deleteBackup(String id) {
        return BackupManager.delete(ctx, id).toString();
    }

    /**
     * 通过有序广播向 Eta 进程拉取一次状态，并合并三条通道：
     * 1) 有序广播回传结果（Eta 进程在运行且接收器已注册）；
     * 2) 普通广播触发 Hook 进程刷新状态文件后读取；
     * 3) 上次缓存的 SharedPreferences。
     * 返回 freshness，供 UI 区分“实时 / 上次运行时的状态 / 从未上报”。
     */
    @JavascriptInterface
    public String refreshHookStatus() {
        JSONObject o = new JSONObject();
        try {
            final long before = statusFileMtime();
            final CountDownLatch latch = new CountDownLatch(1);
            final String[] data = new String[1];
            BroadcastReceiver resultReceiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    try {
                        data[0] = getResultData();
                    } catch (Throwable ignored) {
                    }
                    latch.countDown();
                }
            };
            for (String target : PurgeConfig.TARGET_PACKAGES) {
                Intent ordered = new Intent(PurgeConfig.ACTION_REQUEST_STATUS);
                ordered.setPackage(target);
                ordered.addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES);
                try {
                    ctx.sendOrderedBroadcast(ordered, null, resultReceiver,
                            new Handler(Looper.getMainLooper()), Activity.RESULT_CANCELED, null, null);
                } catch (Throwable ignored) {
                }
            }
            latch.await(900, TimeUnit.MILLISECONDS);

            // 兼容非有序接收器：再发一条普通广播，让 Hook 进程写文件
            for (String target : PurgeConfig.TARGET_PACKAGES) {
                try {
                    Intent plain = new Intent(PurgeConfig.ACTION_REQUEST_STATUS);
                    plain.setPackage(target);
                    plain.addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES);
                    ctx.sendBroadcast(plain);
                } catch (Throwable ignored) {
                }
            }

            JSONObject got = null;
            String source = "";
            if (data[0] != null && !data[0].isEmpty()) {
                try {
                    got = new JSONObject(data[0]);
                    source = "broadcast";
                } catch (Throwable ignored) {
                }
            }
            if (got == null) {
                // 等文件 mtime 变化（Hook 进程写文件是异步的）。
                // 注意：这里跑在 WebView 的 JavaBridge 线程上，任何 sleep 都会
                // 直接阻塞 JS 调用队列，导致 WebUI 点击无响应甚至"卡死"。
                // 因此总等待上限压到 ~450ms，足够覆盖正常的文件落盘延迟。
                for (int i = 0; i < 3 && got == null; i++) {
                    try {
                        Thread.sleep(150);
                    } catch (InterruptedException ignored) {
                        break;
                    }
                    long now = statusFileMtime();
                    JSONObject f = readStatusFile();
                    if (f != null && (now != before || i > 1)) {
                        got = f;
                        source = "file";
                    }
                }
            }

            String selPkg2 = selectedTarget();
            if (got != null && !statusMatches(got, selPkg2)) got = null;
            boolean fresh = false;
            long ageMs = -1;
            if (got == null) {
                JSONObject c = cachedStatus();
                if (c != null && statusMatches(c, selPkg2)) got = c;
                source = got == null ? "" : "cache";
            }
            if (got != null) {
                long reportedAt = got.optLong("reportedAt", 0L);
                ageMs = reportedAt > 0 ? System.currentTimeMillis() - reportedAt : -1L;
                fresh = ageMs >= 0 && ageMs < 90_000L;
                storeStatus(got.toString());
            }
            o.put("ok", true);
            o.put("sent", true);
            o.put("received", got != null);
            o.put("fresh", fresh);
            o.put("ageMs", ageMs);
            o.put("source", source);
            o.put("storageAccess", hasAllFilesAccess());
            if (got != null) o.put("hooks", got);
        } catch (Throwable t) {
            return err(t);
        }
        return o.toString();
    }

    private JSONObject cachedStatus() {
        try {
            String latest = ctx.getSharedPreferences(PurgeConfig.PREFS_STATUS, Context.MODE_PRIVATE)
                    .getString("latest", "");
            if (latest == null || latest.isEmpty()) return null;
            return new JSONObject(latest);
        } catch (Throwable t) {
            return null;
        }
    }

    private File newestStatusFile() {
        // 用户显式选了目标时，优先读该目标的状态；没有文件再回退“最新的那份”
        try {
            String sel = selectedTarget();
            for (File f : statusFiles()) {
                String path = f.getAbsolutePath();
                if (path.contains("/" + sel + "/") && f.canRead()) return f;
            }
        } catch (Throwable ignored) {
        }
        File best = null;
        for (File f : statusFiles()) {
            try {
                if (!f.canRead()) continue;
                if (best == null || f.lastModified() > best.lastModified()) best = f;
            } catch (Throwable ignored) {
            }
        }
        return best;
    }

    private long statusFileMtime() {
        try {
            File f = newestStatusFile();
            return f == null ? -1L : f.lastModified();
        } catch (Throwable t) {
            return -1L;
        }
    }

    @JavascriptInterface
    public boolean hasAllFilesAccess() {
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                return android.os.Environment.isExternalStorageManager();
            }
            return ctx.checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE)
                    == android.content.pm.PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 打开“所有文件访问权限”设置页，让文件通道可用。 */
    @JavascriptInterface
    public String requestStorageAccess() {
        JSONObject o = new JSONObject();
        try {
            Intent i;
            if (Build.VERSION.SDK_INT >= 30) {
                i = new Intent(android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        android.net.Uri.parse("package:" + ctx.getPackageName()));
            } else {
                i = new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        android.net.Uri.parse("package:" + ctx.getPackageName()));
            }
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(i);
            o.put("ok", true);
        } catch (Throwable t) {
            try {
                o.put("ok", false);
                o.put("error", String.valueOf(t.getMessage()));
            } catch (Throwable ignored) {
            }
        }
        return o.toString();
    }

    /** 状态 JSON 是否属于指定目标包（老格式没有 targetPackage 时按 process 推断）。 */
    private boolean statusMatches(JSONObject st, String pkg) {
        if (st == null) return false;
        String p = st.optString("targetPackage", "");
        if (p.isEmpty()) p = st.optString("process", "");
        p = PurgeConfig.basePackage(p);
        return p.isEmpty() || p.equals(pkg);
    }

    /** 读取某目标包的状态 JSON（按候选目录顺序找第一份可读的）。 */
    private JSONObject statusForTarget(String pkg) {
        for (File f : statusFiles()) {
            try {
                if (!f.getAbsolutePath().contains("/" + pkg + "/")) continue;
                if (!f.canRead()) continue;
                try (FileInputStream in = new FileInputStream(f)) {
                    byte[] buf = new byte[(int) Math.min(f.length(), 256 * 1024)];
                    int off = 0, n;
                    while (off < buf.length && (n = in.read(buf, off, buf.length - off)) > 0) off += n;
                    return new JSONObject(new String(buf, 0, off, StandardCharsets.UTF_8));
                }
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    /** 读取某目标包累计的清洗命中统计（patch-stats-<pkg>.json）。 */
    private JSONObject patchStats(String pkg) {
        String name = "patch-stats-" + pkg + ".json";
        java.util.List<File> files = new java.util.ArrayList<>();
        files.add(new File(PurgeConfig.targetFilesDir(pkg), name));
        files.add(new File(PurgeConfig.targetFilesDirAlt(pkg), name));
        files.add(new File("/sdcard/Android/data/io.github.etapurge/files", name));
        files.add(new File("/storage/emulated/0/Android/data/io.github.etapurge/files", name));
        files.add(new File("/sdcard/io.github.etapurge", name));
        files.add(new File("/sdcard/Download/DSH-Go", name));
        File ext = ctx.getExternalFilesDir(null);
        if (ext != null) files.add(new File(ext, name));
        File best = null;
        for (File f : files) {
            try {
                if (!f.canRead()) continue;
                if (best == null || f.lastModified() > best.lastModified()) best = f;
            } catch (Throwable ignored) {
            }
        }
        if (best == null) return null;
        try (FileInputStream in = new FileInputStream(best)) {
            byte[] buf = new byte[(int) Math.min(best.length(), 512 * 1024)];
            int off = 0, n;
            while (off < buf.length && (n = in.read(buf, off, buf.length - off)) > 0) off += n;
            JSONObject o = new JSONObject(new String(buf, 0, off, StandardCharsets.UTF_8));
            o.put("file", best.getAbsolutePath());
            return o;
        } catch (Throwable t) {
            return null;
        }
    }

    @JavascriptInterface
    public String resetPatchStats() {
        JSONObject o = new JSONObject();
        try {
            long now = System.currentTimeMillis();
            ctx.getSharedPreferences(PurgeConfig.PREFS_LOCAL, Context.MODE_PRIVATE)
                    .edit().putLong(PurgeConfig.KEY_PATCH_STATS_RESET, now).apply();
            try {
                ConfigSync.pushAll(ctx);
            } catch (Throwable ignored) {
            }
            o.put("ok", true);
            o.put("at", now);
            o.put("note", "已请求清零；Eta 下一次请求时生效");
        } catch (Throwable t) {
            try {
                o.put("ok", false);
                o.put("error", String.valueOf(t.getMessage()));
            } catch (Throwable ignored) {
            }
        }
        return o.toString();
    }

    /** 用户在 UI 里选中的目标包；未选或已卸载时回退自动判断。 */
    private String selectedTarget() {
        String want = null;
        try {
            want = ctx.getSharedPreferences(PurgeConfig.PREFS_LOCAL, Context.MODE_PRIVATE)
                    .getString(PurgeConfig.KEY_TARGET_PACKAGE, null);
        } catch (Throwable ignored) {
        }
        if (want != null && PurgeConfig.isTargetPackage(want) && installed(want)) return want;
        return preferredTarget();
    }

    private boolean installed(String pkg) {
        try {
            ctx.getPackageManager().getPackageInfo(pkg, 0);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    @JavascriptInterface
    public String setTarget(String pkg) {
        JSONObject o = new JSONObject();
        try {
            if (!PurgeConfig.isTargetPackage(pkg)) throw new IllegalArgumentException("不在支持列表");
            if (!installed(pkg)) throw new IllegalStateException("未安装 " + pkg);
            ctx.getSharedPreferences(PurgeConfig.PREFS_LOCAL, Context.MODE_PRIVATE)
                    .edit().putString(PurgeConfig.KEY_TARGET_PACKAGE, pkg).apply();
            o.put("ok", true);
            o.put("target", pkg);
        } catch (Throwable t) {
            try {
                o.put("ok", false);
                o.put("error", String.valueOf(t.getMessage()));
            } catch (Throwable ignored) {
            }
        }
        return o.toString();
    }

    /** 优先展示的目标包：已安装 + 状态最新；都没装时回退原版包名。 */
    private String preferredTarget() {
        String best = null;
        long bestAt = -1L;
        for (String pkg : PurgeConfig.TARGET_PACKAGES) {
            try {
                ctx.getPackageManager().getPackageInfo(pkg, 0);
            } catch (Throwable ignored) {
                continue;
            }
            if (best == null) best = pkg;
            for (String dir : new String[]{PurgeConfig.targetFilesDir(pkg),
                    PurgeConfig.targetFilesDirAlt(pkg)}) {
                long at = new File(dir, "hook-status.json").lastModified();
                if (at > bestAt) {
                    bestAt = at;
                    best = pkg;
                }
            }
        }
        return best == null ? PurgeConfig.TARGET_PACKAGE : best;
    }

    private void storeStatus(String json) {
        SharedPreferences.Editor ed = ctx.getSharedPreferences(PurgeConfig.PREFS_STATUS, Context.MODE_PRIVATE)
                .edit().putString("latest", json).putLong("latestAt", System.currentTimeMillis());
        try {
            JSONObject o = new JSONObject(json);
            String pkg = PurgeConfig.basePackage(o.optString("targetPackage", o.optString("process", "")));
            if (PurgeConfig.isTargetPackage(pkg)) ed.putString("latest:" + pkg, json);
        } catch (Throwable ignored) {
        }
        ed.apply();
    }

    /** 缓存的最近状态：传 null 取全局最新，传包名取该目标最近一次。 */
    private JSONObject cachedStatusFor(String pkg) {
        try {
            SharedPreferences sp = ctx.getSharedPreferences(PurgeConfig.PREFS_STATUS, Context.MODE_PRIVATE);
            if (pkg != null) {
                String s = sp.getString("latest:" + pkg, "");
                if (s != null && !s.isEmpty()) return new JSONObject(s);
            }
            String latest = sp.getString("latest", "");
            return (latest == null || latest.isEmpty()) ? null : new JSONObject(latest);
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 状态文件候选路径（目标应用外部目录 → 本模块外部目录 → 旧目录）。
     *
     * <p>注入进程运行在 Eta 的 uid 下，无法写入本模块（io.github.etapurge）的外部目录，
     * 因此实际落盘位置是 Eta 自己的 getExternalFilesDir()。这里必须把该路径排在前面，
     * 否则状态页永远读不到最新状态。</p>
     */
    private java.util.List<File> statusFiles() {
        java.util.List<File> list = new java.util.ArrayList<>();
        for (String pkg : PurgeConfig.TARGET_PACKAGES) {
            list.add(new File(PurgeConfig.targetFilesDir(pkg), "hook-status.json"));
            list.add(new File(PurgeConfig.targetFilesDirAlt(pkg), "hook-status.json"));
        }
        list.add(new File("/sdcard/Android/data/io.github.etapurge/files/hook-status.json"));
        list.add(new File("/storage/emulated/0/Android/data/io.github.etapurge/files/hook-status.json"));
        list.add(new File("/sdcard/io.github.etapurge/hook-status.json"));
        File ext = ctx.getExternalFilesDir(null);
        if (ext != null) list.add(new File(ext, "hook-status.json"));
        list.add(new File("/sdcard/Download/DSH-Go/etapurge-hook-status.json"));
        return list;
    }

    private String statusCandidates() {
        StringBuilder sb = new StringBuilder();
        for (File f : statusFiles()) {
            if (sb.length() > 0) sb.append(" | ");
            sb.append(f.getAbsolutePath());
        }
        return sb.toString();
    }

    private JSONObject readStatusFile() {
        try {
            File f = newestStatusFile();
            if (f == null) return null;
            try (FileInputStream in = new FileInputStream(f)) {
                byte[] buf = new byte[(int) Math.min(f.length(), 256 * 1024)];
                int off = 0, n;
                while (off < buf.length && (n = in.read(buf, off, buf.length - off)) > 0) off += n;
                return new JSONObject(new String(buf, 0, off, StandardCharsets.UTF_8));
            }
        } catch (Throwable t) {
            return null;
        }
    }

    @JavascriptInterface
    public String openEta() {
        try {
            Intent i = ctx.getPackageManager().getLaunchIntentForPackage(selectedTarget());
            if (i == null) {
                JSONObject o = new JSONObject();
                o.put("ok", false);
                o.put("error", "未安装 Eta");
                return o.toString();
            }
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(i);
            return ok();
        } catch (Throwable t) {
            return err(t);
        }
    }

    @JavascriptInterface
    public String etaAppInfo() {
        JSONObject o = new JSONObject();
        try {
            ApplicationInfo info = ctx.getPackageManager().getApplicationInfo(selectedTarget(), 0);
            o.put("ok", true);
            o.put("dataDir", info.dataDir == null ? "" : info.dataDir);
        } catch (Throwable t) {
            try {
                o.put("ok", false);
                o.put("error", String.valueOf(t.getMessage()));
            } catch (Throwable ignored) {
            }
        }
        return o.toString();
    }

    private String err(Throwable t) {
        JSONObject o = new JSONObject();
        try {
            o.put("ok", false);
            o.put("error", t.getClass().getSimpleName() + ": " + t.getMessage());
        } catch (Throwable ignored) {
        }
        return o.toString();
    }
}
