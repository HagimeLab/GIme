/**
 * 外部导入（微信「用其他应用打开」→ 交给大肥鱼）专项：
 * 契约——正文只挂到对话栏暂存，一条消息都不替用户发；输入框留空、光标就位；
 * 提示词空着点发送不出去。用法：node tools/t78_stage_import.mjs <ws-url>
 */
import net from "node:net";
import crypto from "node:crypto";

const wsUrl = process.argv[2];
if (!wsUrl) { console.error("用法: node t78_stage_import.mjs ws://127.0.0.1:9333/devtools/page/<id>"); process.exit(2); }

function connect(url) {
  return new Promise((resolve, reject) => {
    const u = new URL(url);
    const key = crypto.randomBytes(16).toString("base64");
    const sock = net.connect(Number(u.port), u.hostname, () => {
      sock.write(`GET ${u.pathname} HTTP/1.1\r\nHost: ${u.host}\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n` +
        `Sec-WebSocket-Key: ${key}\r\nSec-WebSocket-Version: 13\r\n\r\n`);
    });
    let buf = Buffer.alloc(0), upgraded = false, seq = 0;
    const waiters = new Map();
    function send(obj) {
      const data = Buffer.from(JSON.stringify(obj));
      const mask = crypto.randomBytes(4);
      let header;
      if (data.length < 126) header = Buffer.from([0x81, 0x80 | data.length]);
      else if (data.length < 65536) { header = Buffer.alloc(4); header[0] = 0x81; header[1] = 0x80 | 126; header.writeUInt16BE(data.length, 2); }
      else { header = Buffer.alloc(10); header[0] = 0x81; header[1] = 0x80 | 127; header.writeBigUInt64BE(BigInt(data.length), 2); }
      const masked = Buffer.from(data);
      for (let i = 0; i < masked.length; i++) masked[i] ^= mask[i % 4];
      sock.write(Buffer.concat([header, mask, masked]));
    }
    sock.on("data", (chunk) => {
      buf = Buffer.concat([buf, chunk]);
      if (!upgraded) {
        const idx = buf.indexOf("\r\n\r\n");
        if (idx < 0) return;
        if (!/101/.test(buf.slice(0, idx).toString())) { reject(new Error("握手失败")); return; }
        buf = buf.slice(idx + 4); upgraded = true;
        resolve({
          call(method, params) {
            const id = ++seq;
            return new Promise((res) => { waiters.set(id, res); send({ id, method, params: params || {} }); });
          },
          close() { try { sock.destroy(); } catch {} }
        });
      }
      while (buf.length >= 2) {
        const op = buf[0] & 0x0f;
        let len = buf[1] & 0x7f, off = 2;
        if (len === 126) { if (buf.length < 4) return; len = buf.readUInt16BE(2); off = 4; }
        else if (len === 127) { if (buf.length < 10) return; len = Number(buf.readBigUInt64BE(2)); off = 10; }
        if (buf.length < off + len) return;
        const payload = buf.slice(off, off + len);
        buf = buf.slice(off + len);
        if (op === 1) { let m; try { m = JSON.parse(payload.toString("utf8")); } catch { continue; } const w = waiters.get(m.id); if (w) { waiters.delete(m.id); w(m); } }
        else if (op === 8) { sock.destroy(); return; }
      }
    });
    sock.on("error", reject);
  });
}

const cdp = await connect(wsUrl);
await cdp.call("Runtime.enable");
async function evalJs(expr) {
  const r = await cdp.call("Runtime.evaluate", {
    expression: `(function(){try{return JSON.stringify((function(){${expr}})())}catch(e){return JSON.stringify({__err:String(e)})}})()`,
    returnByValue: true, awaitPromise: true
  });
  const raw = r.result?.result?.value;
  if (raw == null) return { __err: JSON.stringify(r.result) };
  return JSON.parse(raw);
}

let pass = 0; const fails = [];
const ok = (n, c, d) => { if (c) { pass++; console.log("  ✓ " + n); } else { fails.push(n + (d ? "：" + d : "")); console.log("  ✗ " + n + (d ? "：" + d : "")); } };

const TXT = [
  "一、单选题",
  "1、下列属于计算机网络拓扑结构的是（　）。",
  "A、星型",
  "B、树型",
  "C、总线型",
  "D、以上都是",
  "答案：D",
  "解析：三种都是常见拓扑。",
  "",
  "2、OSI 参考模型共有几层（　）。",
  "A、5 层",
  "B、6 层",
  "C、7 层",
  "D、8 层",
  "答案：C",
].join("\n");

