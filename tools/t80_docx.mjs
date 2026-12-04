/**
 * t80：用真实 docx（Python程序设计试题库）在 App 上做模拟验收，每一步截图。
 * 流程：外部打开文件 → 只暂存到对话栏 → 空提示词发不出去 → 用户自己写提示词 →
 *      本地直接导入（看缺答案丢多少）→ 题库页 → 答题页 →
 *      模拟大肥鱼 edit_questions 加题（答案由大肥鱼写）→ 批准 → 写参考答案 → 删题 → 批准
 * 用法：node tools/t80_docx.mjs <ws-url>
 */
import net from "node:net";
import crypto from "node:crypto";
import fs from "node:fs";
import { execSync } from "node:child_process";

const wsUrl = process.argv[2];
if (!wsUrl) { console.error("用法: node t80_docx.mjs <ws-url>"); process.exit(2); }

const DOC = fs.readFileSync("build/tmp/docx.txt", "utf8");
const DOC_NAME = "Python程序设计试题库.docx";
const SHOT_DIR = "build/shots";
fs.mkdirSync(SHOT_DIR, { recursive: true });

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
function shot(name) {
  const dev = `/sdcard/${name}.png`;
  execSync(`adb shell screencap -p ${dev}`);
  execSync(`adb pull ${dev} ${SHOT_DIR}/${name}.png`, { stdio: "ignore" });
  execSync(`adb shell rm ${dev}`);
  console.log("  [shot] " + SHOT_DIR + "/" + name + ".png");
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
            const id = ++seq;
            send({ id, method, params });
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
          try {
            const msg = JSON.parse(payload.toString("utf8"));
            if (msg.id && waiters.has(msg.id)) { waiters.get(msg.id).res(msg); waiters.delete(msg.id); }
          } catch (e) { }
        }
        buf = buf.slice(off);
      }
    });
    sock.on("error", reject);
  });
}

const cdp = await connect(wsUrl);
await cdp.call("Runtime.enable");
async function evalJs(expr) {
  const r = await cdp.call("Runtime.evaluate", {
    expression: `(function(){try{return JSON.stringify((function(){${expr}})())}catch(e){return JSON.stringify({__err:String(e&&e.message||e)})}})()`,
    returnByValue: true, awaitPromise: true, userGesture: true
  });
  const raw = r.result?.result?.value;
  if (raw == null) return { __err: JSON.stringify(r.result) };
  return JSON.parse(raw);
}

let pass = 0; const fails = [];
const ok = (n, c, d) => {
  if (c) { pass++; console.log("  ✓ " + n); }
  else { fails.push(n + (d ? "：" + d : "")); console.log("  ✗ " + n + (d ? "：" + d : "")); }
};

/* 记录 toast 文案，用来断言「暂存 / 拦发送」的提示真的弹了 */
await evalJs(`
  if (!window.__toasts) { window.__toasts = []; var _t = toast;
    window.toast = function (m) { try { window.__toasts.push(String(m)); } catch (e) {} ; return _t.apply(null, arguments); }; }
  return true;
`);

/* ---------- 0. 回到题库页 ---------- */
const base = await evalJs(`
  closeTop(); goTab("bank"); renderAll();
  window.__toasts.length = 0;
  var b = mcpDispatch({ jsonrpc: "2.0", id: 1, method: "tools/call", params: { name: "list_banks", arguments: {} } }).result.structuredContent;
  window.__baseBanks = b.banks.length;
  return { banks: b.banks.length, names: b.banks.map(function (x) { return x.name; }),
           chatMsgs: chatMsgs.length, userMsgs: chatMsgs.filter(function (m) { return m.role === "user"; }).length };
`);
console.log("[T80-0] 起始状态：" + JSON.stringify(base).slice(0, 200));
await sleep(500); shot("01_home");

/* ---------- 1. 外部打开这份 docx → 二选一 ---------- */
const choice = await evalJs(`
  onExternalFile(${JSON.stringify(DOC_NAME)}, ${JSON.stringify(DOC)});
  var sh = document.getElementById("sheet3");
  return { on: sh.classList.contains("on"), text: sh.innerText.replace(/\\s+/g, " ").slice(0, 400),
           direct: !!sh.querySelector('[onclick="externalImportDirect()"]'),
           agent: !!sh.querySelector('[onclick="externalImportByAgent()"]'),
           chars: extFile.text.length };
`);
console.log("[T80-1] 外部打开：" + JSON.stringify(choice).slice(0, 300));
ok("外部打开弹出「怎么导入这份题库」二选一", choice.on === true && choice.direct && choice.agent);
ok("正文就是这份 docx 的全文（17805 字）", choice.chars === 17805, String(choice.chars));
await sleep(450); shot("02_external_choice");

