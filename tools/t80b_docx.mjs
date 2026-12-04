/**
 * t80b：接着 t80 往下跑——大肥鱼按文档建库（答案自己写）→ 题库/答题页 →
 *        edit_questions 加题 / 写参考答案 / 删题，每步走真实 HITL 卡并截图。
 * 用法：node tools/t80b_docx.mjs <ws-url>
 */
import net from "node:net";
import crypto from "node:crypto";
import fs from "node:fs";
import { execSync } from "node:child_process";

const wsUrl = process.argv[2];
if (!wsUrl) { console.error("用法: node t80b_docx.mjs <ws-url>"); process.exit(2); }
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
const ok = (n, c, d) => { if (c) { pass++; console.log("  ✓ " + n); } else { fails.push(n + (d ? "：" + d : "")); console.log("  ✗ " + n + (d ? "：" + d : "")); } };

/* 大肥鱼按文档整理的题库正文：单选 6 题（答案它自己判）、程序填空 3 题（第 9 题故意留空等后面补）、
   函数题 2 题（参考答案它自己写）。题号连续，符合 GIme 的导入口径。 */
const BANK_TEXT = [
  "1. Python 中表示整数的内置类型是（　）。",
  "A、int", "B、float", "C、str", "D、bool",
  "答案：A",
  "解析：int 是整数类型；float 浮点、str 字符串、bool 布尔（int 的子类）。",
  "2. 表达式 type(3.0) 的结果是（　）。",
  "A、int", "B、float", "C、str", "D、double",
  "答案：B",
  "解析：3.0 是浮点字面量，type 返回 float。",
  "3. 下列变量名合法的是（　）。",
  "A、2a", "B、a-b", "C、_abc", "D、class",
  "答案：C",
  "解析：变量名不能以数字开头、不能含减号、不能是关键字；下划线开头合法。",
  "4. Python 中单行注释使用的符号是（　）。",
  "A、//", "B、#", "C、/* */", "D、--",
  "答案：B",
  "解析：# 之后到行尾都是注释；// 是整除运算。",
  "5. 语句 print(\"a\", 1) 的输出是（　）。",
  "A、a1", "B、a 1", "C、a,1", "D、报错",
  "答案：B",
  "解析：print 默认 sep 是一个空格。",
  "6. 表达式 3 // 2 的值是（　）。",
  "A、1.5", "B、1", "C、2", "D、0",
  "答案：B",
  "解析：// 是整除，向下取整。",
  "7. 求 1 到 100 的和。",
  "s = 0",
  "for i in range(1, 101):",
  "    ____",
  "print(s)",
  "参考答案：s += i",
  "8. 输出 1 到 20 之间的偶数（步长填空）。",
  "for i in range(2, 21, ____):",
  "    print(i)",
  "参考答案：2",
  "9. 判断年份是否为闰年。",
  "y = int(input())",
  "if (y % 4 == 0 and y % 100 != 0) ____ y % 400 == 0:",
  "    print(\"闰年\")",
  "10. 编写函数，求 n 的阶乘（n 为非负整数）。",
  "参考答案：def fact(n): return 1 if n <= 1 else n * fact(n - 1)",
  "11. 编写函数，返回列表元素的总和与平均值（结果用元组返回）。",
  "参考答案：def sum_avg(lst): return (sum(lst), sum(lst) / len(lst))"
].join("\n");

/* ---------- 0. 清掉本地导入留下的空库，回到题库页 ---------- */
const pre = await evalJs(`
  closeTop();
  if (subjectOf("import_mwxkv4mj")) { removeBank("import_mwxkv4mj"); renderAll(); }
  goTab("bank"); renderAll();
  var b = mcpDispatch({ jsonrpc: "2.0", id: 1, method: "tools/call", params: { name: "list_banks", arguments: {} } }).result.structuredContent;
  window.__toasts = [];
  return { banks: b.banks.length, names: b.banks.map(function (x) { return x.name; }) };
`);
console.log("[T80b-0] 清场：" + JSON.stringify(pre));

/* ---------- 1. 大肥鱼建库（模拟它调用 import_bank，题与答案都是它自己整理的） ---------- */
const made = await evalJs(`
  window.__toasts = [];
  var r = mcpDispatch({ jsonrpc: "2.0", id: 2, method: "tools/call",
    params: { name: "import_bank", arguments: { name: "Python程序设计试题库（大肥鱼补答案）", text: ${JSON.stringify(BANK_TEXT)} } } });
  if (r.result && r.result.isError) return { err: r.result.content[0].text };
  var sc = r.result.structuredContent;
  renderAll();
  return { id: sc.bank.id, count: sc.bank.count, report: sc.report,
           toasts: window.__toasts.slice() };
`);
console.log("[T80b-1] 大肥鱼建库：" + JSON.stringify(made).slice(0, 400));
ok("建出题库且收了 11 题", !!made.id && made.count === 11, JSON.stringify(made).slice(0, 200));
ok("题库页即时刷新并提示导入了多少题",
   (made.toasts || []).some((m) => m.indexOf("agent 导入了") >= 0), JSON.stringify(made.toasts));
