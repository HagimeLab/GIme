package com.fan.shuatiku;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

/**
 * 抖音 Web 接口的 a_bogus 签名（bdms v1.0.1.19-fix.01 口径）。
 *
 * <p>改编自 Evil0ctal/Douyin_TikTok_Download_API 与 JoeanAmier/TikTokDownloader
 * 的公开纯算法实现（Apache-2.0）。零 Android 依赖、零 JS 引擎：
 * SM3 + 指纹串 + 非标准 RC4 + 自定义字母表 base64，桌面单测直接打。
 *
 * <p>三条哈希链分别绑定 query、POST body、User-Agent —— 所以
 * <b>签名时用的 UA 必须与实际发请求的 UA 一字不差</b>，body 同理。
 *
 * <p>噪声源可注入（{@link Noise}）：测试喂固定序列做已知答案对照，
 * 运行时用 {@link java.util.Random}。噪声消耗顺序与参考实现严格一致，
 * 顺序错了签名就错，KAT 会先红。
 */
public final class ABogus {

    /** 噪声源：返回 [0,1) 的 double，对应参考实现的 rng.random()。 */
    public interface Noise { double next(); }

    private static final String S3 = "ckdp1h4ZKsUB80/Mfvw36XIgR25+WQAlEi7NLboqYTOPuzmFjJnryx9HVGDaStCe";
    private static final String S4 = "Dkdpgh2ZmsQB80/MfvV36XI1R45-WUAlEixNLwoqYTOPuzKFjJnry79HbGcaStCe";
    private static final String SALT = "dhzx";
    private static final int[] HEADER_MAGIC = {3, 82};
    private static final int[] SDK_VERSION = {1, 0, 1, 0};
    private static final int PAYLOAD_KEY = 0xD3;
    private static final long FORTNIGHT_EPOCH_MS = 1721836800000L;
    static final int PAGE_ID = 6241;
    static final int AID = 6383;
    private static final int[] NOISE_MASKS = {0x91, 0x42, 0x2C};
    private static final int[] DATA_MASKS = {0x6E, 0xBD, 0xD3};

    /** 五十个标量字段在载荷中的固定排列顺序。 */
    private static final String[] FIELD_ORDER = {
            "L34", "L44", "L56", "L61", "L73", "L29", "L70", "L45", "L35", "L49",
            "L38", "L66", "L51", "L68", "L28", "L48", "L64", "L47", "L30", "L71",
            "L26", "L55", "L31", "L69", "L59", "L40", "L62", "L63", "L27", "L72",
            "L41", "L74", "L57", "L52", "L42", "L39", "L33", "L67", "L53", "L43",
            "L65", "L46", "L36", "L24", "L60", "L32", "L79", "L80", "L84", "L85",
    };

    private static final int ENV_FLAGS = 1;
    private static final int DETECT_FLAGS = 14;
    private static final int NR_FLAGS = 0x21;
    private static final int TRIPWIRE_LOCKED = 3;
    private static final int CALL_BUCKET = 6;

    /** 与 Windows 桌面 UA 配套的屏幕几何报告（内窗|外窗|可用区|屏幕|平台）。 */
    public static final String DEFAULT_BROWSER_INFO =
            "1536|742|1536|864|1536|864|1536|864|Win32";

    private final String userAgent;
    private final String browserInfo;
    private final Noise noise;

    public ABogus(String userAgent) {
        this(userAgent, DEFAULT_BROWSER_INFO, new Noise() {
            private final java.util.Random r = new java.util.Random();
            @Override public double next() { return r.nextDouble(); }
        });
    }

    public ABogus(String userAgent, String browserInfo, Noise noise) {
        this.userAgent = userAgent;
        this.browserInfo = browserInfo;
        this.noise = noise;
    }

    /** GET 请求：body 传空串。nowMs 用系统时钟。 */
    public String sign(String query) {
        return sign(query, "", System.currentTimeMillis());
    }

