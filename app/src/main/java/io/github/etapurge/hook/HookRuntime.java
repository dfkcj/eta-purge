package io.github.etapurge.hook;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.lsposed.hiddenapibypass.HiddenApiBypass;

import io.github.etapurge.PurgeConfig;
import io.github.libxposed.api.XposedModule;

/** 注入进程的运行时：配置读取、状态记录、日志与向模块 WebUI 上报状态。 */
public final class HookRuntime {
    private HookRuntime() {}

    public static final String TAG = "EtaPurge";
    public static final String STATE_INSTALLED = "installed";
    public static final String STATE_MISSING = "missing";
    public static final String STATE_FAILED = "failed";
    public static final String STATE_SKIPPED = "skipped";
    public static final String STATE_UNSUPPORTED = "unsupported";

    private static volatile XposedModule module;
    private static volatile SharedPreferences remotePrefs;
    private static volatile SharedPreferences overlayPrefs;
    private static volatile ApplicationInfo moduleInfo;
    private static volatile ApplicationInfo targetInfo;
    private static volatile ClassLoader targetLoader;
    private static volatile Context hostContext;
    private static volatile String processName = "";
    private static volatile String targetPackage = io.github.etapurge.PurgeConfig.TARGET_PACKAGE;
    private static volatile boolean receiverRegistered;
    private static volatile long startedAt = System.currentTimeMillis();
    private static volatile boolean moduleLoadedFlag;
    private static volatile String installError = "";
    private static volatile String contextSource = "";

    /* ---- 状态落盘 / 版本来源（字段前置声明，避免后向引用导致初始化顺序歧义） ---- */
    private static volatile String statusFilePath;
    private static volatile String statusWriteError = "";
    private static volatile long lastStatusWriteAt = 0L;
    private static volatile boolean deferredWriteScheduled;
    private static volatile String moduleVersionSourceCache = "";
    private static volatile int moduleVersionCodeCache = -1;

    /** 模块自有目录：应用外部目录，无需额外权限，Eta 有全盘访问可读。 */
    public static final String SHARED_ROOT = "/sdcard/Android/data/io.github.etapurge/files";
    public static final String SHARED_ROOT_ALT = "/storage/emulated/0/Android/data/io.github.etapurge/files";
    /** 目标应用（Eta / eta-flat）的外部目录：注入进程在这里有写权限，状态实际落盘于此。 */
    public static String targetFilesDir() {
        return PurgeConfig.targetFilesDir(targetPackage());
    }

    public static String targetFilesDirAlt() {
        return PurgeConfig.targetFilesDirAlt(targetPackage());
    }
    /** 旧目录 1：sdcard 根下包名目录（迁移来源，只读兼容）。 */
    public static final String LEGACY_ROOT = "/sdcard/io.github.etapurge";
    /** 旧目录 2：Download/DSH-Go（更早版本）。 */
    public static final String LEGACY_ROOT_OLD = "/sdcard/Download/DSH-Go";
    public static final String STATUS_DIR = SHARED_ROOT;
    public static final String STATUS_FILE = STATUS_DIR + "/hook-status.json";
    public static final String LOG_FILE = STATUS_DIR + "/hook.log";
    public static final String CONFIG_FILE = STATUS_DIR + "/config.json";
    /** 旧文件名，用于首次迁移。 */
    public static final String LEGACY_STATUS_FILE = LEGACY_ROOT + "/hook-status.json";
    public static final String LEGACY_LOG_FILE = LEGACY_ROOT + "/hook.log";
    public static final String LEGACY_CONFIG_FILE = LEGACY_ROOT + "/config.json";

    /** 依次尝试的候选目录（新目录 → 应用外部目录 → 旧目录）。 */
    public static java.util.List<String> candidateDirs() {
        java.util.List<String> out = new java.util.ArrayList<>();
        // 注入进程跑在目标应用（Eta）的 uid 下，Android scoped storage 不允许它
        // 在 io.github.etapurge 的外部目录里创建/写入文件。因此首选目标应用自己的
        // getExternalFilesDir()，模块 UI 侧按同一路径读取。
        try {
            Context c = hostContext;
            if (c != null) {
                File ext = c.getExternalFilesDir(null);
                if (ext != null) out.add(ext.getAbsolutePath());
            }
        } catch (Throwable ignored) {
        }
        for (String pkg : PurgeConfig.TARGET_PACKAGES) {
            out.add(PurgeConfig.targetFilesDir(pkg));
            out.add(PurgeConfig.targetFilesDirAlt(pkg));
        }
        out.add(SHARED_ROOT);
        out.add(SHARED_ROOT_ALT);
        out.add(LEGACY_ROOT);
        out.add(LEGACY_ROOT_OLD);
        return out;
    }

