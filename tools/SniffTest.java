package com.fan.shuatiku;

public class SniffTest {
    static int pass=0, fail=0;
    static void ok(String n, boolean c){ ok(n, c, null); }
    static void ok(String n, boolean c, String d){ if(c){pass++;System.out.println("  [PASS] "+n);} else {fail++;System.out.println("  [FAIL] "+n+(d==null?"":"  ("+d+")"));} }
    public static void main(String[] a) {
        System.out.println("=== sniff: 后缀缺失时按文件头认格式 ===");
        ok("PDF 头被认出", ".pdf".equals(TextExtract.sniff(new byte[]{'%','P','D','F','-','1','.','4'})), TextExtract.sniff(new byte[]{'%','P','D','F'}));
        ok("zip/docx 头被认出", ".docx".equals(TextExtract.sniff(new byte[]{'P','K',3,4,20,0,0,0})), TextExtract.sniff(new byte[]{'P','K',3,4}));
        ok("纯文本认不出（返回 null，交给文本路径）", TextExtract.sniff("1、题干\nA、选项".getBytes(java.nio.charset.StandardCharsets.UTF_8)) == null);
        ok("太短的字节不炸", TextExtract.sniff(new byte[]{'%'}) == null);
        ok("null 不炸", TextExtract.sniff(null) == null);
        ok("空数组不炸", TextExtract.sniff(new byte[0]) == null);
        ok("docx 的 PK\\x03\\x04 与 zip 共用同一判断", ".docx".equals(TextExtract.sniff(new byte[]{'P','K',3,4,1,2,3,4})));
        ok("PK 但版本号不对不算 zip", TextExtract.sniff(new byte[]{'P','K',7,8,0,0,0,0}) == null);
        System.out.println();
        System.out.println("=== plain: BOM 与编码（UTF-8 / UTF-16LE / UTF-16BE / GB18030） ===");
        String sample = "题目：下列哪个是传输层协议？";
        ok("UTF-8 BOM 照常解码", sample.equals(TextExtract.plain(("\uFEFF" + sample).getBytes(java.nio.charset.StandardCharsets.UTF_8))), TextExtract.plain(("\uFEFF" + sample).getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        ok("UTF-16LE BOM 照常解码", sample.equals(TextExtract.plain(("\uFEFF" + sample).getBytes(java.nio.charset.StandardCharsets.UTF_16LE))), TextExtract.plain(("\uFEFF" + sample).getBytes(java.nio.charset.StandardCharsets.UTF_16LE)));
        ok("UTF-16BE BOM 能正确解码（不再落到 GB18030 乱码）", sample.equals(TextExtract.plain(("\uFEFF" + sample).getBytes(java.nio.charset.StandardCharsets.UTF_16BE))), TextExtract.plain(("\uFEFF" + sample).getBytes(java.nio.charset.StandardCharsets.UTF_16BE)));
        ok("无 BOM 的 GB18030 照常回退", sample.equals(TextExtract.plain(sample.getBytes(java.nio.charset.Charset.forName("GB18030")))));
        System.out.println();
        System.out.println("=== looksLikeText: 无后缀/陌生后缀的纯文本兜底 ===");
        byte[] utf8 = sample.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] gbk = sample.getBytes(java.nio.charset.Charset.forName("GB18030"));
        ok("UTF-8 中文像纯文本", TextExtract.looksLikeText(utf8));
        ok("GB18030 中文像纯文本", TextExtract.looksLikeText(gbk));
        ok("UTF-16BE BOM 像纯文本", TextExtract.looksLikeText(("\uFEFF" + sample).getBytes(java.nio.charset.StandardCharsets.UTF_16BE)));
        ok("含 NUL 的二进制不像纯文本", !TextExtract.looksLikeText(new byte[]{1, 2, 0, 3, 4}));
        ok("空内容不算纯文本", !TextExtract.looksLikeText(new byte[0]));
        ok("null 不算纯文本", !TextExtract.looksLikeText(null));
        System.out.println();
        System.out.println("=== extract: 无后缀纯文本走文本路径 ===");
        try {
            String out = TextExtract.extract(null, new java.io.ByteArrayInputStream(utf8), "题库", null, utf8.length);
            ok("无后缀 UTF-8 文本能导入", out.contains("传输层协议"), out);
            String outGbk = TextExtract.extract(null, new java.io.ByteArrayInputStream(gbk), "题库.txt", null, gbk.length);
            ok("带 .txt 后缀的 GB18030 照常导入", outGbk.contains("传输层协议"), outGbk);
            String outBe = TextExtract.extract(null, new java.io.ByteArrayInputStream(("\uFEFF" + sample).getBytes(java.nio.charset.StandardCharsets.UTF_16BE)), "题库", null, 0);
            ok("无后缀 UTF-16BE 文本能导入", outBe.contains("传输层协议"), outBe);
        } catch (Exception e) {
            ok("无后缀纯文本 extract 不抛异常", false, e.toString());
        }
        System.out.println();
        if(fail>0){ System.out.println("失败 "+fail+" 项"); System.exit(1);} 
        System.out.println("全部通过："+pass+" 项");
    }
}
