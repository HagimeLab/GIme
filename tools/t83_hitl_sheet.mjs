/**
 * t83：危险操作确认弹窗（HITL + 询问面板）的真机验收：
 *   预览卡照旧出 → 底部升起「执行这次修改吗？」→ 点执行真的落盘 / 点自己写则一句都不落盘
 * 用法：node tools/t83_hitl_sheet.mjs <ws-url>
 */
import net from "node:net";
import crypto from "node:crypto";
import { execSync } from "node:child_process";

const wsUrl = process.argv[2];
if (!wsUrl) { console.error("用法: node t83_hitl_sheet.mjs <ws-url>"); process.exit(2); }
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

/* 0. 开对话 + 建一个用完就删的临时题库（不动用户原有的两个库） */
const boot = await evalJs(`
  closeTop(); closeTop();
  openChatTab();
  /* 上一轮跑崩留下的同名库先清掉，别在列表里越堆越多 */
  BANK.subjects.slice().forEach(function (s) { if (s.name === "确认弹窗测试库") removeBank(s.id); });
  var r = chatTool("import_bank", { name: "确认弹窗测试库",
    text: "1. 水的化学式是？\\nA. H2O\\nB. CO2\\nC. O2\\nD. NaCl\\n答案：A\\n2. 光速约为？\\nA. 3×10^5 m/s\\nB. 3×10^8 m/s\\nC. 3×10^10 m/s\\nD. 30 m/s\\n答案：B\\n3. 地球是第几颗行星？\\nA. 第一\\nB. 第二\\nC. 第三\\nD. 第四\\n答案：C" });
  return { sid: r.bank.id, n: r.bank.count, chatOn: document.getElementById("chat").classList.contains("on") };
`);
console.log("[T83-0] " + JSON.stringify(boot));
ok("临时题库建好（3 题），对话面板是开着的", !!boot.sid && boot.n === 3 && boot.chatOn === true, JSON.stringify(boot));
if (!boot.sid) { cdp.close(); process.exit(3); }

/* 1. 删题：预览 → 底部弹窗 */
const open1 = await evalJs(`
  var sid = ${JSON.stringify(boot.sid)};
  var q2 = BANK.questions.filter(function (x) { return x.subject === sid; })[1];
  var args = { bank: sid, action: "delete", id: q2.id };
  var pv = chatToolPreview("edit_questions", args);
  chatHitlSeq++;
  var pend = { id: "h" + chatHitlSeq, name: "edit_questions", args: args, preview: pv, signature: "sig-test-1" };
  var m = chatPush({ role: "assistant", text: "这次要改数据，先确认：\\n\\n\\u0060\\u0060\\u0060openui-lang\\n" + chatHitlCard(pend) + "\\n\\u0060\\u0060\\u0060" }, true);
  pend.msgId = m.id;
  chatPendingTool = pend; chatHitlPaused = true;
  chatHitlAskSheet(pend);
  var sh = document.getElementById("sheet3");
  return { on: sh.classList.contains("on"), text: sh.innerText.replace(/\\s+/g, " ").slice(0, 260),
           opts: (chatAskReq && chatAskReq.options) || [], hitlId: chatAskReq && chatAskReq.hitlId,
           pendId: pend.id, q2: q2.stem, count: BANK.questions.filter(function (x) { return x.subject === sid; }).length };
`);
console.log("[T83-1] " + JSON.stringify(open1));
ok("预览卡之后底部升起确认弹窗", open1.on === true && String(open1.text).indexOf("执行这次修改吗") >= 0, open1.text);
ok("弹窗里写着这次要删哪道题", String(open1.text).indexOf("删掉") >= 0 && String(open1.text).indexOf("第 2 题") >= 0, open1.text);
ok("选项是「按预览执行 / 先别执行」+ 自己写",
   (open1.opts || []).join("|") === "按预览执行|先别执行" && String(open1.text).indexOf("自己写一个答案") >= 0,
   open1.opts);
ok("弹窗记着这次变更的 id（卡片与弹窗不会各说各话）", open1.hitlId === open1.pendId, open1.hitlId + "/" + open1.pendId);
await sleep(800); shot("29_hitl_sheet");