    /**
     * 计算一次请求的 a_bogus（未做 URL 编码，调用方追加 query 时自行 percent-encode）。
     * query 是即将发送的完整 query 串（不含 a_bogus 本身）；POST 的 body 原样参与哈希。
     */
    public String sign(String query, String body, long nowMs) {
        if (nowMs < FORTNIGHT_EPOCH_MS) {
            throw new IllegalArgumentException("clock before a_bogus epoch: " + nowMs);
        }
        Map<String, Integer> f = fields(query, body == null ? "" : body, nowMs);

        /* 噪声消耗顺序（与参考实现逐次对齐，KAT 钉死）：
           ① version 前半 maskPair 1 次；② probeNoise 1 次 + tripwireNoise 1 次
           + version 后半 maskPair 1 次（low/high 被覆盖但噪声仍被抽取）；
           ③ headerNoise 1 次 + header maskPair 1 次；④ expandNoise 每 3 字节 1 次。 */
        int[] version = new int[8];
        System.arraycopy(maskPair(SDK_VERSION[0], SDK_VERSION[1], -1, -1), 0, version, 0, 4);
        int probe = probeNoise();
        int tripwire = tripwireNoise();
        System.arraycopy(maskPair(SDK_VERSION[2], SDK_VERSION[3], probe, tripwire), 0, version, 4, 4);

        int checksum = 0;
        for (int b : version) checksum ^= b;
        for (String name : FIELD_ORDER) checksum ^= f.get(name);

        byte[] info = jsBytes(browserInfo);
        byte[] tail = jsBytes(((nowMs + 3) & 0xFF) + ",");
        byte[] bodyBytes = new byte[FIELD_ORDER.length + info.length + tail.length + 1];
        int p = 0;
        for (String name : FIELD_ORDER) bodyBytes[p++] = (byte) (int) f.get(name);
        System.arraycopy(info, 0, bodyBytes, p, info.length); p += info.length;
        System.arraycopy(tail, 0, bodyBytes, p, tail.length); p += tail.length;
        bodyBytes[p] = (byte) checksum;

        int hn = headerNoise(userAgent);
        int[] header = maskPair(HEADER_MAGIC[0], HEADER_MAGIC[1], -1, hn);

        byte[] frame = expandNoise(bodyBytes);
        byte[] plain = new byte[version.length + frame.length];
        for (int i = 0; i < version.length; i++) plain[i] = (byte) version[i];
        System.arraycopy(frame, 0, plain, version.length, frame.length);
        byte[] sealed = rc4(new byte[]{(byte) PAYLOAD_KEY}, plain);

        byte[] out = new byte[header.length + sealed.length];
        for (int i = 0; i < header.length; i++) out[i] = (byte) header[i];
        System.arraycopy(sealed, 0, out, header.length, sealed.length);
        return encodeBase64(out, S4);
    }

    /* ==================== 字段装配 ==================== */

    private Map<String, Integer> fields(String query, String body, long now) {
        int[] dq = digestOf(query);
        int[] db = digestOf(body);
        int[] du = userAgentDigest(userAgent);
        long ink = now - 1;
        long fortnights = (now - FORTNIGHT_EPOCH_MS) / (1000L * 60 * 60 * 24 * 14);
        byte[] info = jsBytes(browserInfo);
        byte[] tail = jsBytes(((now + 3) & 0xFF) + ",");

        Map<String, Integer> f = new HashMap<String, Integer>();
        f.put("L24", 41);
        f.put("L26", (int) fortnights);
        f.put("L27", CALL_BUCKET);
        f.put("L28", 3);
        f.put("L35", ENV_FLAGS & 0xFF);
        f.put("L36", (ENV_FLAGS / 256) & 0xFF);
        f.put("L38", NR_FLAGS & 0xFF);
        f.put("L39", (NR_FLAGS >> 8) & 0xFF);
        f.put("L66", TRIPWIRE_LOCKED);
        f.put("L79", info.length & 0xFF);
        f.put("L80", (info.length >> 8) & 0xFF);
        f.put("L84", tail.length & 0xFF);
        f.put("L85", (tail.length >> 8) & 0xFF);
        le(f, 29, now, 6);
        le(f, 44, DETECT_FLAGS, 4);
        for (int i = 0; i < 4; i++) f.put("L" + (40 + i), 0);   /* NR_TAG */
        le(f, 60, ink, 6);
        le(f, 67, PAGE_ID, 4);
        le(f, 71, AID, 4);
        /* 三条哈希链：query / body / user_agent 各贡献三字节 */
        f.put("L48", dq[9]);  f.put("L49", dq[18]); f.put("L51", canary(dq, 3, 11, 12));
        f.put("L52", db[10]); f.put("L53", db[19]); f.put("L55", canary(db, 4, 8, 9));
        f.put("L56", du[11]); f.put("L57", du[21]); f.put("L59", canary(du, 5, 12, 13));
        return f;
    }

    private static void le(Map<String, Integer> f, int base, long value, int count) {
        for (int i = 0; i < count; i++) f.put("L" + (base + i), (int) ((value >>> (8 * i)) & 0xFF));
    }

    /** digest[offset:] 起第一个不等于 sentinel 的字节；全等则取 fallback。 */
    static int canary(int[] digest, int offset, int sentinel, int fallback) {
        for (int i = offset; i < digest.length; i++) {
            if (digest[i] != sentinel) return digest[i];
        }
        return fallback;
    }

    /** SM3(SM3(text + SALT))：内层按 UTF-8，外层按原始 32 字节。 */
    static int[] digestOf(String text) {
        byte[] inner = Sm3.hashUtf8(text + SALT);
        return Sm3.toArray(inner);
    }

    /** 第三条链：非标准 RC4 加密 UA → s3 字母表 base64 → 一次 SM3。 */
    static int[] userAgentDigest(String ua) {
        byte[] key = {(byte) (ENV_FLAGS / 256), (byte) (ENV_FLAGS % 256), (byte) (DETECT_FLAGS % 256)};
        byte[] raw = jsBytes(ua.trim());
        byte[] sealed = rc4(key, raw);
        String b64 = encodeBase64(sealed, S3);
        return Sm3.toArray(b64.getBytes(StandardCharsets.UTF_8));
    }

