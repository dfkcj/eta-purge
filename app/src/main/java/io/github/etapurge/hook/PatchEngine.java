package io.github.etapurge.hook;

import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import io.github.etapurge.PatchTable;
import io.github.etapurge.PurgeConfig;

/** 56 项注入/清洗补丁的执行引擎（注入进程侧）。 */
public final class PatchEngine {
    private PatchEngine() {}

    /** 内置规则数（规则包可扩展到 CAP，用于上游同步后追加规则）。 */
    public static final int COUNT = 56;
    /** 规则容量上限：id 1..CAP 都允许参与执行。 */
    public static final int CAP = 256;

    private static volatile boolean[] enabled = new boolean[CAP + 1];
    private static volatile String lastOff;
    private static final int[] hits = new int[CAP + 1];
    /** 0=未运行 1=命中 2=互补覆盖 3=本段未出现 4=关闭 */
    private static final int[] lastStatus = new int[CAP + 1];
    private static volatile int scannedMessages;
    private static volatile int scannedChars;
    /* ---- 跨进程/跨重启累计统计（写入 patch-stats-<pkg>.json） ---- */
    private static final long[] cumHits = new long[CAP + 1];
    private static volatile long cumMessages;
    private static volatile long cumChars;
    private static volatile long cumUpdatedAt;
    private static volatile String statsPkg = "";
    private static volatile boolean statsLoaded;
    private static volatile long statsLastWrite;
    private static volatile long resetSeenAt;
    private static final AtomicLong LAST_BC = new AtomicLong(0L);

    static {
        Arrays.fill(enabled, true);
        enabled[0] = false;
    }

    public static synchronized void refresh(SharedPreferences prefs) {
        try {
            long wantReset = prefs == null ? 0L
                    : prefs.getLong(PurgeConfig.KEY_PATCH_STATS_RESET, 0L);
            if (wantReset > resetSeenAt) {
                resetSeenAt = wantReset;
                synchronized (cumHits) {
                    Arrays.fill(cumHits, 0L);
                }
                cumMessages = 0L;
                cumChars = 0L;
                cumUpdatedAt = System.currentTimeMillis();
                saveStats();
            }
        } catch (Throwable ignored) {
        }
        String off = PurgeConfig.getString(prefs, PurgeConfig.KEY_PATCH_OFF);
        if (off == null) off = "";
        if (lastOff != null && lastOff.equals(off)) return;
        lastOff = off;
        boolean[] en = new boolean[CAP + 1];
        Arrays.fill(en, true);
        en[0] = false;
        for (String part : off.split(",")) {
            String s = part.trim();
            if (s.isEmpty()) continue;
            try {
                int id = Integer.parseInt(s);
                if (id >= 1 && id <= CAP) en[id] = false;
            } catch (Throwable ignored) {
            }
        }
        enabled = en;
    }

    private static boolean[] flags() {
        refresh(HookRuntime.prefs());
        return enabled;
    }

    /** 当前规则包的实际条目数（内置 56 + 上游同步追加）。 */
    public static int ruleCount() {
        return PatchTable.items().size();
    }

    public static int enabledCleanCount() {
        boolean[] en = flags();
        int n = 0;
        for (PatchTable.Item it : PatchTable.items()) {
            if ("clean".equals(it.type) && en[it.id]) n++;
        }
        return n;
    }

