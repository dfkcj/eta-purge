package io.github.etapurge;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * 上游规则同步检测：本模块的 56 项补丁与破甲稿基线来自 dsh-purge 1.8.17。
 *
 * <p>上游发布新版本或改了 lib/patches 目录时，本模块的规则应跟进；这里只做“检测 + 提示”，
 * 不自动改写模块 APK。检测两路：
 * <ol>
 *   <li>GitHub API：releases/latest 取版本，commits?path=lib/patches 取规则目录最新提交；</li>
 *   <li>API 限流时回退：拉取 lib/patches 下 6 个源文件做 SHA-256 指纹对比。</li>
 * </ol>
 */
public final class UpstreamManager {
    private UpstreamManager() {}

    public static final String REPO = "kingcharleslzy-ai/dsh-purge";
    public static final String REPO_URL = "https://github.com/" + REPO;

    /** 本模块规则所依据的上游基线（1.8.24）。 */
    public static final String BASELINE_VERSION = "1.8.24";
    public static final String BASELINE_COMMIT =
            "0c191da734c045d8c305fe909dc1b8127cba0073";
    public static final String BASELINE_COMMIT_DATE = "2026-12-24T21:02:12+08:00";
    /** 六个补丁源文件的 blob sha（内容寻址，比提交号稳定）。 */
    public static final String[] BASELINE_BLOBS = {
            "f7ca7f5319873fbb9a8c2c4deea96d84e0245016", // prompt.mjs
            "207d14bda1ca09fbb5bc595e91e0b1a773cb2b5a", // code.mjs
            "e0d4fb02735d065104bee1c782344c031b7cb545", // engine.mjs
            "29f78a56ad3274db430ea1195d76fc7de9d47c78", // new-tools.mjs（1.8.24 变更）
            "89af6aceb5f8ad1074ce4662d309fcb4abfa8ee8", // opt-in.mjs
            "ac6326e3436de99bbf5b9e64da15c0a4a93a36f4", // stability.mjs
    };
    /** 6 个补丁源文件按序拼接的 SHA-256（回退校验用）。 */
    public static final String BASELINE_FINGERPRINT =
            "c7131a3003aba7b62b027d6a77765f95b5e23b54d976a2a712d89f40e636bda9";
    public static final int BASELINE_PATCH_COUNT = 68;
    public static final int MODULE_PATCH_COUNT = PatchEngineCount.COUNT;

    private static final String[] PATCH_FILES = {
            "prompt.mjs", "code.mjs", "engine.mjs", "new-tools.mjs", "opt-in.mjs", "stability.mjs",
    };
    private static final String RAW_BASE =
            "https://raw.githubusercontent.com/" + REPO + "/master/lib/patches/";
    private static final int MAX_RESPONSE = 512 * 1024;

    private static SharedPreferences p(Context ctx) {
        return ctx.getSharedPreferences(PurgeConfig.PREFS_UPDATE, Context.MODE_PRIVATE);
    }

    /** 供索引常量使用（避免依赖 hook 包）。 */
    private static final class PatchEngineCount {
        static final int COUNT = 56;
        /** 与 hook.PatchEngine.CAP 保持一致：规则包最大条目数。 */
        static final int CAP = 256;
    }