    /* ==================== 噪声与掩码 ==================== */

    private int[] maskPair(int p0, int p1, int low, int high) {
        int n = (int) (noise.next() * 65535);
        int lo = low < 0 ? (n & 0xFF) : (low & 0xFF);
        int hi = high < 0 ? ((n >> 8) & 0xFF) : (high & 0xFF);
        return new int[]{
                (lo & 0xAA) | (p0 & 0x55),
                (lo & 0x55) | (p0 & 0xAA),
                (hi & 0xAA) | (p1 & 0x55),
                (hi & 0x55) | (p1 & 0xAA),
        };
    }

    private int probeNoise() {
        int v = (int) (noise.next() * 240);
        return v > 109 ? v + v % 2 + 1 : v;
    }

    private int tripwireNoise() {
        return ((int) (noise.next() * 255) & 0x4D) | 0xB2;
    }

    private int headerNoise(String ua) {
        String u = ua.toLowerCase();
        int base;
        if (u.contains("edg")) base = 125;
        else if (u.contains("huawei")) base = 170;
        else if (u.contains("firefox")) base = 40;
        else if (u.contains("chrome")) base = 0;
        else if (u.contains("safari")) base = 81;
        else base = 210;
        return (base + (int) (noise.next() * 40)) & 0xFF;
    }

    private byte[] expandNoise(byte[] body) {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        for (int off = 0; off < body.length; off += 3) {
            int len = Math.min(3, body.length - off);
            if (len < 3) {
                out.write(body[off] & 0xFF);
                if (len > 1 && body[off + 1] != 0) out.write(body[off + 1] & 0xFF);
                continue;
            }
            int n = ((int) (noise.next() * 1000)) & 0xFF;
            int g0 = body[off] & 0xFF, g1 = body[off + 1] & 0xFF, g2 = body[off + 2] & 0xFF;
            out.write((n & NOISE_MASKS[0]) | (g0 & DATA_MASKS[0]));
            out.write((n & NOISE_MASKS[1]) | (g1 & DATA_MASKS[1]));
            out.write((n & NOISE_MASKS[2]) | (g2 & DATA_MASKS[2]));
            out.write((g0 & NOISE_MASKS[0]) | (g1 & NOISE_MASKS[1]) | (g2 & NOISE_MASKS[2]));
        }
        return out.toByteArray();
    }

    /* ==================== 编码原语 ==================== */

    /**
     * SDK 的 charCodeAt 规则：逐 UTF-16 码元，低于 U+0100 输出一字节，
     * 高于则输出两个大端字节。不是 UTF-8 —— 汉字这里是两字节。
     */
    static byte[] jsBytes(String text) {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        for (int i = 0; i < text.length(); i++) {
            int c = text.charAt(i);
            if ((c & 0xFF00) != 0) out.write((c >> 8) & 0xFF);
            out.write(c & 0xFF);
        }
        return out.toByteArray();
    }

    /** SDK 的 RC4：S 盒降序初始化、密钥调度用乘法。不是标准 RC4。 */
    static byte[] rc4(byte[] key, byte[] data) {
        int[] box = new int[256];
        for (int i = 0; i < 256; i++) box[255 - i] = i;
        int j = 0;
        for (int i = 0; i < 256; i++) {
            j = (j * box[i] + j + (key[i % key.length] & 0xFF)) % 256;
            int t = box[i]; box[i] = box[j]; box[j] = t;
        }
        byte[] out = new byte[data.length];
        int i = 0; j = 0;
        for (int k = 0; k < data.length; k++) {
            i = (i + 1) % 256;
            j = (j + box[i]) % 256;
            int t = box[i]; box[i] = box[j]; box[j] = t;
            out[k] = (byte) ((data[k] & 0xFF) ^ box[(box[i] + box[j]) % 256]);
        }
        return out;
    }

    /** SDK 字母表上的 base64，字面量 "=" 填充。 */
    static String encodeBase64(byte[] data, String table) {
        StringBuilder out = new StringBuilder();
        for (int off = 0; off < data.length; off += 3) {
            int len = Math.min(3, data.length - off);
            int b0 = data[off] & 0xFF;
            int b1 = len > 1 ? data[off + 1] & 0xFF : 0;
            int b2 = len > 2 ? data[off + 2] & 0xFF : 0;
            int block = (b0 << 16) | (b1 << 8) | b2;
            out.append(table.charAt((block >> 18) & 0x3F));
            out.append(table.charAt((block >> 12) & 0x3F));
            if (len > 1) out.append(table.charAt((block >> 6) & 0x3F));
            if (len > 2) out.append(table.charAt(block & 0x3F));
        }
        int pad = (4 - out.length() % 4) % 4;
        for (int i = 0; i < pad; i++) out.append('=');
        return out.toString();
    }
}