/* 2. 点「按预览执行」→ 真的落盘 */
const exec1 = await evalJs(`
  var sid = ${JSON.stringify(boot.sid)};
  document.querySelectorAll("#sheet3 .pick-opt")[0].click();
  await new Promise(function (r) { setTimeout(r, 350); });
  var left = BANK.questions.filter(function (x) { return x.subject === sid; });
  var note = (chatMsgs[chatMsgs.length - 1] || {}).text;
  var others = chatMsgs.filter(function (m) { return m.role === "note"; }).map(function (m) { return m.text; }).slice(-2);
  return { count: left.length, pend: !!chatPendingTool, sheet: document.getElementById("sheet3").classList.contains("on"),
           notes: others, last: note };
`, true);
console.log("[T83-2] " + JSON.stringify(exec1));
ok("点执行后真的删掉了 1 题（3 → 2）", exec1.count === 2, String(exec1.count));
ok("待确认状态清空、弹窗收起", exec1.pend === false && exec1.sheet === false, JSON.stringify(exec1));
ok("对话里留下执行回执", (exec1.notes || []).some((t) => String(t).indexOf("已删除 1 题") >= 0), JSON.stringify(exec1.notes));

/* 3. 改答案：这次「自己写一句」→ 一句都不落盘，话交回模型 */
const open2 = await evalJs(`
  var sid = ${JSON.stringify(boot.sid)};
  var q1 = BANK.questions.filter(function (x) { return x.subject === sid; })[0];
  var args = { bank: sid, items: [{ id: q1.id, answer: ["B"] }] };
  var pv = chatToolPreview("write_answers", args);
  chatHitlSeq++;
  var pend = { id: "h" + chatHitlSeq, name: "write_answers", args: args, preview: pv, signature: "sig-test-2" };
  var m = chatPush({ role: "assistant", text: "这次要改数据，先确认：\\n\\n\\u0060\\u0060\\u0060openui-lang\\n" + chatHitlCard(pend) + "\\n\\u0060\\u0060\\u0060" }, true);
  pend.msgId = m.id;
  chatPendingTool = pend; chatHitlPaused = true;
  window.__sentBack = null;
  window.__origSend = chatSendText;
  chatSendText = function (t) { window.__sentBack = t; return Promise.resolve(); };
  chatHitlAskSheet(pend);
  return { on: document.getElementById("sheet3").classList.contains("on"), oldAnswer: q1.answer.join(""),
           text: document.getElementById("sheet3").innerText.replace(/\\s+/g, " ").slice(0, 200) };
`);
console.log("[T83-3] " + JSON.stringify(open2));
ok("改答案也先弹同一张确认窗（而不是直接落盘）", open2.on === true && open2.oldAnswer === "A", JSON.stringify(open2));
await evalJs(`askWriteOpen(); var ta = document.getElementById("askText"); ta.value = "只改第 1 题，解析别动，答案写 B 就行"; return true;`);
await sleep(500); shot("30_hitl_write");

const exec2 = await evalJs(`
  var sid = ${JSON.stringify(boot.sid)};
  askWriteSend();
  await new Promise(function (r) { setTimeout(r, 350); });
  var q1 = BANK.questions.filter(function (x) { return x.subject === sid; })[0];
  var card = chatMsgs.filter(function (m) { return String(m.text || "").indexOf("待确认变更") >= 0; }).slice(-1)[0];
  var r = { answer: q1 ? q1.answer.join("") : "", pend: !!chatPendingTool,
            sheet: document.getElementById("sheet3").classList.contains("on"),
            card: card ? String(card.text) : "", sent: window.__sentBack };
  chatSendText = window.__origSend;
  return r;
`, true);
console.log("[T83-4] " + JSON.stringify(exec2));
ok("写了改法之后一句都没落盘（答案还是 A）", exec2.answer === "A", exec2.answer);
ok("卡片改写为「没落盘，按你说的改」，不再等按钮", String(exec2.card).indexOf("没落盘") >= 0 && String(exec2.card).indexOf("Button(") < 0, exec2.card);
ok("用户那句话被交回模型，重新准备一次变更",
   !!exec2.sent && String(exec2.sent).indexOf("只改第 1 题") >= 0 && String(exec2.sent).indexOf("不按刚才那个预览执行") >= 0,
   exec2.sent);
ok("待确认清空、弹窗收起", exec2.pend === false && exec2.sheet === false, JSON.stringify({ p: exec2.pend, s: exec2.sheet }));

/* 4. 收尾：删掉临时题库，别留在用户的题库列表里 */
const tidy = await evalJs(`
  var sid = ${JSON.stringify(boot.sid)};
  removeBank(sid);
  return { left: BANK.subjects.length, gone: !subjectOf(sid) };
`);
console.log("[T83-5] " + JSON.stringify(tidy));
ok("临时题库已清掉", tidy.gone === true, JSON.stringify(tidy));

console.log("\n" + "=".repeat(46));
cdp.close();
if (fails.length) { console.log("失败 " + fails.length + " 项"); fails.forEach((f) => console.log("  - " + f)); process.exit(1); }
console.log("通过：" + pass + " 项");