    public static JSONObject status(Context ctx) {
        JSONObject o = new JSONObject();
        try {
            SharedPreferences sp = p(ctx);
            o.put("repo", REPO);
            o.put("repoUrl", REPO_URL);
            o.put("baselineVersion", BASELINE_VERSION);
            o.put("baselineCommit", BASELINE_COMMIT);
            o.put("baselineCommitDate", BASELINE_COMMIT_DATE);
            o.put("baselinePatchCount", BASELINE_PATCH_COUNT);
            o.put("modulePatchCount", MODULE_PATCH_COUNT);
            o.put("latestVersion", sp.getString("up_version", ""));
            o.put("latestCommit", sp.getString("up_commit", ""));
            o.put("latestCommitDate", sp.getString("up_commit_date", ""));
            o.put("latestCommitMessage", sp.getString("up_commit_msg", ""));
            o.put("notes", sp.getString("up_notes", ""));
            o.put("checkedAt", sp.getLong("up_checked_at", 0L));
            o.put("source", sp.getString("up_source", ""));
            o.put("rulesChanged", sp.getBoolean("up_rules_changed", false));
            o.put("changedFiles", sp.getString("up_changed_files", ""));
            o.put("summary", sp.getString("up_summary", ""));
            o.put("newerVersion", sp.getBoolean("up_newer", false));
            o.put("appliedVersion", sp.getString("up_applied_version", ""));
            o.put("appliedAt", sp.getLong("up_applied_at", 0L));
            o.put("appliedAdded", sp.getInt("up_applied_added", 0));
            o.put("appliedTotal", sp.getInt("up_applied_total", 0));
            o.put("needsUpdate", sp.getBoolean("up_rules_changed", false)
                    || sp.getBoolean("up_newer", false));
        } catch (Throwable ignored) {
        }
        return o;
    }

    public static JSONObject check(Context ctx) {
        JSONObject out = new JSONObject();
        String version = "";
        String notes = "";
        String source = "";
        String commit = "";
        String commitDate = "";
        String commitMsg = "";
        boolean rulesChanged = false;
        boolean apiOk = false;

        try {
            // 1) 版本：releases/latest → 回退 raw package.json
            try {
                String body = httpGet("https://api.github.com/repos/" + REPO + "/releases/latest");
                JSONObject rel = new JSONObject(body);
                version = stripV(rel.optString("tag_name", ""));
                notes = rel.optString("body", "");
                apiOk = true;
                source = "api";
            } catch (Throwable apiError) {
                try {
                    String pkg = httpGet("https://raw.githubusercontent.com/" + REPO + "/master/package.json");
                    version = new JSONObject(pkg).optString("version", "");
                    source = "raw-package";
                } catch (Throwable ignored) {
                }
            }

            // 2) 规则是否变化：按 6 个源文件的 blob sha（内容）比对，不用提交号
            //    —— 提交号会被 merge / 非 merge 两种口径影响，产生误报。
            java.util.List<String> changedFiles = new java.util.ArrayList<>();
            boolean rulesKnown = false;
            try {
                String tree = httpGet("https://api.github.com/repos/" + REPO
                        + "/git/trees/master?recursive=1");
                JSONObject t = new JSONObject(tree);
                org.json.JSONArray entries = t.optJSONArray("tree");
                java.util.Map<String, String> blobs = new java.util.HashMap<>();
                if (entries != null) {
                    for (int i = 0; i < entries.length(); i++) {
                        JSONObject e = entries.optJSONObject(i);
                        if (e == null) continue;
                        String path = e.optString("path", "");
                        if (!path.startsWith("lib/patches/")) continue;
                        blobs.put(path.substring("lib/patches/".length()), e.optString("sha", ""));
                    }
                }
                if (!blobs.isEmpty()) {
                    rulesKnown = true;
                    for (int i = 0; i < PATCH_FILES.length; i++) {
                        String got = blobs.get(PATCH_FILES[i]);
                        if (got != null && !got.equals(BASELINE_BLOBS[i])) {
                            changedFiles.add(PATCH_FILES[i]);
                        }
                    }
                    apiOk = true;
                    source = source.isEmpty() ? "api" : source + "+tree";
                }
            } catch (Throwable ignored) {
            }
            if (!rulesKnown) {
                try {
                    String fp = fingerprint();
                    if (!fp.equals(BASELINE_FINGERPRINT)) {
                        for (String f : PATCH_FILES) changedFiles.add(f);
                    }
                    rulesKnown = true;
                    source = source.isEmpty() ? "raw-files" : source + "+raw-files";
                } catch (Throwable ignored) {
                }
            }
            rulesChanged = !changedFiles.isEmpty();

            // 3) 规则目录最新提交（仅作展示，不参与判定）
            if (apiOk) {
                try {
                    String body = httpGet(
                            "https://api.github.com/repos/" + REPO + "/commits?path=lib/patches&per_page=1");
                    org.json.JSONArray arr = new org.json.JSONArray(body);
                    if (arr.length() > 0) {
                        JSONObject c = arr.optJSONObject(0);
                        if (c != null) {
                            commit = c.optString("sha", "");
                            JSONObject ci = c.optJSONObject("commit");
                            if (ci != null) {
                                JSONObject committer = ci.optJSONObject("committer");
                                if (committer != null) commitDate = committer.optString("date", "");
                                commitMsg = ci.optString("message", "");
                            }
                        }
                    }
                } catch (Throwable ignored) {
                }
            }

            boolean newer = !version.isEmpty() && VersionUtil.compare(version, BASELINE_VERSION) > 0;

            SharedPreferences.Editor ed = p(ctx).edit();
            ed.putString("up_version", version)
                    .putString("up_notes", notes)
                    .putString("up_commit", commit)
                    .putString("up_commit_date", commitDate)
                    .putString("up_commit_msg", commitMsg)
                    .putString("up_source", source)
                    .putLong("up_checked_at", System.currentTimeMillis())
                    .putBoolean("up_rules_changed", rulesChanged)
                    .putString("up_changed_files", changedFiles.toString())
                    .putString("up_summary", rulesChanged
                            ? "上游规则文件已变更，本模块规则待跟进"
                            : newer ? "上游发版但规则文件未变，无需适配规则"
                            : "与基线一致")
                    .putBoolean("up_newer", newer);
            ed.apply();

            out.put("ok", true);
            out.put("version", version);
            out.put("baselineVersion", BASELINE_VERSION);
            out.put("newerVersion", newer);
            out.put("rulesChanged", rulesChanged);
            out.put("commit", commit);
            out.put("commitDate", commitDate);
            out.put("commitMessage", commitMsg);
            out.put("source", source);
            out.put("notes", notes);
            out.put("baselineCommit", BASELINE_COMMIT);
            out.put("changedFiles", new org.json.JSONArray(changedFiles));
            out.put("rulesKnown", rulesKnown);
            out.put("needsUpdate", newer || rulesChanged);
            out.put("summary", rulesChanged
                    ? "上游规则文件已变更，本模块规则待跟进"
                    : newer ? "上游发版但规则文件未变，无需适配规则"
                    : "与基线一致");
        } catch (Throwable t) {
            try {
                out.put("ok", false);
                out.put("error", t.getClass().getSimpleName() + ": " + t.getMessage());
            } catch (Throwable ignored) {
            }
        }
        return out;
    }