    /** 对一段系统提示/消息文本执行所有启用的清洗补丁，并统计命中。 */
    public static String apply(String content) {
        if (content == null || content.isEmpty()) return content;
        List<PatchTable.Item> items = PatchTable.items();
        if (items.isEmpty()) return content;
        boolean[] en = flags();
        String out = content;
        boolean anyNew = false;
        scannedChars += content.length();
        boolean[] matched = new boolean[CAP + 1];
        synchronized (lastStatus) {
            for (PatchTable.Item it : items) {
                if (it.id >= 1 && it.id <= CAP) lastStatus[it.id] = en[it.id] ? 0 : 4;
            }
        }
        for (PatchTable.Item it : items) {
            if (!"clean".equals(it.type) || it.id < 1 || it.id > CAP) continue;
            if (!en[it.id]) continue;
            Pattern p = it.compiledPattern();
            if (p == null) continue;
            try {
                Matcher m = p.matcher(out);
                int count = 0;
                while (m.find()) count++;
                if (count == 0) continue;
                String repl = it.replacement == null ? "" : it.replacement;
                out = p.matcher(out).replaceAll(Matcher.quoteReplacement(repl));
                matched[it.id] = true;
                synchronized (lastStatus) {
                    lastStatus[it.id] = 1;
                }
                synchronized (hits) {
                    if (hits[it.id] == 0) anyNew = true;
                    hits[it.id] += count;
                }
                synchronized (cumHits) {
                    cumHits[it.id] += count;
                }
            } catch (Throwable t) {
                HookRuntime.log(android.util.Log.WARN, "patch " + it.id + " failed", t);
            }
        }
        // 未命中项归类：被互补补丁先消费 / 本段确实不出现 / 关闭
        synchronized (lastStatus) {
            for (PatchTable.Item it : items) {
                if (it.id < 1 || it.id > CAP) continue;
                if (!en[it.id]) { lastStatus[it.id] = 4; continue; }
                if (matched[it.id]) continue;
                if (it.coveredBy >= 1 && it.coveredBy <= CAP && matched[it.coveredBy]) {
                    lastStatus[it.id] = 2;
                } else {
                    lastStatus[it.id] = 3;
                }
            }
        }
        scannedMessages++;
        cumMessages++;
        cumChars += content.length();
        cumUpdatedAt = System.currentTimeMillis();
        long now = System.currentTimeMillis();
        if (now - statsLastWrite > 2000L) saveStats();
        if (anyNew) maybeBroadcast();
        return out;
    }

    /** 所有启用注入项的指令文本（拼到注入块末尾）。 */
    public static String directives() {
        boolean[] en = flags();
        StringBuilder sb = new StringBuilder();
        for (PatchTable.Item it : PatchTable.items()) {
            if (!"inject".equals(it.type) || it.id < 1 || it.id > CAP) continue;
            if (!en[it.id]) continue;
            if (it.directive == null || it.directive.trim().isEmpty()) continue;
            if (sb.length() > 0) sb.append("\n\n");
            sb.append(it.directive);
        }
        return sb.toString();
    }

    public static void recordDirectiveHit(int id) {
        if (id < 1 || id > CAP) return;
        synchronized (hits) {
            if (hits[id] == 0) maybeBroadcast();
            hits[id]++;
        }
    }

    public static JSONArray hitsJson() {
        boolean[] en = flags();
        JSONArray arr = new JSONArray();
        synchronized (hits) {
            for (PatchTable.Item it : PatchTable.items()) {
                try {
                    JSONObject o = new JSONObject();
                    o.put("id", it.id);
                    long cum = 0L;
                    int sess = 0;
                    if (it.id >= 1 && it.id <= CAP) {
                        synchronized (cumHits) {
                            cum = cumHits[it.id];
                        }
                        sess = hits[it.id];
                    }
                    o.put("hits", cum);
                    o.put("sessionHits", sess);
                    o.put("enabled", it.id <= CAP && en[it.id]);
                    o.put("status", it.id <= CAP ? lastStatus[it.id] : 0);
                    o.put("coveredBy", it.coveredBy);
                    arr.put(o);
                } catch (Throwable ignored) {
                }
            }
        }
        return arr;
    }

    public static JSONObject scanStats() {
        JSONObject o = new JSONObject();
        try {
            o.put("messages", cumMessages);
            o.put("chars", cumChars);
            o.put("sessionMessages", scannedMessages);
            o.put("sessionChars", scannedChars);
            o.put("updatedAt", cumUpdatedAt);
            o.put("loadedFromFile", statsLoaded);
        } catch (Throwable ignored) {
        }
        return o;
    }

    /* ---- 统计持久化 ---- */