/* 走真实入口：onExternalFile → 二选一浮窗 → 点「交给大肥鱼」 */
const stage = await evalJs(`
  var base = chatMsgs.length;
  chatFileClear();
  window.onExternalFile("外部题库.md", ${JSON.stringify(TXT)});
  var sheetText = document.getElementById("sheet3").textContent;
  var sheetOn = document.getElementById("sheet3").classList.contains("on");
  externalImportByAgent();
  return {
    base: base,
    sheetOn: sheetOn,
    sheetSaysStage: sheetText.indexOf("暂存") >= 0 && sheetText.indexOf("不会替你发送") >= 0,
    stagedName: chatFile && chatFile.name,
    stagedChars: chatFile && chatFile.chars,
    textLen: ${JSON.stringify(TXT)}.length,
    chatOpen: openLayers.some(function (l) { return l.id === "chat"; }),
    msgsDelta: chatMsgs.length - base,
    inputValue: String(document.getElementById("chatText").value || ""),
    chipHidden: !!document.getElementById("chatFileChip").hidden,
    chipText: document.getElementById("chatFileChip").textContent.slice(0, 60),
    focused: document.activeElement === document.getElementById("chatText"),
    busy: !!chatBusy,
    sheetClosed: !document.getElementById("sheet3").classList.contains("on")
  };
`);
console.log("[T78] 外部导入 → 交给大肥鱼：只暂存，不发送");
console.log(JSON.stringify(stage, null, 1).slice(0, 700));
ok("先弹出二选一，文案写明「暂存、不替你发送」", stage.sheetOn === true && stage.sheetSaysStage === true);
ok("正文挂进对话栏（附件条看得见）", stage.stagedName === "外部题库.md" && stage.stagedChars === stage.textLen && stage.chipHidden === false, JSON.stringify({ n: stage.stagedName, c: stage.stagedChars, t: stage.textLen }));
ok("大肥鱼面板打开、二选一浮窗已收", stage.chatOpen === true && stage.sheetClosed === true);
ok("一条消息都没替用户发（chatMsgs 没新增）", stage.msgsDelta === 0, "delta=" + stage.msgsDelta);
ok("输入框是空的（没有预填任何提示词）", stage.inputValue === "", JSON.stringify(stage.inputValue.slice(0, 40)));
ok("光标已在输入框里（手机上键盘跟着起来）", stage.focused === true);
ok("没有进入 busy（没在跑请求）", stage.busy === false);

/* 提示词空着点发送：不许把暂存的正文顶出去 */
const sendGuard = await evalJs(`
  var base = chatMsgs.length, busyBefore = !!chatBusy;
  chatSend();
  return { delta: chatMsgs.length - base, busy: !!chatBusy, busyBefore: busyBefore,
           file: chatFile && chatFile.name, text: String(document.getElementById("chatText").value || "") };
`);
console.log("\n[T78] 空提示词点发送");
ok("没写提示词点发送：一条都没发出去，正文还挂在输入区",
   sendGuard.delta === 0 && sendGuard.file === "外部题库.md" && sendGuard.busy === false,
   JSON.stringify(sendGuard));

/* 写上提示词后：正文还在，meta 里带着全文（发送会带上附件，不额外造提示词） */
const withPrompt = await evalJs(`
  document.getElementById("chatText").value = "按导入格式把题全部认出来";
  chatAutoGrow(document.getElementById("chatText"));
  var meta = chatFileMeta();
  return { file: chatFile && chatFile.name, metaHasText: meta.indexOf("下列属于计算机网络拓扑结构") >= 0,
           metaLen: meta.length };
`);
console.log("\n[T78] 用户自己写提示词之后");
ok("正文仍挂在对话栏，随发送带上（没有替用户造的提示词）",
   withPrompt.file === "外部题库.md" && withPrompt.metaHasText === true, JSON.stringify(withPrompt));

/* 收尾：还原成进入前的样子，别把测试用的题库留在用户手机上 */
const cleanup = await evalJs(`
  document.getElementById("chatText").value = "";
  chatAutoGrow(document.getElementById("chatText"));
  chatFileClear();
  var ch = document.getElementById("chat");
  if (openLayers.indexOf(ch) >= 0) closeLayer(ch);
  return { file: chatFile, input: String(document.getElementById("chatText").value || ""),
           open: openLayers.indexOf(ch) >= 0 };
`);
ok("测试现场已清理（不留假附件、不留草稿、面板收回）",
   cleanup.file === null && cleanup.input === "" && cleanup.open === false, JSON.stringify(cleanup));

console.log("\n" + "=".repeat(46));
cdp.close();
if (fails.length) { console.log("失败 " + fails.length + " 项"); fails.forEach(f => console.log("  - " + f)); process.exit(1); }
console.log("通过：" + pass + " 项");
