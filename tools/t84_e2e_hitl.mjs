/**
 * t84：真机端到端——模型自己发起删题 → 预览卡 → 底部确认弹窗 → 点「先别执行」→ 一题都没删。
 * 用法：node tools/t84_e2e_hitl.mjs <ws-url>
 */
import net from "node:net";
import crypto from "node:crypto";
import { execSync } from "node:child_process";

const wsUrl = process.argv[2];
if (!wsUrl) { console.error("用法: node t84_e2e_hitl.mjs <ws-url>"); process.exit(2); }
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
            return new Promise((res) => waiters.set(id, { res }));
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

const boot = await evalJs(`
  closeTop(); closeTop();
  BANK.subjects.slice().forEach(function (s) { if (s.name === "确认弹窗测试库") removeBank(s.id); });
  var r = chatTool("import_bank", { name: "确认弹窗测试库",
    text: "1. 水的化学式是？\\nA. H2O\\nB. CO2\\nC. O2\\nD. NaCl\\n答案：A\\n2. 光速约为？\\nA. 3×10^5 m/s\\nB. 3×10^8 m/s\\nC. 3×10^10 m/s\\nD. 30 m/s\\n答案：B\\n3. 地球是第几颗行星？\\nA. 第一\\nB. 第二\\nC. 第三\\nD. 第四\\n答案：C" });
  chatNewConv(true, true); openChatTab();
  chatSendText("题库里有个叫「确认弹窗测试库」的，把它的第 1 题删掉。直接调 edit_questions 删，不用再问我。");
  return { sid: r.bank.id, n: r.bank.count };
`);
console.log("[T84-0] " + JSON.stringify(boot));
if (!boot.sid) { cdp.close(); process.exit(3); }

/* 等模型发起预览 + 弹窗 */
let up = null;
for (let i = 0; i < 40; i++) {
  await sleep(1500);
  const s = await evalJs(`
    return { ask: !!chatAskReq, hitl: chatAskReq ? chatAskReq.hitlId : "",
             pend: chatPendingTool ? chatPendingTool.name : "",
             sheet: document.getElementById("sheet3").classList.contains("on"),
             busy: chatBusy,
             card: (function () { var m = chatMsgs.filter(function (x) { return String(x.text || "").indexOf("待确认变更") >= 0; }).slice(-1)[0]; return m ? String(m.text).slice(0, 90) : ""; })(),
             last: (chatMsgs[chatMsgs.length - 1] || {}).text };
  `);
  if (s.ask && s.hitl && s.sheet) { up = s; break; }
  if (!s.busy && s.pend) { up = s; break; }
  process.stdout.write(".");
}
console.log("\n[T84-1] " + JSON.stringify(up));
ok("模型自己走了预览，底部弹出确认窗", !!(up && up.ask && up.hitl && up.sheet), JSON.stringify(up));
if (up && up.sheet) { await sleep(900); shot("31_hitl_e2e"); }
if (!up || !up.hitl) { cdp.close(); console.log("模型没有触发预览，端到端未成立"); process.exit(4); }

/* 点「先别执行」 */
const deny = await evalJs(`
  var sid = ${JSON.stringify(boot.sid)};
  document.querySelectorAll("#sheet3 .pick-opt")[1].click();
  await new Promise(function (r) { setTimeout(r, 400); });
  var left = BANK.questions.filter(function (x) { return x.subject === sid; });
  var card = chatMsgs.filter(function (x) { return String(x.text || "").indexOf("待确认变更") >= 0; }).slice(-1)[0];
  return { count: left.length, pend: !!chatPendingTool, sheet: document.getElementById("sheet3").classList.contains("on"),
           card: card ? String(card.text) : "", notes: chatMsgs.filter(function (m) { return m.role === "note"; }).map(function (m) { return m.text; }).slice(-2) };
`, true);
console.log("[T84-2] " + JSON.stringify(deny));
ok("点「先别执行」之后一道题都没删", deny.count === 3, String(deny.count));
ok("变更卡改成静态「已取消，没有落盘」", String(deny.card).indexOf("已取消") >= 0 && String(deny.card).indexOf("Button(") < 0, deny.card);
ok("弹窗与待确认状态一起清空", deny.sheet === false && deny.pend === false, JSON.stringify(deny));
await sleep(400); shot("32_hitl_denied");

const tidy = await evalJs(`
  removeBank(${JSON.stringify(boot.sid)});
  return { gone: !subjectOf(${JSON.stringify(boot.sid)}) };
`);
ok("临时题库已清掉", tidy.gone === true, JSON.stringify(tidy));

console.log("\n" + "=".repeat(46));
cdp.close();
if (fails.length) { console.log("失败 " + fails.length + " 项"); fails.forEach((f) => console.log("  - " + f)); process.exit(1); }
console.log("通过：" + pass + " 项");