    /** 一次点击同时检测模块自身与上游规则。 */
    public static JSONObject checkAll(Context ctx) {
        JSONObject out = new JSONObject();
        try {
            JSONObject module = UpdateManager.check(ctx, true);
            JSONObject upstream = check(ctx);
            out.put("ok", true);
            out.put("module", module);
            out.put("upstream", upstream);
            boolean moduleAvail = module.optBoolean("updateAvailable", false);
            boolean upNeeds = upstream.optBoolean("needsUpdate", false);
            out.put("moduleUpdate", moduleAvail);
            out.put("upstreamUpdate", upNeeds);
            out.put("summary", moduleAvail && upNeeds
                    ? "模块与上游规则都有更新"
                    : moduleAvail ? "模块有新版本"
                    : upNeeds ? "上游 dsh-purge 规则已更新，本模块规则待跟进"
                    : "都是最新");
        } catch (Throwable t) {
            try {
                out.put("ok", false);
                out.put("error", t.getClass().getSimpleName() + ": " + t.getMessage());
            } catch (Throwable ignored) {
            }
        }
        return out;
    }

    private static String stripV(String tag) {
        if (tag == null) return "";
        String s = tag.trim();
        if (s.startsWith("v") || s.startsWith("V")) s = s.substring(1);
        return s;
    }

