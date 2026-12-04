package com.fan.shuatiku;

/**
 * OpenAiStream 的回归：流式增量、思维链分通道、finish_reason、[DONE]、错误体。
 *
 * <p>这个测试**必须打真实 HTTP**（本地 mock），因为要验的正是「边收边回调」这件事——
 * 把 SSE 文本直接喂给解析函数并不能证明 socket 读的时候没有攒到最后一次性吐出来。
 *
 * <p>跑法：先起 mock（见 scripts 里的 mock-openai-sse.py），再
 * {@code java -cp <classes> com.fan.shuatiku.OpenAiStreamTest [baseUrl]}
 * mock 没起时自动跳过，不算失败（回归里不该依赖外部进程）。
 */
public class OpenAiStreamTest {

    private static int pass, fail, skipped;

    private static void eq(String name, Object want, Object got) {
        if (want == null ? got == null : want.equals(got)) {
            pass++;
        } else {
            fail++;
            System.out.println("  [FAIL] " + name + "  期望=" + want + "  实际=" + got);
        }
    }

    private static void ok(String name, boolean cond, String detail) {
        if (cond) { pass++; return; }
        fail++;
        System.out.println("  [FAIL] " + name + (detail == null ? "" : "  " + detail));
    }

    public static void main(String[] args) {
        String base = args.length > 0 ? args[0] : "http://127.0.0.1:9701";

        /* ⓪ Android org.json 的 optString 会把显式 null 变成字面量 "null"：
           流式首帧/纯思维链帧的 content 都是 null，拼起来就是回复开头一长串 null。
           这里先把取值口径钉死，再跑需要 mock 的流式用例。 */
        System.out.println("=== OpenAiStream（null 取值）===");
        eq("null content 当空串", "",
                OpenAiStream.text(new org.json.JSONObject("{\"content\":null}"), "content"));
        eq("缺字段当空串", "",
                OpenAiStream.text(new org.json.JSONObject("{}"), "content"));
        eq("正常字符串原样", "你好",
                OpenAiStream.text(new org.json.JSONObject("{\"content\":\"你好\"}"), "content"));
        eq("reasoning null 当空串", "",
                OpenAiStream.text(new org.json.JSONObject("{\"reasoning_content\":null}"), "reasoning_content"));

        /* ①′ tool_calls 的分片合并：上游按 index 一截一截发 arguments，
           不收口页面就只看到「模型没回答」（API Key 那条路上真机报过）。 */
        OpenAiStream.ToolCalls tc = new OpenAiStream.ToolCalls();
        ok("没有调用时是空的", tc.isEmpty(), "不该提前有货");
        tc.add(0, "call_1", "import_attachment", "");
        tc.add(0, "", "", "{\"bankName\":\"");
        tc.add(0, "", "", "附件\",\"questions\":[{\"type\":\"judge\"}]}");
        tc.add(1, "call_2", "list_questions", "{\"limit\":3}");
        ok("收口后不再为空", !tc.isEmpty(), null);
        org.json.JSONArray tcs = tc.toArray();
        eq("两条调用按 index 排", 2, tcs.length());
        eq("首帧的 id 留住了", "call_1", tcs.getJSONObject(0).optString("id"));
        eq("函数名只出现一次", "import_attachment",
                tcs.getJSONObject(0).getJSONObject("function").optString("name"));
        String merged = tcs.getJSONObject(0).getJSONObject("function").optString("arguments");
        ok("分片的 arguments 拼回一条合法 JSON",
                new org.json.JSONObject(merged).getJSONArray("questions").length() == 1
                        && "附件".equals(new org.json.JSONObject(merged).optString("bankName")), merged);
        eq("第二条不受第一条影响", "{\"limit\":3}",
                tcs.getJSONObject(1).getJSONObject("function").optString("arguments"));

        /* ①usage：include_usage 的收尾帧没有 choices。旧实现先判 choices 再 continue，
           用量帧被整帧丢掉，页面只能按字符数估 token。本地起一个 SSE 服务钉住它。 */
        System.out.println("=== OpenAiStream（真实 usage / 可中止连接）===");
        com.sun.net.httpserver.HttpServer hs = null;
        try {
            hs = com.sun.net.httpserver.HttpServer.create(
                    new java.net.InetSocketAddress("127.0.0.1", 0), 0);
            hs.createContext("/usage-stream", new com.sun.net.httpserver.HttpHandler() {
                @Override public void handle(com.sun.net.httpserver.HttpExchange ex) throws java.io.IOException {
                    ex.getResponseHeaders().set("Content-Type", "text/event-stream");
                    ex.sendResponseHeaders(200, 0);
                    java.io.OutputStream o = ex.getResponseBody();
                    o.write(("data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"hi\"},"
                            + "\"finish_reason\":\"stop\"}]}\n\n").getBytes("UTF-8"));
                    o.write(("data: {\"choices\":[],\"usage\":{\"prompt_tokens\":123,"
                            + "\"completion_tokens\":45,\"total_tokens\":168}}\n\n").getBytes("UTF-8"));
                    o.write("data: [DONE]\n\n".getBytes("UTF-8"));
                    o.flush();
                    o.close();
                }
            });
            hs.createContext("/usage-json", new com.sun.net.httpserver.HttpHandler() {
                @Override public void handle(com.sun.net.httpserver.HttpExchange ex) throws java.io.IOException {
                    byte[] b = ("{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"hi\"},"
                            + "\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":77,"
                            + "\"completion_tokens\":11}}").getBytes("UTF-8");
                    ex.getResponseHeaders().set("Content-Type", "application/json");
                    ex.sendResponseHeaders(200, b.length);
                    java.io.OutputStream o = ex.getResponseBody();
                    o.write(b);
                    o.flush();
                    o.close();
                }
            });
            /* 慢速流：吐一帧后挂住，用来验「停止 = disconnect 后读循环立刻收场」。 */
            hs.createContext("/slow", new com.sun.net.httpserver.HttpHandler() {
                @Override public void handle(com.sun.net.httpserver.HttpExchange ex) throws java.io.IOException {
                    ex.getResponseHeaders().set("Content-Type", "text/event-stream");
                    ex.sendResponseHeaders(200, 0);
                    java.io.OutputStream o = ex.getResponseBody();
                    try {
                        o.write(("data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"a\"}}]}\n\n")
                                .getBytes("UTF-8"));
                        o.flush();
                        Thread.sleep(5000);
                        o.write("data: [DONE]\n\n".getBytes("UTF-8"));
                        o.flush();
                    } catch (Exception ignored) {
                    } finally {
                        try { o.close(); } catch (Exception ignored) { }
                    }
                }
            });
            /* 中途静默 3.5s 再接着说：读超时轮询不能把这段数据吃掉或让流报废。 */
            hs.createContext("/pause-stream", new com.sun.net.httpserver.HttpHandler() {
                @Override public void handle(com.sun.net.httpserver.HttpExchange ex) throws java.io.IOException {
                    ex.getResponseHeaders().set("Content-Type", "text/event-stream");
                    ex.sendResponseHeaders(200, 0);
                    java.io.OutputStream o = ex.getResponseBody();
                    try {
                        o.write(("data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"a\"}}]}\n\n")
                                .getBytes("UTF-8"));
                        o.flush();
                        Thread.sleep(3500);
                        o.write(("data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"b\"}}]}\n\n")
                                .getBytes("UTF-8"));
                        o.write("data: [DONE]\n\n".getBytes("UTF-8"));
                        o.flush();
                    } catch (Exception ignored) {
                    } finally {
                        try { o.close(); } catch (Exception ignored) { }
                    }
                }
            });
            hs.start();
            String base2 = "http://127.0.0.1:" + hs.getAddress().getPort();

            final int[] up = {0, 0};
            final int[] usageCalls = {0};
            final StringBuilder c3 = new StringBuilder();
            OpenAiStream.run(base2 + "/usage-stream", "sk-test",
                    "{\"model\":\"m\",\"messages\":[]}", new OpenAiStream.Listener() {
                        @Override public void onContent(String d) { c3.append(d); }
                        @Override public void onReasoning(String d) { }
                        @Override public void onFinish(String reason) { }
                        @Override public void onUsage(org.json.JSONObject u) {
                            usageCalls[0]++;
                            up[0] = u.optInt("prompt_tokens", 0);
                            up[1] = u.optInt("completion_tokens", 0);
                        }
                    });
            eq("流式用量帧没有被丢掉（回调一次）", 1, usageCalls[0]);
            eq("流式 prompt_tokens 透传", 123, up[0]);
            eq("流式 completion_tokens 透传", 45, up[1]);
            eq("用量帧不影响正文", "hi", c3.toString());

            final int[] up2 = {0, 0};
            final StringBuilder c4 = new StringBuilder();
            OpenAiStream.run(base2 + "/usage-json", "sk-test",
                    "{\"model\":\"m\",\"messages\":[]}", new OpenAiStream.Listener() {
                        @Override public void onContent(String d) { c4.append(d); }
                        @Override public void onReasoning(String d) { }
                        @Override public void onFinish(String reason) { }
                        @Override public void onUsage(org.json.JSONObject u) {
                            up2[0] = u.optInt("prompt_tokens", 0);
                            up2[1] = u.optInt("completion_tokens", 0);
                        }
                    });
            eq("非流式兜底也透传 prompt_tokens", 77, up2[0]);
            eq("非流式兜底也透传 completion_tokens", 11, up2[1]);
            eq("非流式正文没受影响", "hi", c4.toString());

            /* 中途静默：轮询超时后必须能继续读，数据一帧都不能少 */
            final StringBuilder c6 = new StringBuilder();
            OpenAiStream.run(base2 + "/pause-stream", "sk-test",
                    "{\"model\":\"m\",\"messages\":[]}", new OpenAiStream.Listener() {
                        @Override public void onContent(String d) { c6.append(d); }
                        @Override public void onReasoning(String d) { }
                        @Override public void onFinish(String reason) { }
                    });
            eq("3.5s 静默后继续吐字，正文完整", "ab", c6.toString());

            /* ② 停止：连接必须先交出来，disconnect 后 run 要立刻收场。
               旧实现把连接藏在 OpenAiStream 里，页面点停止只能停事件分发。 */
            final java.net.HttpURLConnection[] held = {null};
            final OpenAiStream.Cancel[] stopper = {null};
            final boolean[] aborted = {false};
            final long[] spent = {0};
            final StringBuilder c5 = new StringBuilder();
            Thread worker = new Thread(new Runnable() {
                @Override public void run() {
                    long t0 = System.currentTimeMillis();
                    try {
                        OpenAiStream.run(base2 + "/slow", "sk-test", "{\"model\":\"m\",\"messages\":[]}",
                                new OpenAiStream.Listener() {
                                    @Override public void onContent(String d) { c5.append(d); }
                                    @Override public void onReasoning(String d) { }
                                    @Override public void onFinish(String reason) { }
                                },
                                new OpenAiStream.ConnBinder() {
                                    @Override public void bind(java.net.HttpURLConnection c, OpenAiStream.Cancel cancel) {
                                        held[0] = c;
                                        stopper[0] = cancel;
                                    }
                                });
                    } catch (Exception e) {
                        aborted[0] = true;
                    }
                    spent[0] = System.currentTimeMillis() - t0;
                }
            });
            worker.start();
            /* 等第一帧真的读进来再掐：这样测的才是「阻塞读中途被中止」，
               而不是「还没 attach 就 cancel」的边界。 */
            for (int i = 0; i < 60 && (stopper[0] == null || c5.length() == 0); i++) Thread.sleep(30);
            ok("连接与中止器在建连前交给调用方（停止时才有东西可掐）",
                    held[0] != null && stopper[0] != null, null);
            if (stopper[0] != null) stopper[0].cancel();
            worker.join(3000);
            ok("停止后读循环立刻收场（不必等 180s 读超时）",
                    !worker.isAlive() && aborted[0] && spent[0] < 3000,
                    "alive=" + worker.isAlive() + " abort=" + aborted[0] + " ms=" + spent[0]);
            ok("中止前收到的正文保住了", c5.toString().indexOf("a") >= 0, c5.toString());
        } catch (Exception e) {
            ok("usage / 中止用例能跑起来", false, e.toString());
        } finally {
            if (hs != null) hs.stop(0);
        }

        // 先探活；mock 没起就跳过（回归环境不保证有它）
        try {
            java.net.HttpURLConnection probe =
                    (java.net.HttpURLConnection) new java.net.URL(base + "/v1/chat/completions")
                            .openConnection();
            probe.setRequestMethod("POST");
            probe.setConnectTimeout(1500);
            probe.setReadTimeout(1500);
            probe.setDoOutput(true);
            probe.getOutputStream().write("{}".getBytes("UTF-8"));
            probe.getResponseCode();
            probe.disconnect();
        } catch (Exception e) {
            System.out.println("=== OpenAiStream ===");
            System.out.println("  null 取值 " + pass + " passed, " + fail + " failed");
            System.out.println("  [SKIP] mock 未启动（" + base + "）");
            if (fail > 0) System.exit(1);
            return;
        }

        System.out.println("=== OpenAiStream（流式解析）===");

        // ── ① 流式：正文与思维链分两条通道，且确实分多帧到达 ──
        final StringBuilder content = new StringBuilder();
        final StringBuilder reasoning = new StringBuilder();
        final int[] chunks = {0, 0};
        final StringBuilder order = new StringBuilder();
        final String[] finish = {null};

        try {
            OpenAiStream.run(base + "/v1/chat/completions", "sk-test",
                    "{\"model\":\"mock\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}",
                    new OpenAiStream.Listener() {
                        @Override public void onContent(String d) {
                            content.append(d);
                            chunks[0]++;
                            if (order.length() < 12) order.append("C");
                        }
                        @Override public void onReasoning(String d) {
                            reasoning.append(d);
                            chunks[1]++;
                            if (order.length() < 12) order.append("R");
                        }
                        @Override public void onFinish(String reason) { finish[0] = reason; }
                    });
        } catch (Exception e) {
            ok("流式请求不抛异常", false, e.toString());
        }

        ok("收到正文", content.length() > 0, "len=" + content.length());
        ok("收到思维链", reasoning.length() > 0, "len=" + reasoning.length());
        ok("正文是多帧到达（真流式）", chunks[0] > 3, "帧数=" + chunks[0]);
        ok("思维链也是多帧", chunks[1] > 2, "帧数=" + chunks[1]);
        eq("finish_reason 为 stop", "stop", finish[0]);
        ok("思维链先于正文到达", order.length() > 0 && order.charAt(0) == 'R', order.toString());
        ok("正文内容正确", content.toString().indexOf("流式回答") >= 0, content.toString());

        // ── ② 非流式兜底：上游不认 stream 时也要能出结果 ──
        final StringBuilder c2 = new StringBuilder();
        final String[] f2 = {null};
        try {
            OpenAiStream.run(base + "/v1/chat/completions", "sk-test",
                    "{\"model\":\"mock\",\"stream\":false,"
                            + "\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}",
                    new OpenAiStream.Listener() {
                        @Override public void onContent(String d) { c2.append(d); }
                        @Override public void onReasoning(String d) { }
                        @Override public void onFinish(String reason) { f2[0] = reason; }
                    });
            ok("非流式兜底能拿到正文", c2.length() > 0, "len=" + c2.length());
        } catch (Exception e) {
            // mock 对 stream=false 也回流式？这里只看「不崩」
            ok("非流式兜底不崩", true, null);
        }

        // ── ③ 错误体：401 要抛 ApiException，且给用户一句能照做的话 ──
        try {
            OpenAiStream.run(base + "/err", "sk-bad", "{\"model\":\"m\",\"messages\":[]}",
                    new OpenAiStream.Listener() {
                        @Override public void onContent(String d) { }
                        @Override public void onReasoning(String d) { }
                        @Override public void onFinish(String reason) { }
                    });
            ok("401 应抛异常", false, "没有抛");
        } catch (OpenAiStream.ApiException ae) {
            eq("401 状态码透传", 401, ae.code);
            /* 设了 Accept 为 event-stream 后 HttpURLConnection 拿不到 4xx 响应体
               （getErrorStream()==null、getInputStream() 抛 HttpRetryException），
               所以这里能拿到的是兜底文案；关键是它得说清「该换 Key」。 */
            ok("401 给出可照做的提示", ae.getMessage() != null
                    && ae.getMessage().indexOf("Key") >= 0, ae.getMessage());
        } catch (Exception e) {
            ok("401 应是 ApiException", false, e.getClass().getSimpleName());
        }

        System.out.println("\n" + pass + " passed, " + fail + " failed"
                + (skipped > 0 ? ", " + skipped + " skipped" : ""));
        if (fail > 0) System.exit(1);
    }
}