await sleep(450); shot("07_bank_imported");

const card = await evalJs(`
  goTab("bank"); renderAll(); bankToggle(${JSON.stringify(made.id)});
  var c = document.querySelector('#bdeck .bcard[data-sid="' + ${JSON.stringify(made.id)} + '"]');
  return { open: !!c && c.classList.contains("open"), head: c ? c.innerText.replace(/\\s+/g, " ").slice(0, 180) : "" };
`);
console.log("[T80b-2] 题库卡：" + JSON.stringify(card).slice(0, 260));
await sleep(600); shot("08_bank_card");

/* ---------- 2. 进题库答题 ---------- */
const quiz = await evalJs(`
  startSession("practice", ${JSON.stringify(made.id)}, "", "bank");
  var qp = document.getElementById("quiz");
  var q0 = null; try { q0 = { n: q().num, type: q().type, stem: String(q().stem).slice(0, 60), opts: (q().options || []).length }; } catch(e) {}
  return { open: qp.classList.contains("on"), n: S ? S.order.length : 0, q0: q0 };
`);
console.log("[T80b-3] 答题页：" + JSON.stringify(quiz).slice(0, 240));
ok("答题页打开，题量 11、第一题是单选", quiz.open === true && quiz.n === 11 && quiz.q0 && quiz.q0.type === "single",
   JSON.stringify(quiz).slice(0, 200));
await sleep(700); shot("09_quiz_page");

/* ---------- 模拟大肥鱼返回一次 tool_call（走真实 agentGate → 确认卡 → 批准后才落盘） ---------- */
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
    chatSave(); chatRender(); openChatTab();
    return { gate: gate.action, id: pend.id, text: chatHitlText(name, pv) };
  `);
}

/* ---------- 3. 加一道题（文档里有、但答案文档没给的单选题，答案大肥鱼写） ---------- */
const addArgs = {
  bank: made.id, action: "add",
  question: {
    type: "single",
    stem: "下列属于浮点数的是（　）。",
    options: ["5", "\"5\"", "5.0", "True"],
    answer: ["C"],
    explain: "5 是 int，\"5\" 是 str，5.0 才是 float，True 是 bool。"
  }
};
const addPv = await simHitl("edit_questions", addArgs);
console.log("[T80b-4] 加题确认卡：" + JSON.stringify(addPv));
ok("加题先出「待确认变更」卡，写明往哪个题库加什么题",
   addPv.gate === "preview" && addPv.text.indexOf("加一道题") >= 0 && addPv.text.indexOf("浮点数") >= 0,
   JSON.stringify(addPv));
await sleep(600); shot("10_hitl_add");

const addOk = await evalJs(`
  var before = subjectOf(${JSON.stringify(made.id)}).count;
  chatHitlAction("ok:" + chatPendingTool.id);
  var after = subjectOf(${JSON.stringify(made.id)}).count;
  var last = chatMsgs[chatMsgs.length - 1];
  return { before: before, after: after, note: (last && last.text || "").slice(0, 120), pending: !!chatPendingTool };
`);
console.log("[T80b-5] 批准加题：" + JSON.stringify(addOk));
ok("批准后题库 11 → 12 题", addOk.before === 11 && addOk.after === 12, JSON.stringify(addOk));
ok("对话回执「已添加 1 题…现在共 12 题」", addOk.note.indexOf("已添加") >= 0 && addOk.note.indexOf("12") >= 0, addOk.note);
await sleep(500); shot("11_added_note");

const afterAddBank = await evalJs(`
  closeTop(); goTab("bank"); renderAll(); bankToggle(${JSON.stringify(made.id)});
  var c = document.querySelector('#bdeck .bcard[data-sid="' + ${JSON.stringify(made.id)} + '"]');
  return { head: c ? c.innerText.replace(/\\s+/g, " ").slice(0, 140) : "", count: subjectOf(${JSON.stringify(made.id)}).count };
`);
console.log("[T80b-6] 加题后题库卡：" + JSON.stringify(afterAddBank).slice(0, 200));
await sleep(600); shot("12_bank_after_add");

/* ---------- 4. 给「文档里没答案」的那道程序填空补参考答案 ---------- */
const needRef = await evalJs(`
  var qs = BANK.questions.filter(function (q) { return q.subject === ${JSON.stringify(made.id)}; });
  var q9 = qs.filter(function (q) { return q.num === 9; })[0];
  return q9 ? { id: q9.id, num: q9.num, type: q9.type, ref: q9.ref, stem: String(q9.stem).slice(0, 80) } : null;