    private static String fingerprint() throws Exception {
        java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
        for (String f : PATCH_FILES) {
            byte[] data = httpGetBytes(RAW_BASE + f);
            md.update(f.getBytes("UTF-8"));
            md.update((byte) 0);
            md.update(data);
            md.update((byte) 0);
        }
        return UpdateManager.hex(md.digest());
    }

    private static String httpGet(String url) throws Exception {
        return new String(httpGetBytes(url), "UTF-8");
    }

    private static byte[] httpGetBytes(String urlString) throws Exception {
        URL url = new URL(urlString);
        String host = url.getHost() == null ? "" : url.getHost().toLowerCase(Locale.ROOT);
        if (!host.equals("api.github.com") && !host.equals("github.com")
                && !host.endsWith(".githubusercontent.com")) {
            throw new SecurityException("不允许的来源: " + host);
        }
        HttpURLConnection c = (HttpURLConnection) url.openConnection();
        c.setConnectTimeout(12000);
        c.setReadTimeout(20000);
        c.setInstanceFollowRedirects(true);
        c.setRequestProperty("User-Agent", "EtaPurge/upstream-check");
        c.setRequestProperty("Accept", "application/vnd.github+json");
        try {
            int code = c.getResponseCode();
            InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            if (in != null) {
                try (InputStream input = in) {
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = input.read(buf)) > 0) {
                        bos.write(buf, 0, n);
                        if (bos.size() > MAX_RESPONSE) throw new IllegalStateException("响应过大");
                    }
                }
            }
            if (code >= 400) throw new IllegalStateException("HTTP " + code);
            return bos.toByteArray();
        } finally {
            c.disconnect();
        }
    }

    /**
     * 把上游最新规则同步成本地规则包（只有用户点「更新上游规则」才会执行）。
     *
     * <p>流程：下载上游 6 个补丁源 → 抽取其中的文本级 find/replace 对 →
     * 与当前规则合并去重（内置 1..56 保留，新增从 57 起）→ 先备份当前规则 →
     * 写入共享 rules.json（注入进程按指纹自动重载）→ 清掉“待跟进”提醒。</p>
     */
    public static JSONObject apply(Context ctx) {
        JSONObject out = new JSONObject();
        try {
            JSONObject chk = check(ctx);
            String version = chk.optString("version", "");
            String commit = chk.optString("commit", "");

            // 0) Eta 提示词参考文本：只有能命中 Eta 提示词的上游规则才值得并入规则包
            String etaRef = "";
            try {
                etaRef = readAsset(ctx, "eta_prompt_ref.txt");
            } catch (Throwable ignored) {
            }

            // 1) 抓上游补丁源并抽取文本级替换对
            List<String[]> pairs = new ArrayList<>();
            StringBuilder errs = new StringBuilder();
            for (String f : PATCH_FILES) {
                try {
                    pairs.addAll(extractPairs(new String(httpGetBytes(RAW_BASE + f), "UTF-8")));
                } catch (Throwable t) {
                    if (errs.length() > 0) errs.append("; ");
                    errs.append(f).append(':').append(t.getClass().getSimpleName());
                }
            }
            if (pairs.isEmpty() && errs.length() > 0) {
                out.put("ok", false);
                out.put("error", "拉取上游规则失败：" + errs);
                return out;
            }

            // 2) 以当前生效规则为底（rawJson 带 pattern/replacement，toJson 只有展示字段）
            //    兼容历史对象包裹格式 {"rules":[...]}；解析失败或为空时回退内置 assets
            JSONArray base = parseRuleArray(PatchTable.rawJson(ctx));
            if (base == null || base.length() == 0) base = parseRuleArray(readAsset(ctx, "patches.json"));
            if (base == null) base = new JSONArray();
            List<String> known = new ArrayList<>();
            int nextId = 1;
            for (int i = 0; i < base.length(); i++) {
                JSONObject o = base.optJSONObject(i);
                if (o == null) continue;
                known.add(o.optString("pattern", "") + "\u0000" + o.optString("replacement", ""));
                nextId = Math.max(nextId, o.optInt("id", 0) + 1);
            }

            // 3) 合并去重后追加
            JSONArray rules = new JSONArray();
            for (int i = 0; i < base.length(); i++) {
                JSONObject o = base.optJSONObject(i);
                if (o != null) rules.put(o);
            }
            int added = 0;
            int skippedNoMatch = 0;
            for (String[] pair : pairs) {
                String find = pair[0];
                // 上游规则是给 DSH 用的 JS/YAML 片段；只并入能命中 Eta 提示词的条目
                if (!etaRef.isEmpty() && !etaRef.contains(find)) {
                    skippedNoMatch++;
                    continue;
                }
                String repl = pair[1];
                String sig = find + "\u0000" + repl;
                if (known.contains(sig)) continue;
                if (nextId > PatchEngineCount.CAP) break;
                known.add(sig);
                JSONObject item = new JSONObject();
                item.put("id", nextId++);
                item.put("key", "upstream." + added);
                item.put("group", "上游");
                item.put("name", shortName(find));
                item.put("desc", "上游 " + REPO + " " + version + " 同步");
                item.put("type", "clean");
                item.put("pattern", java.util.regex.Pattern.quote(find));
                item.put("replacement", repl);
                rules.put(item);
                added++;
            }

            // 3.5) 规则包必须是纯 JSON 数组：PatchTable.loadFromJson / RuleStore 只认数组
            String packText = rules.toString();

            // 4) 备份当前规则 → 写入新规则包
            String backupId = null;
            try {
                backupId = BackupManager.autoBackupRules(ctx, "上游更新前 " + version);
            } catch (Throwable ignored) {
            }
            if (!RuleStore.write(ctx, packText)) {
                out.put("ok", false);
                out.put("error", "规则文件写入失败（检查 /sdcard 权限）");
                return out;
            }
            try {
                PatchTable.loadFromJson(packText);
            } catch (Throwable ignored) {
            }

            // 5) 记录同步状态并清掉提醒
            p(ctx).edit()
                    .putString("up_applied_version", version)
                    .putString("up_applied_commit", commit)
                    .putLong("up_applied_at", System.currentTimeMillis())
                    .putInt("up_applied_added", added)
                    .putInt("up_applied_total", rules.length())
                    .putBoolean("up_rules_changed", false)
                    .putBoolean("up_newer", false)
                    .putString("up_summary", "已同步上游 " + version + "（新增 " + added + " 条）")
                    .apply();

            out.put("ok", true);
            out.put("version", version);
            out.put("baseline", BASELINE_VERSION);
            out.put("extracted", pairs.size());
            out.put("skippedNoMatch", skippedNoMatch);
            out.put("added", added);
            out.put("total", rules.length());
            out.put("backupId", backupId == null ? "" : backupId);
            out.put("warnings", errs.toString());
            out.put("summary", "已同步上游 " + version + "：新增 " + added
                    + " 条，规则包共 " + rules.length() + " 条");
        } catch (Throwable t) {
            try {
                out.put("ok", false);
                out.put("error", t.getClass().getSimpleName() + ": " + t.getMessage());
            } catch (Throwable ignored) {
            }
        }
        return out;
    }

    private static String readAsset(Context ctx, String name) throws Exception {
        try (InputStream in = ctx.getAssets().open(name)) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[16 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            return new String(bos.toByteArray(), "UTF-8");
        }
    }

    /** 解析规则包：支持纯数组，也兼容历史 {"rules":[...]} 包裹；失败返回 null。 */
    private static JSONArray parseRuleArray(String text) {
        if (text == null || text.trim().isEmpty()) return null;
        try {
            String t = text.trim();
            if (t.startsWith("{")) {
                JSONArray inner = new JSONObject(t).optJSONArray("rules");
                return inner != null ? inner : null;
            }
            return new JSONArray(t);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String shortName(String find) {
        String t = find.replace('\n', ' ').trim();
        return t.length() > 24 ? t.substring(0, 24) + "…" : t;
    }

    private static final class JsString {
        String value;
        int end;
    }

    /**
     * 从上游补丁源抽取 {@code pattern: "..."}, {@code replace: "..."} 的字面量对。
     * 只接受纯引号字符串（可含 + 拼接），遇到标识符或模板串直接跳过该条目。
     */
    private static List<String[]> extractPairs(String src) {
        List<String[]> out = new ArrayList<>();
        int cursor = 0;
        while (true) {
            int key = src.indexOf("pattern:", cursor);
            if (key < 0) break;
            int pos = key + "pattern:".length();
            JsString find = readJsString(src, pos);
            if (find == null) {
                cursor = pos;
                continue;
            }
            int replaceAt = src.indexOf("replace:", find.end);
            if (replaceAt < 0) {
                cursor = pos;
                continue;
            }
            String between = src.substring(find.end, replaceAt);
            if (!between.trim().replace(",", "").replace("*", "").replace("/", "").isEmpty()) {
                cursor = pos;
                continue;
            }
            JsString repl = readJsString(src, replaceAt + "replace:".length());
            if (repl == null) {
                cursor = pos;
                continue;
            }
            if (find.value.length() >= 6 && looksLikeProse(find.value)) {
                out.add(new String[]{find.value, repl.value});
            }
            cursor = repl.end;
        }
        return out;
    }

    private static JsString readJsString(String src, int pos) {
        int i = pos;
        int n = src.length();
        StringBuilder sb = new StringBuilder();
        boolean any = false;
        while (i < n) {
            char c = src.charAt(i);
            if (c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '+') {
                i++;
                continue;
            }
            if (c != '"' && c != '\'') break;
            char quote = c;
            i++;
            StringBuilder cur = new StringBuilder();
            boolean closed = false;
            while (i < n) {
                char d = src.charAt(i);
                if (d == '\\') {
                    if (i + 1 >= n) break;
                    char e = src.charAt(i + 1);
                    if (e == 'n') cur.append('\n');
                    else if (e == 't') cur.append('\t');
                    else if (e == 'r') cur.append('\r');
                    else cur.append(e);
                    i += 2;
                    continue;
                }
                if (d == quote) {
                    i++;
                    closed = true;
                    break;
                }
                cur.append(d);
                i++;
            }
            if (!closed) return null;
            sb.append(cur);
            any = true;
        }
        if (!any) return null;
        JsString s = new JsString();
        s.value = sb.toString();
        s.end = i;
        return s;
    }

    /** 粗判是否像提示词/说明文字：含中文或英文句子，且不是代码片段。 */
    private static boolean looksLikeProse(String s) {
        if (s.contains("()") || s.contains("=>") || s.contains("const ") || s.contains("import ")
                || s.contains("export ") || s.contains("function ") || s.contains("z.boolean")) {
            return false;
        }
        boolean cjk = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= 0x4E00 && c <= 0x9FFF) {
                cjk = true;
                break;
            }
        }
        return cjk || s.indexOf(' ') >= 0;
    }

    public static String describe(JSONObject up) {
        if (up == null) return "";
        if (!up.optBoolean("ok", false)) return "检测失败：" + up.optString("error", "");
        StringBuilder sb = new StringBuilder();
        sb.append("上游 ").append(up.optString("version", "?"))
                .append("（本模块基线 ").append(BASELINE_VERSION).append("）");
        if (up.optBoolean("rulesChanged", false)) {
            sb.append(" · 规则目录已变更");
            String msg = up.optString("commitMessage", "");
            if (!msg.isEmpty()) {
                int nl = msg.indexOf('\n');
                sb.append("：").append(nl > 0 ? msg.substring(0, nl) : msg);
            }
        }
        if (!up.optBoolean("needsUpdate", false)) sb.append(" · 与基线一致");
        return sb.toString();
    }

    public static java.util.List<String> patchFiles() {
        return Arrays.asList(PATCH_FILES);
    }
}
