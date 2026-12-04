/**
 * t82：真机端到端——让模型自己调 ask_user，弹窗升起 → 用户点选项 → 这一轮接着跑完。
 * 用法：node tools/t82_e2e_ask.mjs <ws-url>
 */
import net from "node:net";
import crypto from "node:crypto";
import { execSync } from "node:child_process";

const wsUrl = process.argv[2];
if (!wsUrl) { console.error("用法: node t82_e2e_ask.mjs <ws-url>"); process.exit(2); }
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
function shot(n) {
  execSync(`adb shell screencap -p /sdcard/${n}.png`);
  execSync(`adb pull /sdcard/${n}.png build/shots/${n}.png`, { stdio: "ignore" });
  execSync(`adb shell rm /sdcard/${n}.png`);
  console.log("  [shot] " + n);
}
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
            const id = ++seq; send({ id, method, params });
            return new Promise((res, rej) => waiters.set(id, { res, rej }));
          },
          close() { try { sock.destroy(); } catch (e) { } }
        });
      } else {
        let off = 0;
        while (buf.length - off >= 2) {
          const b1 = buf[off + 1];
          let len = b1 & 0x7f, hdr = 2;
          if (len === 126) { if (buf.length - off < 4) break; len = buf.readUInt16BE(off + 2); hdr = 4; }
          else if (len === 127) { if (buf.length - off < 10) break; len = Number(buf.readBigUInt64BE(off + 2)); hdr = 10; }
          if (buf.length - off < hdr + len) break;
          const payload = buf.slice(off + hdr, off + hdr + len);
          off += hdr + len;
          try { const m = JSON.parse(payload.toString("utf8")); if (m.id && waiters.has(m.id)) { waiters.get(m.id).res(m); waiters.delete(m.id); } } catch (e) { }
        }
        buf = buf.slice(off);
      }
    });
    sock.on("error", reject);
  });
}
const cdp = await connect(wsUrl);
await cdp.call("Runtime.enable");
async function evalJs(expr, isAsync) {
  const body = isAsync ? `(async function(){${expr}})()` : `(function(){${expr}})()`;
  const r = await cdp.call("Runtime.evaluate", {
    expression: `(function(){try{return (async()=>JSON.stringify(await (${body})))()}catch(e){return JSON.stringify({__err:String(e&&e.message||e)})}})()`,
    returnByValue: true, awaitPromise: true, userGesture: true
  });
  const raw = r.result?.result?.value;
  return raw == null ? { __err: JSON.stringify(r.result) } : JSON.parse(raw);
}
let pass = 0; const fails = [];
const ok = (n, c, d) => { if (c) { pass++; console.log("  ✓ " + n); } else { fails.push(n + (d ? "：" + d : "")); console.log("  ✗ " + n + (d ? "：" + d : "")); } };

/* 0. 干净一页 + 新对话 */
const boot = await evalJs(`
  closeTop(); exitQuiz && exitQuiz(); goTab("home"); renderAll();
  chatNewConv(true, true); openChatTab();
  var cfg = agentCfg();
  return { cfg: !!cfg, builtin: !!(cfg && cfg.builtin), model: cfg && (cfg.model || "") };
`);
console.log("[T82-0] " + JSON.stringify(boot));
if (!boot.cfg) { console.log("  ! 没配置模型，端到端跑不了"); cdp.close(); process.exit(3); }

/* 1. 让模型主动问一句 */
const kick = await evalJs(`
  chatSendText("我这份 Python 题库里有几道重复题。先用 ask_user 问我一句「重复的题怎么处理」，" +
    "给三个选项：删掉后出现的那道 / 两道都留着 / 先别动我自己看。等我选完，再用一句话说明你按我的选择做了什么。");
  return { status: (chatBusy ? "busy" : "idle") };
`);
console.log("[T82-1] " + JSON.stringify(kick));

/* 2. 等弹窗升起来 */
let popup = null;
for (let i = 0; i < 40; i++) {
  await sleep(1500);
  const s = await evalJs(`
    var sh = document.getElementById("sheet3");
    if (!chatAskReq) return { up: false, run: (chatBusy ? "busy" : "idle"),
      tail: (chatMsgs[chatMsgs.length - 1] || {}).text };
    return { up: sh.classList.contains("on"), q: chatAskReq.question, header: chatAskReq.header,
      opts: chatAskReq.options, title: typeof chatWorkTitleTxt === "undefined" ? "" : "",
      tail: (chatMsgs[chatMsgs.length - 1] || {}).text };
  `);
  if (s.up) { popup = s; break; }
  if (s.run === "idle" && i > 6) { popup = s; break; }
  process.stdout.write(".");
}
console.log("\n[T82-2] " + JSON.stringify(popup));
ok("模型自己调 ask_user，底部弹窗升起", !!(popup && popup.up), JSON.stringify(popup));
if (!popup || !popup.up) { cdp.close(); console.log("模型没调用 ask_user，端到端未成立"); process.exit(4); }
ok("弹窗里是模型给的问题和三个选项", String(popup.q || "").indexOf("重复") >= 0 && (popup.opts || []).length >= 2,
   JSON.stringify(popup));
await sleep(900); shot("22_ask_e2e");

/* 3. 点第一个选项，看这一轮是否继续跑完 */
await evalJs(`askPick(0); return true;`);
let fin = null, prevTail = "";
for (let i = 0; i < 50; i++) {
  await sleep(1500);
  const s = await evalJs(`
    return { run: (chatBusy ? "busy" : "idle"),
             notes: chatMsgs.filter(function (m) { return m.role === "note"; }).map(function (m) { return m.text; }).slice(-2),
             last: (chatMsgs[chatMsgs.length - 1] || {}).text,
             sheet: document.getElementById("sheet3").classList.contains("on") };
  `);
  /* chatBusy 在「输出中断、自动续写」的间隙也会短暂变 false：等尾巴稳定两轮再判定跑完 */
  const tail = String(s.last || "");
  if (s.run === "idle" && i > 3 && tail === prevTail && tail.indexOf("自动续写") < 0) { fin = s; break; }
  prevTail = tail;
  fin = s;
  process.stdout.write("+");
}
console.log("\n[T82-3] " + JSON.stringify(fin));
ok("选中后记一句「你的选择」，弹窗收起", (fin.notes || []).some((t) => String(t).indexOf("你的选择：") >= 0) && fin.sheet === false,
   JSON.stringify(fin));
ok("模型拿到回答后接着把这一轮说完", fin.run === "idle" && String(fin.last || "").length > 8, JSON.stringify(fin));
await sleep(600); shot("23_ask_after");

console.log("\n" + "=".repeat(46));
cdp.close();
if (fails.length) { console.log("失败 " + fails.length + " 项"); fails.forEach((f) => console.log("  - " + f)); process.exit(1); }
console.log("通过：" + pass + " 项");