/* ---------- 2. 交给大肥鱼：只暂存，不发 ---------- */
const staged = await evalJs(`
  externalImportByAgent();
  return { chatFile: chatFile ? { name: chatFile.name, chars: chatFile.chars, segs: chatFile.segs } : null,
           input: (document.getElementById("chatText") || {}).value || "",
           userMsgs: chatMsgs.filter(function (m) { return m.role === "user"; }).length,
           msgs: chatMsgs.length,
           chatOn: document.getElementById("chat").classList.contains("on"),
           toasts: window.__toasts.slice() };
`);
console.log("[T80-2] 暂存结果：" + JSON.stringify(staged).slice(0, 400));
ok("附件已挂到对话栏（文件名、17805 字、分段数）",
   !!staged.chatFile && staged.chatFile.name === DOC_NAME && staged.chatFile.chars === 17805,
   JSON.stringify(staged.chatFile));
ok("对话面板被打开", staged.chatOn === true);
ok("输入框一个字都没预填", staged.input === "", JSON.stringify(staged.input));
ok("没替用户发任何消息（user 消息数不变）", staged.userMsgs === base.userMsgs,
   base.userMsgs + " → " + staged.userMsgs);
ok("提示「已暂存到对话栏」", staged.toasts.some(function (m) { return m.indexOf("暂存到对话栏") >= 0; }),
   JSON.stringify(staged.toasts));
await sleep(500); shot("03_staged");

/* ---------- 3. 空提示词点发送 → 拦下 ---------- */
const blocked = await evalJs(`
  window.__toasts.length = 0;
  var before = chatMsgs.filter(function (m) { return m.role === "user"; }).length;
  chatSend();
  return { before: before,
           after: chatMsgs.filter(function (m) { return m.role === "user"; }).length,
           toasts: window.__toasts.slice(), busy: chatBusy };
`);
console.log("[T80-3] 空提示词发送：" + JSON.stringify(blocked));
ok("只挂附件不写字，点发送被拦下，消息没出去",
   blocked.after === blocked.before && blocked.busy === false,
   JSON.stringify(blocked));
ok("提示「先在输入框写一句…再点发送」",
   blocked.toasts.some(function (m) { return m.indexOf("先") >= 0 && m.indexOf("发送") >= 0; }),
   JSON.stringify(blocked.toasts));
await sleep(450); shot("04_empty_blocked");

/* ---------- 4. 用户自己写提示词 ---------- */
const typed = await evalJs(`
  var box = document.getElementById("chatText");
  box.value = "把这份题库里的题全部认出来存成一个题库；文档里没写答案的题，你自己按 Python 知识点把答案补齐。";
  chatAutoGrow(box);
  return { text: box.value, len: box.value.length };
`);
console.log("[T80-4] 用户自写提示词：" + JSON.stringify(typed).slice(0, 200));
ok("提示词是用户自己写的（不是系统预置文案）", typed.len > 20, String(typed.len));
await sleep(450); shot("05_typed_prompt");

/* ---------- 5. 本地「直接导入」这条路：看这份 docx 能收多少 ---------- */
const imp = await evalJs(`
  closeTop();
  runImport(${JSON.stringify(DOC_NAME)}, ${JSON.stringify(DOC)});
  return true;
`);
await sleep(2500);
const impRes = await evalJs(`
  var sh = document.getElementById("sheet3");
  var txt = (sh.innerText || "").replace(/\\s+/g, " ");
  var legend = (sh.querySelector(".legend") || {}).innerText || "";
  var subj = null;
  BANK.subjects.forEach(function (s) { if (s.file === ${JSON.stringify(DOC_NAME)}) subj = s; });
  return { on: sh.classList.contains("on"), txt: txt.slice(0, 300), legend: legend,
           sid: subj && subj.id, count: subj && subj.count, name: subj && subj.name,
           total: BANK.subjects.length };
`);
console.log("[T80-5] 本地导入结果：" + JSON.stringify(impRes).slice(0, 500));
ok("本地解析跑完了，出了结果页", impRes.on === true && !!impRes.legend, impRes.txt);
ok("这份 docx 本地只收得下少数题（答案在文末，对不上号）", impRes.count < 60, String(impRes.count));
await sleep(400); shot("06_import_report");

