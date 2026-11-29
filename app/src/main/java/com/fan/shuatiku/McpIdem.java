package com.fan.shuatiku;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * MCP 幂等键与「结果能不能缓存」的纯逻辑。
 *
 * <p>拆出来是为了能在桌面 JDK 上直接测：这两个口径一旦写错，客户端重试会拿到
 * 「请选择题库」这类中间态，或者临时写盘失败被缓存十分钟，页面只能干等。
 */
final class McpIdem {
    private McpIdem() { }

    /** 方法 + 工具名 + 规范化参数 + MRTR 的 requestState / inputResponses。 */
    static String opKey(String json) {
        try {
            JSONObject q = new JSONObject(json);
            String method = q.optString("method", "");
            JSONObject p = q.optJSONObject("params");
            Object name = p == null ? "" : p.opt("name");
            Object args = p == null ? null : p.opt("arguments");
            String state = p == null ? "" : p.optString("requestState", "");
            Object answers = p == null ? null : p.opt("inputResponses");
            String raw = method + "|" + name + "|" + canon(args) + "|" + state + "|" + canon(answers);
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(raw.getBytes(StandardCharsets.UTF_8));
            StringBuilder b = new StringBuilder(d.length * 2);
            for (byte x : d) b.append(String.format(Locale.US, "%02x", x & 0xff));
            return b.toString();
        } catch (Exception e) {
            return "raw:" + (json == null ? "" : json);
        }
    }

    /**
     * 只有真成功的写结果才进缓存：input_required（等用户补答案）、isError、非 complete、
     * 以及 JSON-RPC error 都不算。老协议没有 resultType，只要不是错误就当完成。
     */
    static boolean replyCacheable(String json) {
        if (json == null || json.isEmpty()) return false;
        try {
            JSONObject r = new JSONObject(json);
            if (r.optJSONObject("error") != null) return false;
            JSONObject result = r.optJSONObject("result");
            if (result == null) return false;
            if (result.optBoolean("isError", false)) return false;
            String type = result.optString("resultType", "");
            return type.isEmpty() || "complete".equals(type);
        } catch (Exception e) {
            return false;
        }
    }

    /** 参数规范化：键排序、递归。客户端换键序重试也算同一个操作。 */
    private static String canon(Object v) {
        if (v == null || v == JSONObject.NULL) return "null";
        if (v instanceof JSONObject) {
            TreeMap<String, Object> m = new TreeMap<String, Object>();
            JSONObject o = (JSONObject) v;
            Iterator<String> it = o.keys();
            while (it.hasNext()) {
                String k = it.next();
                m.put(k, o.opt(k));
            }
            StringBuilder b = new StringBuilder("{");
            boolean first = true;
            for (Map.Entry<String, Object> e : m.entrySet()) {
                if (!first) b.append(',');
                first = false;
                b.append(JSONObject.quote(e.getKey())).append(':').append(canon(e.getValue()));
            }
            return b.append('}').toString();
        }
        if (v instanceof JSONArray) {
            JSONArray a = (JSONArray) v;
            StringBuilder b = new StringBuilder("[");
            for (int i = 0; i < a.length(); i++) {
                if (i > 0) b.append(',');
                b.append(canon(a.opt(i)));
            }
            return b.append(']').toString();
        }
        if (v instanceof String) return JSONObject.quote((String) v);
        return String.valueOf(v);
    }
}
