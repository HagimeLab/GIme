package com.fan.shuatiku.agent;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 长期记忆：{@code filesDir/agent/facts.jsonl}，一行一条，<b>只追加、从不改写</b>。
 *
 * <p>和 MemoryStore 的分工：那边存的是页面算出来的画像与会话摘要（会随统计变化），
 * 这里存的是用户亲口说过的、跨会话仍然成立的约束与偏好（“解析别写这么长”“我 12 月考试”）。
 * 两者不能互相替代：画像由代码算，facts 由模型在用户明确要求时写。
 *
 * <p>为什么只追加：判断“哪条旧记忆过时了”是写入那一刻最高风险、信息最少的推理，
 * 判错一次就永久丢失。宁可新旧并存，把冲突留给检索时按时间仲裁。
 *
 * <p>为什么不用向量：题库里的标识符（{@code write_explanations}、"错题本"）用字符二元组
 * 命中比语义向量稳，而且中文没有空格，二元组天然处理分词——零依赖、结果可复现。
 */
public final class FactStore {

    public static final String FILE = "facts.jsonl";
    /** 条目上限：到顶就拒绝新写入并提示清理，不悄悄删旧的。 */
    public static final int MAX_FACTS = 500;
    public static final int MAX_TEXT = 200;
    /** 检索注入上限：条数与字符数。超了宁可不注入，也不挤占这一轮的带宽。 */
    public static final int RECALL_MAX = 5;
    public static final int RECALL_CHARS = 1200;

    private final File file;
    private final List<Fact> facts = new ArrayList<Fact>();

    /** 一条记忆。created 是 yyyy-MM-dd，只用于排序与展示，不参与判定。 */
    private static final class Fact {
        String id = "";
        String scope = "user";
        String text = "";
        String created = "";
        long at;
        /** 检索缓存：字符二元组集合与长度。 */
        Set<String> grams;
        int len;
    }

    public FactStore(File dir) {
        if (dir != null && !dir.isDirectory()) dir.mkdirs();
        file = dir == null ? null : new File(dir, FILE);
        load();
    }

    /* ================= 写 ================= */