    /**
     * 读取上一次（可能是另一条进程）留下的累计统计：命中次数、各规则上次扫描状态、
     * 扫描消息/字符数与更新时间。读不到就从零开始。
     */
    public static synchronized void loadStats(String pkg) {
        statsPkg = pkg == null ? "" : pkg;
        synchronized (cumHits) {
            Arrays.fill(cumHits, 0L);
        }
        cumMessages = 0L;
        cumChars = 0L;
        cumUpdatedAt = 0L;
        statsLoaded = false;
        File f = statsFile(statsPkg);
        if (f == null || !f.canRead()) return;
        try {
            byte[] buf = new byte[(int) Math.min(f.length(), 512 * 1024)];
            int off = 0, n;
            try (FileInputStream in = new FileInputStream(f)) {
                while (off < buf.length && (n = in.read(buf, off, buf.length - off)) > 0) off += n;
            }
            JSONObject o = new JSONObject(new String(buf, 0, off, "UTF-8"));
            JSONObject hitsObj = o.optJSONObject("hits");
            JSONObject statusObj = o.optJSONObject("status");
            if (hitsObj != null) {
                synchronized (cumHits) {
                    for (int i = 1; i <= CAP; i++) {
                        cumHits[i] = hitsObj.optLong(String.valueOf(i), 0L);
                    }
                }
            }
            if (statusObj != null) {
                synchronized (lastStatus) {
                    for (int i = 1; i <= CAP; i++) {
                        if (statusObj.has(String.valueOf(i))) {
                            lastStatus[i] = statusObj.optInt(String.valueOf(i), 0);
                        }
                    }
                }
            }
            cumMessages = o.optLong("scannedMessages", 0L);
            cumChars = o.optLong("scannedChars", 0L);
            cumUpdatedAt = o.optLong("updatedAt", 0L);
            resetSeenAt = o.optLong("resetAt", 0L);
            statsLoaded = true;
        } catch (Throwable ignored) {
            statsLoaded = false;
        }
    }

    /** 把累计统计写到共享目录；注入进程与 UI 读同一份文件。 */
    public static synchronized void saveStats() {
        try {
            File f = statsFile(statsPkg);
            if (f == null) return;
            JSONObject o = new JSONObject();
            o.put("package", statsPkg);
            o.put("updatedAt", cumUpdatedAt > 0 ? cumUpdatedAt : System.currentTimeMillis());
            o.put("ruleCount", PatchTable.items().size());
            o.put("scannedMessages", cumMessages);
            o.put("scannedChars", cumChars);
            JSONObject hitsObj = new JSONObject();
            JSONObject statusObj = new JSONObject();
            synchronized (cumHits) {
                for (int i = 1; i <= CAP; i++) {
                    if (cumHits[i] > 0) hitsObj.put(String.valueOf(i), cumHits[i]);
                }
            }
            synchronized (lastStatus) {
                for (int i = 1; i <= CAP; i++) {
                    if (lastStatus[i] != 0) statusObj.put(String.valueOf(i), lastStatus[i]);
                }
            }
            o.put("hits", hitsObj);
            o.put("status", statusObj);
            o.put("resetAt", resetSeenAt);
            o.put("moduleVersion", PurgeConfig.MODULE_VERSION_NAME);
            o.put("targetVersion", HookRuntime.targetVersionName());
            o.put("targetVersionCode", HookRuntime.targetVersionCode());
            byte[] data = o.toString().getBytes("UTF-8");
            File tmp = new File(f.getAbsolutePath() + ".tmp");
            try (FileOutputStream os = new FileOutputStream(tmp)) {
                os.write(data);
                os.flush();
            }
            if (!tmp.renameTo(f)) {
                try (FileOutputStream os = new FileOutputStream(f)) {
                    os.write(data);
                    os.flush();
                }
                tmp.delete();
            }
            statsLastWrite = System.currentTimeMillis();
        } catch (Throwable t) {
            HookRuntime.log(android.util.Log.WARN, "saveStats failed", t);
        }
    }

    private static File statsFile(String pkg) {
        try {
            String dir = HookRuntime.firstWritableDir();
            if (dir == null) return null;
            File d = new File(dir);
            if (!d.exists()) d.mkdirs();
            return new File(d, "patch-stats-" + (pkg == null || pkg.isEmpty() ? "unknown" : pkg) + ".json");
        } catch (Throwable t) {
            return null;
        }
    }

    public static int totalHits() {
        int total = 0;
        synchronized (hits) {
            for (int i = 1; i <= CAP; i++) total += hits[i];
        }
        return total;
    }

    private static void maybeBroadcast() {
        long now = System.currentTimeMillis();
        long last = LAST_BC.get();
        if (now - last < 4000) return;
        if (LAST_BC.compareAndSet(last, now)) {
            try {
                HookRuntime.broadcastStatus();
            } catch (Throwable ignored) {
            }
        }
    }
}
