package com.fan.shuatiku;

/**
 * ABogus / SM3 桌面回归：与参考 Python 实现逐字节对照（已知答案测试）。
 *
 * <p>噪声源喂固定序列 (i%97)/97，与 gen_vectors.py 的 SeqRandom 完全一致；
 * 三组向量（GET / POST / 中文 UA）的期望签名由参考实现离线生成后钉在这里。
 * 任何一边漂移都会先红。零 Android 依赖。
 */
public final class ABogusTest {

    private static int passed = 0;
    private static int failed = 0;

    private static void ok(String name, boolean cond) {
        if (cond) { passed++; }
        else { failed++; System.out.println("  [FAIL] " + name); }
    }

    private static void eq(String name, String expect, String actual) {
        if (expect.equals(actual)) { passed++; }
        else {
            failed++;
            System.out.println("  [FAIL] " + name);
            System.out.println("    expect: " + expect);
            System.out.println("    actual: " + actual);
        }
    }

    /** 与参考 SeqRandom 相同：循环 (i%97)/97。 */
    private static final class SeqNoise implements ABogus.Noise {
        private int i = 0;
        @Override public double next() { return (i++ % 97) / 97.0; }
    }

    private static String hex(byte[] b) {
        StringBuilder s = new StringBuilder();
        for (byte x : b) s.append(String.format("%02x", x & 0xFF));
        return s.toString();
    }

    public static void main(String[] args) {
        /* SM3 标准向量 "abc"（GB/T 32905-2016 附录 A）。 */
        eq("sm3(abc)",
                "66c7f0f462eeedd9d1f2d46bdc10e4e24167c4875cf2f7a2297da02b8f4ba8e0",
                hex(Sm3.hashUtf8("abc")));

        String ua = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                + "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";
        String info = "1536|742|1536|864|1536|864|1536|864|Win32";

        /* GET：body 空。 */
        ABogus g = new ABogus(ua, info, new SeqNoise());
        eq("kat/get",
                "mJsfDHyEm2WcOVKb8cJp9c3UnejMrsuyRTT/RN3PSxKVOZFPquPQMPcyGoKx4Pbb3WpikCVH4EzAYEncztU0ZenkqmpfumwWv42AnhXo8qwgTtT/LHDie8DFuwBKUQvNaA9aEAhR1sMn2fxRIrVplpBG75z95bjgbrpnp2b9jDS8pByTnn2YSfy=",
                g.sign("device_platform=webapp&aid=6383&channel=channel_pc_web&cursor=0&count=10&msToken=Zk9xAbCdEfGhIjKlMnOpQrStUvWxYz0123456789", "", 1764000000000L));

        /* POST：body 参与哈希。 */
        ABogus p = new ABogus(ua, info, new SeqNoise());
        eq("kat/post",
                "mJsfDHyEm2WcOVKb8cJp9cPUo06MrsuyBTT/bw-PSPOcOZzOquPQMTVyGFOx4Pbb3WpikCVH4EuVYEnPztWW0enkqmpfuDiRv42Anh0o8qwgTtT/LHDie8DFuwBKUQvNaA9aEAhR1sMn2fxRIrVplpBG75z95bjgbrpnp2b9jDS8pByTnn2cecTW9wf=",
                p.sign("device_platform=webapp&aid=6383&cursor=0&count=10", "count=10&cursor=0", 1764000000123L));

        /* 中文 UA：钉住 jsBytes 的逐码元两字节规则（非 UTF-8）。 */
        ABogus c = new ABogus("Mozilla/5.0 (Windows NT 10.0; Win64; x64) 测试浏览器/1.0", info, new SeqNoise());
        eq("kat/cjk_ua",
                "mJBV6HyEm2WcOVKb8crkHc3UnejMrsuypsT/RHrPSOFCOZFcquPQMPcyGoKg4PcT3WpikCVHzDUAYEncztU0ZenkqmpfumwWv42AnhXo8qwgTtT/LHDie8DFuwBKUQvNaA9aEAhR1sMn2fxRIrVplpBG75z95bjgbrpnp2b9jDS8pByTnn2YS3E=",
                c.sign("a=1&b=%E6%B5%8B%E8%AF%95", "", 1764000000000L));

        /* 结构性自检：输出只含 s4 字母表 + '='，且长度合理。 */
        String sig = new ABogus(ua).sign("aid=6383&count=10");
        ok("charset", sig.matches("[A-Za-z0-9/+=-]+"));
        ok("length", sig.length() > 100 && sig.length() < 260);

        /* 时钟早于纪元必须抛错（防止误传秒）。 */
        boolean threw = false;
        try { new ABogus(ua).sign("x=1", "", 1000L); } catch (IllegalArgumentException e) { threw = true; }
        ok("epoch-guard", threw);

        System.out.println("ABogusTest: " + passed + " passed, " + failed + " failed");
        if (failed > 0) System.exit(1);
    }
}