`);
console.log("[T80b-7] 第 9 题（没答案的那道）：" + JSON.stringify(needRef).slice(0, 200));
ok("这道题收进来了但参考答案是空的", !!needRef && !String(needRef.ref || "").trim(), JSON.stringify(needRef));

const refArgs = { bank: made.id, items: [{ id: needRef.id, ref: "or" }] };
const refPv = await simHitl("write_explanations", refArgs);
console.log("[T80b-8] 补参考答案确认卡：" + JSON.stringify(refPv));
ok("补参考答案也走确认卡", refPv.gate === "preview" && refPv.text.indexOf("参考答案") >= 0, JSON.stringify(refPv));
await sleep(600); shot("13_hitl_ref");

const refOk = await evalJs(`
  chatHitlAction("ok:" + chatPendingTool.id);
  var q9 = byId[${JSON.stringify(needRef.id)}];
  var last = chatMsgs[chatMsgs.length - 1];
  return { ref: String(q9.ref || ""), note: (last && last.text || "").slice(0, 100) };
`);
console.log("[T80b-9] 批准补答案：" + JSON.stringify(refOk));
ok("参考答案写进题里", refOk.ref.indexOf("or") >= 0, refOk.ref);
await sleep(450); shot("14_ref_note");

const openRef = await evalJs(`
  closeTop();
  openQuestion(${JSON.stringify(needRef.id)});
  return { on: document.getElementById("quiz").classList.contains("on") };
`);
console.log("[T80b-10] 打开第 9 题：" + JSON.stringify(openRef));
await sleep(650); shot("15_quiz_with_ref");

/* ---------- 5. 删一道题（刚加的那道） ---------- */
const addedId = await evalJs(`
  var qs = BANK.questions.filter(function (q) { return q.subject === ${JSON.stringify(made.id)}; });
  var q12 = qs.filter(function (q) { return q.num === 12; })[0];
  return q12 ? { id: q12.id, num: q12.num, stem: String(q12.stem).slice(0, 40) } : null;
`);
console.log("[T80b-11] 刚加的那道题：" + JSON.stringify(addedId));
const delPv = await simHitl("edit_questions", { bank: made.id, action: "delete", id: addedId.id });
console.log("[T80b-12] 删题确认卡：" + JSON.stringify(delPv));
ok("删题确认卡写明删第几题、连做题记录一起清",
   delPv.gate === "preview" && delPv.text.indexOf("删掉第 12 题") >= 0 && delPv.text.indexOf("做题记录") >= 0,
   JSON.stringify(delPv));
await sleep(600); shot("16_hitl_delete");

const delOk = await evalJs(`
  closeTop();
  startSession("practice", ${JSON.stringify(made.id)}, "", "bank");
  var before = subjectOf(${JSON.stringify(made.id)}).count;
  chatHitlAction("ok:" + chatPendingTool.id);
  var after = subjectOf(${JSON.stringify(made.id)}).count;
  var last = chatMsgs[chatMsgs.length - 1];
  var reg = (JSON.parse(Android.loadBanks() || "[]") || []).filter(function (x) { return x.id === ${JSON.stringify(made.id)}; })[0];
  return { before: before, after: after, gone: !byId[${JSON.stringify(addedId.id)}],
           note: (last && last.text || "").slice(0, 120), regCount: reg && reg.count,
           quizN: S ? S.order.length : 0 };
`);
console.log("[T80b-13] 批准删题：" + JSON.stringify(delOk));
ok("删完 12 → 11 题，题目从内存消失", delOk.before === 12 && delOk.after === 11 && delOk.gone === true, JSON.stringify(delOk));
ok("题库注册表的题量同步成 11", delOk.regCount === 11, String(delOk.regCount));
ok("正在做的会话跟着摘掉那题（11 题）", delOk.quizN === 11, String(delOk.quizN));
await sleep(500); shot("17_deleted_note");

const finalBank = await evalJs(`
  goTab("bank"); renderAll(); bankToggle(${JSON.stringify(made.id)});
  var c = document.querySelector('#bdeck .bcard[data-sid="' + ${JSON.stringify(made.id)} + '"]');
  var b = mcpDispatch({ jsonrpc: "2.0", id: 9, method: "tools/call", params: { name: "list_banks", arguments: {} } }).result.structuredContent;
  return { head: c ? c.innerText.replace(/\\s+/g, " ").slice(0, 140) : "", banks: b.banks.length };
`);
console.log("[T80b-14] 收尾题库卡：" + JSON.stringify(finalBank).slice(0, 200));
await sleep(600); shot("18_bank_after_delete");

console.log("\n" + "=".repeat(46));
cdp.close();
if (fails.length) { console.log("失败 " + fails.length + " 项"); fails.forEach((f) => console.log("  - " + f)); process.exit(1); }
console.log("通过：" + pass + " 项");