/* ---------- 6. 题库页：看这个题库 ---------- */
const bankView = await evalJs(`
  goTab("bank"); renderAll();
  if (${JSON.stringify(impRes.sid)}) bankToggle(${JSON.stringify(impRes.sid)});
  var card = document.querySelector('#bdeck .bcard[data-sid="' + ${JSON.stringify(impRes.sid)} + '"]');
  return { sid: ${JSON.stringify(impRes.sid)}, opened: !!card && card.classList.contains("open"),
           head: card ? card.innerText.replace(/\\s+/g, " ").slice(0, 160) : "" };
`);
console.log("[T80-6] 题库卡：" + JSON.stringify(bankView).slice(0, 240));
await sleep(600); shot("07_bank_card");

/* ---------- 7. 进入答题页 ---------- */
const quiz = await evalJs(`
  startSession("practice", ${JSON.stringify(impRes.sid)}, "", "bank");
  var qp = document.getElementById("quiz");
  return { open: qp.classList.contains("on"), n: S && S.order ? S.order.length : 0,
           cur: (function(){ try { return { id: q().id, stem: String(q().stem).slice(0, 60), type: q().type }; } catch(e){ return null; } })() };
`);
console.log("[T80-7] 答题页：" + JSON.stringify(quiz).slice(0, 240));
await sleep(700); shot("08_quiz_page");

/* ---------- HITL 模拟：等价于大肥鱼返回一次 tool_call ---------- */
async function simHitl(name, args) {
  return await evalJs(`
    var name = ${JSON.stringify(name)}, args = ${JSON.stringify(args)};
    var gate = agentGate(name, args, {});
    var pv = chatToolPreview(name, args);
    if (chatPendingTool) chatHitlSettle(chatPendingTool, "已被新的变更取代");
    chatHitlSeq++;
    var pend = { id: "h" + chatHitlSeq, name: name, args: args, preview: pv, signature: gate.signature };
    var hm = chatPush({ role: "assistant", text: "这次要改数据，先确认：\\n\\n\\\`\\\`\\\`openui-lang\\n" + chatHitlCard(pend) + "\\n\\\`\\\`\\\`" }, true);
    pend.msgId = hm.id;
    chatHitlPaused = true; chatPendingTool = pend;
    chatSave(); chatRender();
    openChatTab();
    return { gate: gate.action, id: pend.id, text: chatHitlText(name, pv) };
  `);
}

/* ---------- 8. 加一道题（答案是文档里没给的，由大肥鱼写） ---------- */
const addArgs = {
  bank: impRes.sid,
  action: "add",
  question: {
    type: "single",
    stem: "Python 中表示整数的内置类型是（　）。",
    options: ["int", "float", "str", "bool"],
    answer: ["A"],
    explain: "int 是整数类型；float 浮点、str 字符串、bool 布尔（int 的子类）。"
  }
};
const addPv = await simHitl("edit_questions", addArgs);
console.log("[T80-8] 加题确认卡：" + JSON.stringify(addPv));
ok("待确认卡文案说清楚「往哪个题库加什么题」",
   addPv.gate === "preview" && addPv.text.indexOf("加一道题") >= 0 && addPv.text.indexOf("int") >= 0,
   JSON.stringify(addPv));
await sleep(600); shot("09_hitl_add");

const addOk = await evalJs(`
  var before = subjectOf(${JSON.stringify(impRes.sid)}).count;
  chatHitlAction("ok:" + chatPendingTool.id);
  var after = subjectOf(${JSON.stringify(impRes.sid)}).count;
  var last = chatMsgs[chatMsgs.length - 1];
  return { before: before, after: after, note: (last && last.text || "").slice(0, 120),
           pending: !!chatPendingTool };
`);
console.log("[T80-9] 批准加题：" + JSON.stringify(addOk));
ok("批准后题库题量 +1", addOk.after === addOk.before + 1, JSON.stringify(addOk));
ok("对话里给出回执「已添加 1 题」", addOk.note.indexOf("已添加") >= 0, addOk.note);
await sleep(500); shot("10_added");

/* 回到题库页看题量 */
const bankAfter = await evalJs(`
  closeTop(); goTab("bank"); renderAll(); bankToggle(${JSON.stringify(impRes.sid)});
  var card = document.querySelector('#bdeck .bcard[data-sid="' + ${JSON.stringify(impRes.sid)} + '"]');
  return { head: card ? card.innerText.replace(/\\s+/g, " ").slice(0, 160) : "", count: subjectOf(${JSON.stringify(impRes.sid)}).count };
`);
console.log("[T80-10] 加题后题库卡：" + JSON.stringify(bankAfter).slice(0, 200));
await sleep(600); shot("11_bank_after_add");

