package com.fan.shuatiku;

/**
 * SM3 摘要（GB/T 32905-2016），抖音 a_bogus 签名的哈希底座。
 *
 * <p>零 Android 依赖，桌面单测直接打（标准向量 "abc" 钉死实现）。
 * 改编自 Evil0ctal/Douyin_TikTok_Download_API 与 JoeanAmier/TikTokDownloader
 * 的公开纯算法实现（Apache-2.0），按国标逐条对照过。
 */
public final class Sm3 {

    private static final int[] IV = {
            0x7380166F, 0x4914B2B9, 0x172442D7, 0xDA8A0600,
            0xA96F30BC, 0x163138AA, 0xE38DEE4D, 0xB0FB0E4E,
    };
    private static final int T0 = 0x79CC4519;
    private static final int T1 = 0x7A879D8A;

    private Sm3() { }

    private static int rotl(int x, int n) {
        n &= 31;
        return (x << n) | (x >>> (32 - n));
    }

    /** 32 字节摘要。 */
    public static byte[] hash(byte[] msg) {
        int[] state = IV.clone();
        byte[] padded = pad(msg);
        for (int off = 0; off < padded.length; off += 64) {
            compress(state, padded, off);
        }
        byte[] out = new byte[32];
        for (int i = 0; i < 8; i++) {
            out[i * 4]     = (byte) (state[i] >>> 24);
            out[i * 4 + 1] = (byte) (state[i] >>> 16);
            out[i * 4 + 2] = (byte) (state[i] >>> 8);
            out[i * 4 + 3] = (byte) state[i];
        }
        return out;
    }

    public static byte[] hashUtf8(String s) {
        return hash(s.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    /** 摘要按无符号整数数组返回（a_bogus 的三条哈希链按下标取字节）。 */
    public static int[] toArray(byte[] msg) {
        byte[] h = hash(msg);
        int[] out = new int[32];
        for (int i = 0; i < 32; i++) out[i] = h[i] & 0xFF;
        return out;
    }

    private static byte[] pad(byte[] msg) {
        long bits = (long) msg.length * 8;
        int padLen = (56 - (msg.length + 1) % 64) % 64;
        if (padLen < 0) padLen += 64;
        byte[] out = new byte[msg.length + 1 + padLen + 8];
        System.arraycopy(msg, 0, out, 0, msg.length);
        out[msg.length] = (byte) 0x80;
        for (int i = 0; i < 8; i++) {
            out[out.length - 1 - i] = (byte) (bits >>> (8 * i));
        }
        return out;
    }

    private static void compress(int[] state, byte[] block, int off) {
        int[] w = new int[68];
        for (int i = 0; i < 16; i++) {
            w[i] = ((block[off + i * 4] & 0xFF) << 24)
                    | ((block[off + i * 4 + 1] & 0xFF) << 16)
                    | ((block[off + i * 4 + 2] & 0xFF) << 8)
                    | (block[off + i * 4 + 3] & 0xFF);
        }
        for (int i = 16; i < 68; i++) {
            int x = w[i - 16] ^ w[i - 9] ^ rotl(w[i - 3], 15);
            x = x ^ rotl(x, 15) ^ rotl(x, 23);
            w[i] = x ^ rotl(w[i - 13], 7) ^ w[i - 6];
        }
        int a = state[0], b = state[1], c = state[2], d = state[3];
        int e = state[4], f = state[5], g = state[6], h = state[7];
        for (int j = 0; j < 64; j++) {
            int t = j < 16 ? T0 : T1;
            int ss1 = rotl(rotl(a, 12) + e + rotl(t, j), 7);
            int ss2 = ss1 ^ rotl(a, 12);
            int ff = j < 16 ? (a ^ b ^ c) : ((a & b) | (a & c) | (b & c));
            int gg = j < 16 ? (e ^ f ^ g) : ((e & f) | (~e & g));
            int tt1 = ff + d + ss2 + (w[j] ^ w[j + 4]);
            int tt2 = gg + h + ss1 + w[j];
            d = c;
            c = rotl(b, 9);
            b = a;
            a = tt1;
            h = g;
            g = rotl(f, 19);
            f = e;
            e = tt2 ^ rotl(tt2, 9) ^ rotl(tt2, 17);
        }
        state[0] ^= a; state[1] ^= b; state[2] ^= c; state[3] ^= d;
        state[4] ^= e; state[5] ^= f; state[6] ^= g; state[7] ^= h;
    }
}