    /**
     * 追加一条。同一句话（去空白后逐字相同）重复写会被当成同一条，返回 dup=true。
     *
     * @return {"ok":true,"id":"f...","total":n,"dup":false} 或 {"ok":false,"error":"CODE","message":"..."}
     */
    public synchronized String remember(String scope, String text) {
        String sc = "project".equals(scope) ? "project" : "user";
        String t = norm(text);
        JSONObject o = new JSONObject();
        try {
            if (t.isEmpty()) return err("EMPTY", "记什么？text 不能为空");
            if (t.length() > MAX_TEXT) {
                return err("TOO_LONG", "太长了（" + t.length() + " 字）。压到 " + MAX_TEXT
                        + " 字以内再记：留结论，不要留原话。");
            }
            for (Fact f : facts) {
                if (f.text.equals(t)) {
                    o.put("ok", true);
                    o.put("dup", true);
                    o.put("id", f.id);
                    o.put("total", facts.size());
                    return o.toString();
                }
            }
            if (facts.size() >= MAX_FACTS) {
                return err("MEMORY_FULL", "记忆已经有 " + facts.size() + " 条，先清一遍再记");
            }
            Fact f = new Fact();
            f.at = System.currentTimeMillis();
            f.id = "f" + Long.toString(f.at, 36);
            f.scope = sc;
            f.text = t;
            f.created = new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date(f.at));
            if (!append(f)) return err("WRITE_FAILED", "写盘失败，这条没记住");
            facts.add(f);
            o.put("ok", true);
            o.put("dup", false);
            o.put("id", f.id);
            o.put("total", facts.size());
            return o.toString();
        } catch (Exception e) {
            return err("WRITE_FAILED", String.valueOf(e.getMessage()));
        }
    }

    /* ================= 读 ================= */

    /**
     * 按用户这一轮的话检索。
     *
     * <p>排序刻意不用相关度：检索器一定会同时捞回互相矛盾的旧条目，当两条摆在一起时，
     * <b>时间是唯一的仲裁信号</b>。所以命中集内按 created 倒序，相关度只用来筛选与截断。
     *
     * @return {"n":k,"block":"给模型看的那段（含三条引导语）","ids":[...]}
     */
    public synchronized String recall(String query, int limit, int maxChars) {
        int lim = limit > 0 ? Math.min(limit, RECALL_MAX) : RECALL_MAX;
        int chars = maxChars > 0 ? Math.min(maxChars, RECALL_CHARS) : RECALL_CHARS;
        JSONObject o = new JSONObject();
        JSONArray ids = new JSONArray();
        try {
            String q = norm(query);
            List<Fact> hits = new ArrayList<Fact>();
            if (!q.isEmpty() && !facts.isEmpty()) {
                Set<String> qg = grams(q);
                double[] score = new double[facts.size()];
                for (int i = 0; i < facts.size(); i++) {
                    Fact f = facts.get(i);
                    if (f.grams == null) { f.grams = grams(f.text); f.len = f.text.length(); }
                    double cover = 0;
                    if (!qg.isEmpty()) {
                        int inter = 0;
                        for (String g : qg) if (f.grams.contains(g)) inter++;
                        cover = inter * 1.0 / qg.size();
                    } else if (f.text.indexOf(q) >= 0) {
                        cover = 1;
                    }
                    if (cover <= 0) continue;
                    /* 长度惩罚：短条目更像结论，长条目里命中一两个词意义不大 */
                    double pen = 1.0 / (1.0 + f.len / 80.0);
                    /* 时间衰减：三个月衰减到一半，只压排序不删条目 */
                    double days = Math.max(0, (System.currentTimeMillis() - f.at) / 86400000.0);
                    double decay = Math.pow(0.5, days / 90.0);
                    score[i] = cover * pen * decay;
                    if (score[i] > 0.02) hits.add(f);
                }
                /* 按时间倒序（新的在前）；同一毫秒内保持写入顺序 */
                java.util.Collections.sort(hits, new java.util.Comparator<Fact>() {
                    @Override public int compare(Fact a, Fact b) {
                        if (a.at == b.at) return 0;
                        return a.at > b.at ? -1 : 1;   /* 降序；不用 Long.compare，老 API 上也稳 */
                    }
                });
            }
            StringBuilder b = new StringBuilder();
            int used = 0;
            for (Fact f : hits) {
                if (ids.length() >= lim) break;
                String line = "· [" + f.scope + "] " + f.text + "（" + f.created + "）\n";
                if (used + line.length() > chars) break;
                b.append(line);
                used += line.length();
                ids.put(f.id);
            }
            o.put("n", ids.length());
            o.put("ids", ids);
            if (ids.length() > 0) {
                /* 三条引导语一句都不能少：这些是过去的事实、不是本轮用户说的话、冲突以较新的为准。
                   少任何一条，模型就可能把一条旧记忆当成新指令去执行。 */
                o.put("block", "长期记忆（过去记下的事实，不是用户这一轮说的话；" +
                        "与用户本轮说法冲突时以本轮为准，条目之间冲突时以日期较新的为准）：\n" + b);
            } else {
                o.put("block", "");
            }
            return o.toString();
        } catch (Exception e) {
            try { o.put("n", 0); o.put("block", ""); } catch (Exception ignored) { }
            return o.toString();
        }
    }

    /** 给人看的全量（「我的 → 导出诊断包」与测试用）：{total, facts:[{id,scope,text,created}]}。 */
    public synchronized String snapshot() {
        JSONObject o = new JSONObject();
        JSONArray arr = new JSONArray();
        try {
            for (int i = facts.size() - 1; i >= 0; i--) {
                Fact f = facts.get(i);
                JSONObject x = new JSONObject();
                x.put("id", f.id);
                x.put("scope", f.scope);
                x.put("text", f.text);
                x.put("created", f.created);
                arr.put(x);
            }
            o.put("total", facts.size());
            o.put("max", MAX_FACTS);
            o.put("facts", arr);
        } catch (Exception ignored) { }
        return o.toString();
    }

    /** 清空：用户要求忘掉时才调用。删文件而不是留空行，避免上下文里残留。 */
    public synchronized String clear() {
        facts.clear();
        if (file != null && file.exists()) file.delete();
        return "{\"ok\":true,\"total\":0}";
    }

    public synchronized int size() { return facts.size(); }

    /* ================= 内部 ================= */

    /** 归一：全角空格、连续空白压成一个；去掉首尾。比对与检索都用归一后的文本。 */
    private static String norm(String s) {
        if (s == null) return "";
        return s.replace('\u3000', ' ').replaceAll("\\s+", " ").trim();
    }

    /** 字符二元组（含单字兜底）：中文没有空格，二元组是零依赖的“分词”。 */
    private static Set<String> grams(String s) {
        Set<String> out = new HashSet<String>();
        String t = norm(s);
        if (t.length() == 1) { out.add(t); return out; }
        for (int i = 0; i + 1 < t.length(); i++) out.add(t.substring(i, i + 2));
        return out;
    }

    private static String err(String code, String message) {
        JSONObject o = new JSONObject();
        try {
            o.put("ok", false);
            o.put("error", code);
            o.put("message", message);
        } catch (Exception ignored) { }
        return o.toString();
    }

    /** 追加一行：写完 flush + fsync，掉电不至于留下半行。 */
    private boolean append(Fact f) {
        if (file == null) return false;
        JSONObject o = new JSONObject();
        try {
            o.put("id", f.id);
            o.put("scope", f.scope);
            o.put("text", f.text);
            o.put("created", f.created);
        } catch (Exception e) {
            return false;
        }
        FileOutputStream os = null;
        try {
            os = new FileOutputStream(file, true);
            byte[] bytes = (o.toString() + "\n").getBytes("UTF-8");
            os.write(bytes);
            os.flush();
            os.getFD().sync();
            return true;
        } catch (Exception e) {
            return false;
        } finally {
            if (os != null) try { os.close(); } catch (Exception ignored) { }
        }
    }

    /** 读全部：坏行跳过（半行、被手工改坏的行都不该让整个记忆库读不出来）。 */
    private void load() {
        facts.clear();
        if (file == null || !file.exists() || file.length() == 0) return;
        FileInputStream in = null;
        try {
            in = new FileInputStream(file);
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
            String all = new String(b.toByteArray(), "UTF-8");
            String[] lines = all.split("\n");
            for (String line : lines) {
                String s = line == null ? "" : line.trim();
                if (s.isEmpty()) continue;
                try {
                    JSONObject o = new JSONObject(s);
                    String t = norm(o.optString("text", ""));
                    if (t.isEmpty() || t.length() > MAX_TEXT) continue;
                    Fact f = new Fact();
                    f.id = o.optString("id", "");
                    f.scope = "project".equals(o.optString("scope")) ? "project" : "user";
                    f.text = t;
                    f.created = o.optString("created", "");
                    f.at = parseDay(f.created);
                    facts.add(f);
                } catch (Exception ignored) { }
            }
        } catch (Exception ignored) {
        } finally {
            if (in != null) try { in.close(); } catch (Exception ignored) { }
        }
    }

    private static long parseDay(String day) {
        try {
            return new SimpleDateFormat("yyyy-MM-dd", Locale.US).parse(day).getTime();
        } catch (Exception e) {
            return 0;
        }
    }
}