/* ---------- 9. 给缺答案的题写参考答案 ---------- */
const firstQ = await evalJs(`
  var qs = BANK.questions.filter(function (q) { return q.subject === ${JSON.stringify(impRes.sid)}; });
  var q0 = qs.filter(function (q) { return isSubjective(q.type); })[0];
  return q0 ? { id: q0.id, num: q0.num, stem: String(q0.stem).slice(0, 60), ref: q0.ref } : null;
`);
console.log("[T80-11] 找一道缺答案的主观题：" + JSON.stringify(firstQ).slice(0, 200));
ok("这份 docx 里确有「没答案」的题（本地导入后参考答案是空的）", !!firstQ && !String(firstQ.ref || "").trim());

const refArgs = {
  bank: impRes.sid,
  items: [{ id: firstQ.id, ref: "第 1 题参考写法：s = input(\"请输入：\")\nprint(s)\n（其余变量按题意填写，结果正确即可给分。）" }]
};
const refPv = await simHitl("write_explanations", refArgs);
console.log("[T80-12] 写参考答案确认卡：" + JSON.stringify(refPv));
ok("写参考答案也走确认卡", refPv.gate === "preview" && refPv.text.indexOf("参考答案") >= 0, JSON.stringify(refPv));
await sleep(600); shot("12_hitl_ref");

const refOk = await evalJs(`
  chatHitlAction("ok:" + chatPendingTool.id);
  var q0 = byId[${JSON.stringify(firstQ.id)}];
  var last = chatMsgs[chatMsgs.length - 1];
  return { ref: String(q0.ref || "").slice(0, 60), note: (last && last.text || "").slice(0, 100) };
`);
console.log("[T80-13] 批准写参考答案：" + JSON.stringify(refOk));
ok("参考答案写进题里了（大肥鱼补的）", refOk.ref.indexOf("第 1 题参考写法") >= 0, refOk.ref);
await sleep(400); shot("13_ref_written");

/* 答题页上看这道题已有参考答案 */
const quizRef = await evalJs(`
  closeTop(); startSession("practice", ${JSON.stringify(impRes.sid)}, "", "bank");
  var qp = document.getElementById("quiz");
  return { open: qp.classList.contains("on"), n: S.order.length };
`);
await sleep(600); shot("14_quiz_ref");

/* ---------- 10. 删一道题 ---------- */
const delArgs = { bank: impRes.sid, action: "delete", id: firstQ.id };
const delPv = await simHitl("edit_questions", delArgs);
console.log("[T80-14] 删题确认卡：" + JSON.stringify(delPv));
ok("删题的确认卡写明「删掉第 N 题」并与做题记录一起清",
   delPv.gate === "preview" && delPv.text.indexOf("删掉第") >= 0 && delPv.text.indexOf("做题记录") >= 0,
   JSON.stringify(delPv));
await sleep(600); shot("15_hitl_delete");

const delOk = await evalJs(`
  var before = subjectOf(${JSON.stringify(impRes.sid)}).count;
  chatHitlAction("ok:" + chatPendingTool.id);
  var after = subjectOf(${JSON.stringify(impRes.sid)}).count;
  var last = chatMsgs[chatMsgs.length - 1];
  return { before: before, after: after, note: (last && last.text || "").slice(0, 120),
           gone: !byId[${JSON.stringify(firstQ.id)}],
           reg: (JSON.parse(Android.loadBanks() || "[]") || []).filter(function (x) { return x.id === ${JSON.stringify(impRes.sid)}; })[0] };
`);
console.log("[T80-15] 批准删题：" + JSON.stringify(delOk));
ok("删完题库题量 -1，题目从内存里消失", delOk.after === delOk.before - 1 && delOk.gone === true, JSON.stringify(delOk));
ok("磁盘上的题库注册表题量同步 -1", delOk.reg && delOk.reg.count === delOk.after, JSON.stringify(delOk.reg));
await sleep(450); shot("16_deleted");

/* ---------- 收尾：回到题库页 ---------- */
await evalJs(`closeTop(); goTab("bank"); renderAll(); bankToggle(${JSON.stringify(impRes.sid)}); return true;`);
await sleep(600); shot("17_bank_after_delete");

const finalState = await evalJs(`
  var b = mcpDispatch({ jsonrpc: "2.0", id: 9, method: "tools/call", params: { name: "list_banks", arguments: {} } }).result.structuredContent;
  return { banks: b.banks.length, base: window.__baseBanks,
           mine: b.banks.filter(function (x) { return x.id === ${JSON.stringify(impRes.sid)}; })[0] };
`);
console.log("[T80-16] 收尾：" + JSON.stringify(finalState));

console.log("\n" + "=".repeat(46));
cdp.close();
if (fails.length) { console.log("失败 " + fails.length + " 项"); fails.forEach((f) => console.log("  - " + f)); process.exit(1); }
console.log("通过：" + pass + " 项");