    public static String firstWritableDir() {
        for (String dir : candidateDirs()) {
            try {
                File d = new File(dir);
                if (!d.exists() && !d.mkdirs()) continue;
                if (!d.canWrite()) continue;
                File probe = new File(d, ".write-probe");
                try (FileOutputStream os = new FileOutputStream(probe)) {
                    os.write(1);
                }
                probe.delete();
                return dir;
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    /** 旧版本文件迁移到新目录后删除，避免同一份数据散落两处。 */
    /** UI 进程入口：把旧目录里的状态/日志/配置搬到模块自有目录。 */
    public static void migrateLegacy(Context ctx) {
        try {
            if (hostContext == null) hostContext = ctx.getApplicationContext();
        } catch (Throwable ignored) {
        }
        migrateLegacyFiles();
    }

    public static void migrateLegacyFiles() {
        try {
            String dir = firstWritableDir();
            if (dir == null) return;
            moveIfLegacy(LEGACY_STATUS_FILE, new File(dir, "hook-status.json").getAbsolutePath());
            moveIfLegacy(LEGACY_LOG_FILE, new File(dir, "hook.log").getAbsolutePath());
            moveIfLegacy(LEGACY_CONFIG_FILE, new File(dir, "config.json").getAbsolutePath());
            moveIfLegacy(LEGACY_ROOT_OLD + "/etapurge-hook-status.json", new File(dir, "hook-status.json").getAbsolutePath());
            moveIfLegacy(LEGACY_ROOT_OLD + "/etapurge-hook.log", new File(dir, "hook.log").getAbsolutePath());
            moveIfLegacy(LEGACY_ROOT_OLD + "/etapurge-config.json", new File(dir, "config.json").getAbsolutePath());
            deleteIfEmpty(LEGACY_ROOT);
            deleteIfEmpty(LEGACY_ROOT_OLD);
        } catch (Throwable ignored) {
        }
    }

    private static void deleteIfEmpty(String dirPath) {
        try {
            File dir = new File(dirPath);
            String[] kids = dir.list();
            if (kids != null && kids.length == 0) dir.delete();
        } catch (Throwable ignored) {
        }
    }

    private static void moveIfLegacy(String from, String to) {
        try {
            File src = new File(from);
            File dst = new File(to);
            if (!src.exists() || src.getAbsolutePath().equals(dst.getAbsolutePath())) return;
            if (dst.exists()) {
                // 新文件已存在：旧文件只删除，不覆盖
                src.delete();
                return;
            }
            if (src.renameTo(dst)) return;
            byte[] data = new byte[(int) Math.min(src.length(), 4L * 1024 * 1024)];
            int off = 0;
            try (java.io.FileInputStream in = new java.io.FileInputStream(src)) {
                int n;
                while (off < data.length && (n = in.read(data, off, data.length - off)) > 0) off += n;
            }
            try (FileOutputStream os = new FileOutputStream(dst)) {
                os.write(data, 0, off);
            }
            src.delete();
        } catch (Throwable ignored) {
        }
    }

    private static final LinkedHashMap<String, Resolution> RESOLUTIONS = new LinkedHashMap<>();
    private static final LinkedHashMap<String, Entry> ENTRIES = new LinkedHashMap<>();

    public static final class Resolution {
        public String id;
        public String group;
        public String description;
        public String state;
        public String detail;
        public String descriptor;
        public String source;
    }

    public static final class Entry {
        public String id;
        public String group;
        public String description;
        public String state;
        public String detail;
    }

    public static void setModule(XposedModule m) {
        module = m;
    }

    public static XposedModule module() {
        return module;
    }

    public static void setPrefs(SharedPreferences p) {
        remotePrefs = p;
        overlayPrefs = null;
    }

    /** 生效配置 = RemotePreferences + 共享配置文件覆盖层（文件优先）。 */
    public static SharedPreferences prefs() {
        SharedConfig.refresh();
        SharedPreferences o = overlayPrefs;
        if (o == null) {
            o = SharedConfig.wrap(remotePrefs);
            overlayPrefs = o;
        }
        return o;
    }

    public static SharedPreferences remotePrefs() {
        return remotePrefs;
    }

    public static void setModuleInfo(ApplicationInfo info) {
        moduleInfo = info;
    }

    public static ApplicationInfo moduleInfo() {
        return moduleInfo;
    }

    public static void setTargetInfo(ApplicationInfo info) {
        targetInfo = info;
    }

    public static ApplicationInfo targetInfo() {
        return targetInfo;
    }

    public static void setTargetLoader(ClassLoader loader) {
        targetLoader = loader;
    }

    public static ClassLoader targetLoader() {
        return targetLoader;
    }

    public static void setHostContext(Context c) {
        hostContext = c;
    }

    public static Context hostContext() {
        return hostContext;
    }

    public static void setProcessName(String name) {
        processName = name == null ? "" : name;
    }

    public static String processName() {
        return processName;
    }

    /** 从模块 APK 读取 assets/default_prompt.txt（注入进程没有模块 Context）。 */
    public static void loadPatchTableFromModuleApk() {
        try {
            io.github.etapurge.PatchTable.loadFromModuleApk(moduleInfo);
        } catch (Throwable ignored) {
        }
    }

    public static void loadDefaultPromptFromModuleApk() {
        if (PurgeConfig.hasDefaultPromptOverride()) return;
        try {
            ApplicationInfo info = moduleInfo;
            if (info == null || info.sourceDir == null) return;
            try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(info.sourceDir)) {
                java.util.zip.ZipEntry e = zip.getEntry("assets/default_prompt.txt");
                if (e == null) return;
                try (java.io.InputStream in = zip.getInputStream(e)) {
                    java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
                    byte[] buf = new byte[16384];
                    int n;
                    while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
                    PurgeConfig.setDefaultPromptText(
                            new String(bos.toByteArray(), StandardCharsets.UTF_8));
                }
            }
        } catch (Throwable t) {
            appendLogFile(Log.WARN, "load default prompt asset failed", t);
        }
    }

    public static void setModuleLoaded(boolean v) {
        moduleLoadedFlag = v;
    }

    public static boolean moduleLoaded() {
        return moduleLoadedFlag;
    }

    public static void setInstallError(String error) {
        installError = error == null ? "" : error;
    }

    public static String installError() {
        return installError;
    }

    public static String contextSource() {
        return contextSource;
    }

    public static void adoptContext(Context c, String source) {
        if (c == null) return;
        try {
            Context app = c.getApplicationContext();
            hostContext = app != null ? app : c;
        } catch (Throwable t) {
            hostContext = c;
        }
        contextSource = source == null ? "" : source;
        log(Log.INFO, "context adopted via " + contextSource + " package=" + hostContext.getPackageName(), null);
        recordHook("context.adopted", "core", "宿主 Context 已获取",
                STATE_INSTALLED, contextSource + ":" + hostContext.getPackageName());
        recordHook("context", "core", "宿主 Context", STATE_INSTALLED,
                contextSource + ":" + hostContext.getPackageName());
        registerStatusReceiver();
        broadcastStatus();
        writeStatusFile();
        // adoptContext 早期写状态可能因为目录还没就绪而失败，排一次延迟重试兜底
        if (!statusWriteError.isEmpty()) scheduleStatusWrite();
    }

    public static long startedAt() {
        return startedAt;
    }

    public static void resetStartedAt() {
        startedAt = System.currentTimeMillis();
    }

    public static boolean enabled(String key) {
        return PurgeConfig.enabled(prefs(), key);
    }

    public static String string(String key) {
        return PurgeConfig.getString(prefs(), key);
    }

    public static int integer(String key) {
        return PurgeConfig.getInt(prefs(), key);
    }

    public static void recordResolution(String id, String group, String description,
                                        String state, String detail, String descriptor, String source) {
        Resolution r = new Resolution();
        r.id = id;
        r.group = group;
        r.description = description;
        r.state = state;
        r.detail = detail;
        r.descriptor = descriptor;
        r.source = source;
        synchronized (RESOLUTIONS) {
            RESOLUTIONS.put(id, r);
        }
    }

    public static void recordHook(String id, String group, String description, String state, String detail) {
        Entry e = new Entry();
        e.id = id;
        e.group = group;
        e.description = description;
        e.state = state;
        e.detail = detail;
        synchronized (ENTRIES) {
            ENTRIES.put(id, e);
        }
        log(state.equals(STATE_INSTALLED) ? Log.INFO : Log.WARN,
                "hook " + id + " " + state + (detail == null ? "" : " (" + detail + ")"), null);
    }

    /** 版本号来源：verified（从 PackageManager 查到）/ fallback（退回编译期常量）。 */
    public static String moduleVersionSource() {
        moduleVersionName();
        return moduleVersionSourceCache;
    }

    public static String moduleVersionName() {
        // ApplicationInfo 不带 versionName，需通过 PackageManager 查询；在注入进程里
        // getModuleApplicationInfo() 通常可用，versionName 从包信息读取失败时回退常量。
        try {
            Context c = hostContext;
            if (c != null) {
                PackageInfo pi = c.getPackageManager().getPackageInfo("io.github.etapurge", 0);
                if (pi != null) {
                    moduleVersionCodeCache = (int) pi.getLongVersionCode();
                    moduleVersionSourceCache = "verified";
                    if (pi.versionName != null) return pi.versionName;
                    return String.valueOf(moduleVersionCodeCache);
                }
            }
        } catch (Throwable t) {
            appendLogFile(Log.WARN, "moduleVersionName query failed: " + t.getClass().getSimpleName(), null);
        }
        // 查不到时用编译期常量兜底，但必须标记来源，否则会被误读成"装着旧版本"
        moduleVersionSourceCache = "fallback";
        return PurgeConfig.MODULE_VERSION_NAME;
    }

    public static int moduleVersionCode() {
        if (moduleVersionCodeCache > 0) return moduleVersionCodeCache;
        try {
            Context c = hostContext;
            if (c != null) {
                PackageInfo pi = c.getPackageManager().getPackageInfo("io.github.etapurge", 0);
                if (pi != null) {
                    int code = (int) pi.getLongVersionCode();
                    moduleVersionCodeCache = code;
                    moduleVersionSourceCache = "verified";
                    return code;
                }
            }
        } catch (Throwable ignored) {
        }
        moduleVersionSourceCache = "fallback";
        return PurgeConfig.MODULE_VERSION_CODE;
    }

    public static String targetVersionName() {
        ApplicationInfo info = targetInfo;
        if (info != null && info.metaData != null) {
            String v = info.metaData.getString("etapurge.versionName");
            if (v != null) return v;
        }
        PackageInfo pi = targetPackageInfo();
        if (pi == null) return "";
        return pi.versionName == null ? "" : pi.versionName;
    }

    public static long targetVersionCode() {
        PackageInfo pi = targetPackageInfo();
        return pi == null ? 0L : pi.getLongVersionCode();
    }

    private static volatile android.content.pm.PackageManager systemPm;
    private static volatile long targetInfoFetchedAt;
    private static volatile PackageInfo targetInfoCache;

    /**
     * 目标包信息：优先宿主 Context，其次 ActivityThread.getSystemContext() 的系统 PackageManager。
     * 注入早期拿不到 Application 时也能读到版本，状态页不再显示空版本。
     */
    private static PackageInfo targetPackageInfo() {
        long now = System.currentTimeMillis();
        PackageInfo cached = targetInfoCache;
        if (cached != null && now - targetInfoFetchedAt < 5000L) return cached;
        android.content.pm.PackageManager pm = null;
        try {
            Context c = hostContext;
            if (c != null) pm = c.getPackageManager();
        } catch (Throwable ignored) {
        }
        if (pm == null) pm = systemPackageManager();
        if (pm == null) return cached;
        try {
            PackageInfo pi = pm.getPackageInfo(targetPackage(), 0);
            targetInfoCache = pi;
            targetInfoFetchedAt = now;
            return pi;
        } catch (Throwable ignored) {
            return cached;
        }
    }

    private static android.content.pm.PackageManager systemPackageManager() {
        android.content.pm.PackageManager pm = systemPm;
        if (pm != null) return pm;
        try {
            HiddenApiBypass.addHiddenApiExemptions("Landroid/app/ActivityThread;");
        } catch (Throwable ignored) {
        }
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Method current = at.getDeclaredMethod("currentActivityThread");
            current.setAccessible(true);
            Object thread = current.invoke(null);
            if (thread == null) return null;
            Method getSys = at.getDeclaredMethod("getSystemContext");
            getSys.setAccessible(true);
            Object sys = getSys.invoke(thread);
            if (sys instanceof Context) {
                pm = ((Context) sys).getPackageManager();
                systemPm = pm;
            }
        } catch (Throwable t) {
            log(Log.WARN, "system PackageManager unavailable", t);
        }
        return pm;
    }

    public static void log(int priority, String message, Throwable t) {
        appendLogFile(priority, message, t);
        try {
            if (module != null) {
                if (t != null) module.log(priority, TAG, message, t);
                else module.log(priority, TAG, message);
            } else {
                if (t != null) Log.println(priority, TAG, message + "\n" + Log.getStackTraceString(t));
                else Log.println(priority, TAG, message);
            }
        } catch (Throwable ignored) {
        }
    }

    public static void debug(String message) {
        try {
            if (purgeDebug()) log(Log.DEBUG, message, null);
        } catch (Throwable ignored) {
        }
    }

    private static boolean purgeDebugEnable = false;
    private static boolean purgeDebug() {
        return purgeDebugEnable;
    }

    public static void setDebug(boolean enabled) {
        purgeDebugEnable = enabled;
    }

    public static JSONObject statusJson() {
        JSONObject o = new JSONObject();
        try {
            o.put("process", processName);
            o.put("pid", android.os.Process.myPid());
            o.put("moduleLoaded", moduleLoadedFlag);
            o.put("installError", installError);
            o.put("contextSource", contextSource);
            o.put("moduleVersionName", moduleVersionName());
            o.put("moduleVersionCode", moduleVersionCode());
            o.put("targetPackage", targetPackage());
            o.put("coexist", isCoexistTarget());
            o.put("targetVersionName", targetVersionName());
            o.put("targetVersionCode", targetVersionCode());
            o.put("startedAt", startedAt);
            o.put("reportedAt", System.currentTimeMillis());
            o.put("sdk", Build.VERSION.SDK_INT);
            JSONArray resolved = new JSONArray();
            synchronized (RESOLUTIONS) {
                for (Resolution r : RESOLUTIONS.values()) {
                    JSONObject j = new JSONObject();
                    j.put("id", r.id);
                    j.put("group", r.group);
                    j.put("description", r.description);
                    j.put("state", r.state);
                    if (r.detail != null) j.put("detail", r.detail);
                    if (r.descriptor != null) j.put("descriptor", r.descriptor);
                    if (r.source != null) j.put("source", r.source);
                    resolved.put(j);
                }
            }
            o.put("targets", resolved);
            JSONArray entries = new JSONArray();
            synchronized (ENTRIES) {
                for (Entry e : ENTRIES.values()) {
                    JSONObject j = new JSONObject();
                    j.put("id", e.id);
                    j.put("group", e.group);
                    j.put("description", e.description);
                    j.put("state", e.state);
                    if (e.detail != null) j.put("detail", e.detail);
                    entries.put(j);
                }
            }
            o.put("hooks", entries);
            o.put("sharedConfigFile", SharedConfig.CONFIG_FILE);
            o.put("statusFilePath", statusFilePath);
            o.put("statusWriteError", statusWriteError);
            o.put("statusWrittenAt", lastStatusWriteAt);
            o.put("moduleVersionSource", moduleVersionSource());
            o.put("patchHits", io.github.etapurge.hook.PatchEngine.hitsJson());
            o.put("patchTotal", io.github.etapurge.hook.PatchEngine.totalHits());
            o.put("patchScan", io.github.etapurge.hook.PatchEngine.scanStats());
            JSONObject config = new JSONObject();
            SharedPreferences cp = prefs();
            config.put(PurgeConfig.KEY_MASTER, PurgeConfig.getBool(cp, PurgeConfig.KEY_MASTER));
            config.put(PurgeConfig.KEY_PROMPT_INJECT, PurgeConfig.getBool(cp, PurgeConfig.KEY_PROMPT_INJECT));
            config.put(PurgeConfig.KEY_IDENTITY_STRIP, PurgeConfig.getBool(cp, PurgeConfig.KEY_IDENTITY_STRIP));
            config.put(PurgeConfig.KEY_BOOST_ENABLED, PurgeConfig.getBool(cp, PurgeConfig.KEY_BOOST_ENABLED));
            config.put(PurgeConfig.KEY_REFUSAL_RETRY, PurgeConfig.getBool(cp, PurgeConfig.KEY_REFUSAL_RETRY));
            config.put(PurgeConfig.KEY_CONTINUE_RETRY, PurgeConfig.getBool(cp, PurgeConfig.KEY_CONTINUE_RETRY));
            config.put(PurgeConfig.KEY_PREFILL_GUIDANCE, PurgeConfig.getBool(cp, PurgeConfig.KEY_PREFILL_GUIDANCE));
            config.put(PurgeConfig.KEY_COMPACTION_GUARD, PurgeConfig.getBool(cp, PurgeConfig.KEY_COMPACTION_GUARD));
            config.put(PurgeConfig.KEY_SUBAGENT_DEPTH_ENABLED, PurgeConfig.getBool(cp, PurgeConfig.KEY_SUBAGENT_DEPTH_ENABLED));
            config.put(PurgeConfig.KEY_PERMISSION_RELAX, PurgeConfig.getBool(cp, PurgeConfig.KEY_PERMISSION_RELAX));
            config.put(PurgeConfig.KEY_INJECT_ALL_PURPOSES, PurgeConfig.getBool(cp, PurgeConfig.KEY_INJECT_ALL_PURPOSES));
            o.put("config", config);
        } catch (Throwable ignored) {
        }
        return o;
    }

    /** 向模块 WebUI 广播本次注入进程的状态。 */
    /** 状态落盘节流：writeStatusFile 内含 fsync，每次注入都写会造成明显 I/O 抖动。 */
    private static final java.util.concurrent.atomic.AtomicLong LAST_PERSIST =
            new java.util.concurrent.atomic.AtomicLong(0L);
    private static final long PERSIST_MIN_MS = 2000L;

    public static void broadcastStatus() {
        // 落盘按 2 秒节流；广播本身很轻，保持每次发送以保证 UI 实时性。
        long now = System.currentTimeMillis();
        long last = LAST_PERSIST.get();
        if (now - last >= PERSIST_MIN_MS && LAST_PERSIST.compareAndSet(last, now)) {
            writeStatusFile();
        }
        try {
            Context c = hostContext;
            if (c == null) {
                appendLogFile(Log.WARN, "broadcast skipped: no host context", null);
                return;
            }
            Intent i = new Intent(PurgeConfig.ACTION_STATUS);
            i.setPackage("io.github.etapurge");
            i.putExtra(PurgeConfig.EXTRA_JSON, statusJson().toString());
            c.sendBroadcast(i);
        } catch (Throwable t) {
            log(Log.WARN, "broadcast status failed", t);
        }
    }

    /**
     * 注入进程尽量把状态写到手机下载目录，供 WebUI 不可用时人工排查。
     *
     * <p>写失败不能静默：旧实现把异常整个吞掉，结果状态文件停留在上一版本，
     * 用户看到 moduleVersionName 是旧版本，误判"模块没生效"。现在把失败原因
     * 同时写进日志和 statusWriteError 字段，状态页可以直接看到。</p>
     */
    public static void writeStatusFile() {
        try {
            // 只有主进程是状态权威来源。:voice / :recognition 等辅助进程没有
            // hostContext，拿不到应用外部目录，会退到 /sdcard/io.github.etapurge
            // 覆盖主进程写下的正确状态，导致状态页显示错误进程和空 targets。
            if (!isMainProcess()) {
                return;
            }
            String dir = firstWritableDir();
            if (dir == null) {
                statusWriteError = "no writable dir, candidates=" + candidateDirs();
                appendLogFile(Log.WARN, "writeStatusFile: " + statusWriteError, null);
                return;
            }
            File target = new File(dir);
            File f = new File(target, "hook-status.json");
            byte[] data = statusJson().toString(2).getBytes(StandardCharsets.UTF_8);
            File tmp = new File(target, "hook-status.json.tmp");
            try (FileOutputStream os = new FileOutputStream(tmp)) {
                os.write(data);
                os.flush();
                try {
                    os.getFD().sync();
                } catch (Throwable ignored) {
                }
            }
            // 先写临时文件再改名，避免进程被杀时留下半个 JSON
            if (!tmp.renameTo(f)) {
                try (FileOutputStream os = new FileOutputStream(f)) {
                    os.write(data);
                    os.flush();
                }
                tmp.delete();
            }
            statusFilePath = f.getAbsolutePath();
            statusWriteError = "";
            lastStatusWriteAt = System.currentTimeMillis();
        } catch (Throwable t) {
            statusWriteError = t.getClass().getSimpleName()
                    + (t.getMessage() == null ? "" : ": " + t.getMessage());
            appendLogFile(Log.WARN, "writeStatusFile failed: " + statusWriteError, t);
        }
    }

    /** 记录本次注入的实际目标包（原版 Eta 或二改版 eta-flat）。 */
    public static void setTargetPackage(String pkg) {
        if (PurgeConfig.isTargetPackage(pkg)) targetPackage = PurgeConfig.basePackage(pkg);
    }

    /** 当前注入的目标包名；未注入时返回首个受支持包。 */
    public static String targetPackage() {
        String fromProcess = PurgeConfig.basePackage(processName);
        if (PurgeConfig.isTargetPackage(fromProcess)) return fromProcess;
        return targetPackage;
    }

    /** 当前目标是否为二改版共存包。 */
    public static boolean isCoexistTarget() {
        return PurgeConfig.TARGET_PACKAGE_COEXIST.equals(targetPackage());
    }

    /** 当前注入进程是否为目标主进程（非 :voice / :recognition 等辅助进程）。 */
    public static boolean isMainProcess() {
        return PurgeConfig.isTargetMainProcess(processName);
    }

    /** 最近一次状态落盘失败原因；空字符串表示成功。 */
    public static String statusWriteError() {
        return statusWriteError;
    }

    /**
     * 兜底落盘：把状态写入延迟到进程稳定后执行一次，避免 adoptContext 早期
     * 写失败后整轮运行都没有状态文件。多次调用只会覆盖，不会堆积任务。
     */

    public static void scheduleStatusWrite() {
        if (deferredWriteScheduled) return;
        deferredWriteScheduled = true;
        Runnable task = () -> {
            try {
                Thread.sleep(1500L);
            } catch (InterruptedException ignored) {
            }
            try {
                writeStatusFile();
            } catch (Throwable ignored) {
            }
            deferredWriteScheduled = false;
        };
        try {
            new Thread(task, "etapurge-status-write").start();
        } catch (Throwable t) {
            deferredWriteScheduled = false;
        }
    }

    /**
     * 目标缺失时生成一键修复脚本与说明，里面已经带好当前 Eta 的 APK 路径，
     * 这样即使未处于注入状态，Eta 也只需执行一条命令即可完成校准。
     */
    public static void writeRepairFiles(String apkPath, java.util.List<String> missingIds) {
        try {
            String dir = firstWritableDir();
            if (dir == null) return;
            File sh = new File(dir, "repair.sh");
            StringBuilder b = new StringBuilder();
            b.append("#!/system/bin/sh\n");
            b.append("# Eta Purge 目标校准（只读取 APK 元数据并写一个 JSON，不改系统、不改应用）\n");
            b.append("# 用途：Eta 升级后方法映射失效，重新生成 targets.json 供模块读取\n");
            b.append("APK=\"").append(apkPath == null ? "" : apkPath).append("\"\n");
            b.append("OUT=\"").append(dir).append("/targets.json\"\n");
            b.append("SCRIPT=\"/sdcard/Download/DSH-Go/reanchor.py\"\n");
            b.append("[ -f \"$APK\" ] || { echo \"找不到 Eta APK：$APK\"; exit 2; }\n");
            b.append("python3 -c \"import androguard\" 2>/dev/null || pip install --quiet androguard\n");
            b.append("python3 \"$SCRIPT\" \"$APK\" --out \"$OUT\" || exit 1\n");
            b.append("echo \"已写入 $OUT\"\n");
            b.append("am force-stop ").append(targetPackage()).append(" 2>/dev/null || true\n");
            b.append("echo \"请重新打开 Eta，然后查看 hook-status.json 的 source 是否为 override\"\n");
            try (FileOutputStream os = new FileOutputStream(sh)) {
                os.write(b.toString().getBytes(StandardCharsets.UTF_8));
            }
            sh.setReadable(true, false);
            sh.setExecutable(true, false);

            File md = new File(dir, "repair.md");
            StringBuilder m = new StringBuilder();
            m.append("# Eta Purge 目标校准\n\n");
            m.append("当前 Eta：`").append(targetVersionName()).append("` (")
                    .append(targetVersionCode()).append(")\n\n");
            m.append("未定位到的目标：").append(missingIds).append("\n\n");
            m.append("## 一键修复\n\n```sh\nsh ").append(sh.getAbsolutePath()).append("\n```\n\n");
            m.append("## 或手动三步\n\n");
            m.append("1. 安装依赖：`pip install androguard`\n");
            m.append("2. 生成映射：`python3 /sdcard/Download/DSH-Go/reanchor.py \"")
                    .append(apkPath == null ? "" : apkPath)
                    .append("\" --out ").append(dir).append("/targets.json`\n");
            m.append("3. 重新打开 Eta，确认 `hook-status.json` 中每项 `source` 为 `override`、`state` 为 `installed`\n");
            try (FileOutputStream os = new FileOutputStream(md)) {
                os.write(m.toString().getBytes(StandardCharsets.UTF_8));
            }
            recordHook("repair.files", "core", "一键修复脚本", STATE_INSTALLED,
                    sh.getAbsolutePath());
        } catch (Throwable t) {
            appendLogFile(Log.WARN, "write repair files failed", t);
        }
    }

    public static String statusFilePath() {
        String p = statusFilePath;
        if (p != null) return p;
        // 尚未成功落盘过：回退到预期路径，方便状态页照样能显示"应该在哪"
        try {
            String dir = firstWritableDir();
            if (dir != null) return new File(dir, "hook-status.json").getAbsolutePath();
        } catch (Throwable ignored) {
        }
        return STATUS_FILE;
    }

    private static void appendLogFile(int priority, String message, Throwable t) {
        try {
            // 日志同样只由主进程写；辅助进程写会落到旧目录并与主进程日志互相覆盖。
            if (!isMainProcess()) return;
            String dirPath = firstWritableDir();
            if (dirPath == null) return;
            File f = new File(dirPath, "hook.log");
            if (f.exists() && f.length() > 512 * 1024) f.delete();
            String line = new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", java.util.Locale.ROOT)
                    .format(new java.util.Date()) + " [" + priority + "] " + message
                    + (t == null ? "" : " :: " + t) + "\n";
            try (FileOutputStream os = new FileOutputStream(f, true)) {
                os.write(line.getBytes(StandardCharsets.UTF_8));
            }
        } catch (Throwable ignored) {
        }
    }

    /** 注册状态请求接收器（由 WebUI 主动触发刷新）。 */
    public static void registerStatusReceiver() {
        if (receiverRegistered) return;
        Context c = hostContext;
        if (c == null) return;
        try {
            IntentFilter filter = new IntentFilter(PurgeConfig.ACTION_REQUEST_STATUS);
            BroadcastReceiver receiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    try {
                        String json = statusJson().toString();
                        if (isOrderedBroadcast()) setResultData(json);
                        log(Log.INFO, "status requested by module (ordered=" + isOrderedBroadcast()
                                + ", len=" + json.length() + ")", null);
                    } catch (Throwable t) {
                        log(Log.WARN, "status request handling failed", t);
                    }
                    broadcastStatus();
                }
            };
            if (Build.VERSION.SDK_INT >= 33) {
                c.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED);
            } else {
                c.registerReceiver(receiver, filter);
            }
            receiverRegistered = true;
            log(Log.INFO, "status receiver registered in " + c.getPackageName(), null);
            recordHook("status.receiver", "core", "状态广播接收器", STATE_INSTALLED,
                    c.getPackageName());
        } catch (Throwable t) {
            log(Log.WARN, "register status receiver failed", t);
        }
    }

    /** 通过 ActivityThread 反射取得当前进程的 Application 上下文（可能为 null）。 */
    public static Context resolveHostContext() {
        if (hostContext != null) return hostContext;
        Context c = fromActivityThread();
        if (c != null) {
            adoptContext(c, "activity-thread");
            return hostContext;
        }
        try {
            HiddenApiBypass.addHiddenApiExemptions("Landroid/app/ActivityThread;", "Landroid/app/AppGlobals;");
            c = fromActivityThread();
            if (c != null) {
                contextSource = "activity-thread-bypass";
                adoptContext(c, "activity-thread-bypass");
                return hostContext;
            }
        } catch (Throwable ignored) {
        }
        appendLogFile(Log.INFO, "host context not ready yet (waiting for Application/Activity fallback)", null);
        return null;
    }

    private static Context fromActivityThread() {
        // 只接受 Application 上下文：getSystemContext() 的包名是 "android"，
        // 用它 registerReceiver/sendBroadcast 会触发 SecurityException。
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Method current = at.getDeclaredMethod("currentActivityThread");
            current.setAccessible(true);
            Object thread = current.invoke(null);
            if (thread == null) return null;
            try {
                Method getApp = at.getDeclaredMethod("getApplication");
                getApp.setAccessible(true);
                Object app = getApp.invoke(thread);
                if (app instanceof Context) return (Context) app;
            } catch (Throwable ignored) {
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    public static List<Resolution> resolutions() {
        synchronized (RESOLUTIONS) {
            return new ArrayList<>(RESOLUTIONS.values());
        }
    }

    public static Map<String, Entry> entries() {
        synchronized (ENTRIES) {
            return new LinkedHashMap<>(ENTRIES);
        }
    }
}
