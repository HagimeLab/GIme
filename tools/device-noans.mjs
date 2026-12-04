/**
 * I-04 专项：无答案题库的适配（真机）。
 * 整本没写答案 → 能收进来 → 能作答 → 完成度照涨 → 不判错 → 交卷小结说明未计分。
 * 用法：node tools/device-noans.mjs <ws-url>
 */
import net from "node:net";
import crypto from "node:crypto";

const wsUrl = process.argv[2];
if (!wsUrl) { console.error("用法: node device-noans.mjs ws://127.0.0.1:9333/devtools/page/<id>"); process.exit(2); }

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
async function evalJs(expr) {
  const r = await cdp.call("Runtime.evaluate", {
    expression: `(function(){try{return JSON.stringify((function(){${expr}})())}catch(e){return JSON.stringify({__err:String(e)})}})()`,
    returnByValue: true, awaitPromise: true
  });
  const raw = r.result?.result?.value;
  if (raw == null) return { __err: JSON.stringify(r.result) };
  return JSON.parse(raw);
}
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

let pass = 0; const fails = [];
function ok(name, cond, extra) {
  if (cond) { pass++; console.log("✓ " + name); }
  else { fails.push(name); console.log("✗ " + name + (extra !== undefined ? "：" + extra : "")); }
}

const DOC = [
  "1、下列哪个是容器编排平台？",
  "A、Docker",
  "B、Kubernetes",
  "C、Nginx",
  "2、Kubernetes 里最小的调度单元是 ______。",
  "3、简述镜像与容器的区别。",
  "4、判断题：容器共享宿主机内核。"
].join("\n");

/* 先把题库列表数一遍，导入完要比 */
const before = await evalJs(`return { subs: BANK.subjects.filter(function(s){return s.custom;}).length,
  qs: BANK.subjects.reduce(function(n,s){return n + (s.questions||[]).length;},0) };`);
ok("起始状态可读", !before.__err, JSON.stringify(before));

/* 1. 丢进解析器：整本没答案也得全收 */
const started = await evalJs(`window.__naDoc = ${JSON.stringify(DOC)};
  runImport("无答案演示.md", window.__naDoc); return {ok:1};`);
ok("导入已开始", started.ok === 1, JSON.stringify(started));

/* 2. runImport 分片异步：轮询到预览就绪 */
let stage = null;
for (let i = 0; i < 60; i++) {
  await sleep(150);
  stage = await evalJs(`if (!importPending) return { ready:false };
    var qs = importPending.all || [];
    return { ready:true, all: qs.length, ok: importPending.ok.length,
      types: qs.map(function(q){return q.type;}).join(","),
      noans: qs.filter(function(q){return !q.answer.length;}).length,
      sum: (document.querySelector(".imp-sum")||{}).textContent || "",
      na: document.querySelectorAll(".imp-na").length,
      judgeOpts: (qs.filter(function(q){return q.type==="judge";})[0]||{options:[]}).options.length };`);
  if (stage.ready) break;
}
ok("预览里 4 道题全收（含无答案的 3 道）", stage && stage.ready && stage.all === 4 && stage.ok === 4,
   JSON.stringify(stage));
ok("选择题仍识别为单选，填空/解答没被塞进选项",
   stage && /single/.test(stage.types) && /fill/.test(stage.types) && /short/.test(stage.types) &&
   /judge/.test(stage.types), stage && stage.types);
ok("判断题没写答案也照收，选项补成「正确/错误」",
   stage && stage.judgeOpts === 2, stage && stage.judgeOpts);
ok("预览逐题行标出「无答案」（客观题 2 道；填空/解答算没写参考答案，不算无答案）",
   stage && stage.na === 2, stage && stage.na);
ok("统计行写「可作答、不判分」", stage && stage.sum.indexOf("不判分") >= 0, stage && stage.sum);

/* 3. 确认导入：跟预览页点「导入」走同一条 finishImport 链路 */
const conf = await evalJs(`var nm = "__无答案演示_" + Date.now(); window.__naName = nm;
  var p = importPending; var all = p.all, ok = p.ok;
  importPending = null;
  finishImport(all, ok, nm);
  var s = BANK.subjects[BANK.subjects.length - 1];
  var qs = BANK.questions.filter(function (q) { return q.subject === s.id; });
  return { id: s.id, name: s.name, n: qs.length,
           types: qs.map(function (q) { return q.type; }).join(",") };`);
ok("确认后写进新题库，4 题都在", !!conf.id && conf.n === 4, JSON.stringify(conf));

/* 4. 拿这道库刷：无答案题作答 → 不判错、完成度照涨 */
const sid = conf.id;
const run = await evalJs(`var sid = ${JSON.stringify(sid)};
  var q = BANK.questions.filter(function(x){ return x.subject === sid && !x.answer.length && x.options.length; })[0];
  var d0 = stats(sid).done;
  startSession("practice", sid, "", 0, "");
  var i = S.order.indexOf(q.id); if (i >= 0) S.idx = i;
  render();
  var p0 = prog[q.id] ? (prog[q.id].n || 0) : 0;
  pick(q.options[0][0]);
  act();
  var p = prog[q.id] || {};
  return { qid: q.id, opt: q.options[0][0], before: p0, after: p.n || 0, pk: p.pk,
           last: p.last, done: stats(sid).done, d0: d0, seen: !!(S.seen && S.seen[q.id]),
           wrong: document.body.innerHTML.indexOf("回答错误") >= 0,
           na: document.body.innerHTML.indexOf("题源未标注本题答案") >= 0 };`);
ok("无答案题点一下就往下走，算一次作答", !run.__err && run.after === run.before + 1, JSON.stringify(run));
ok("没被记成答错（last 不是 0）", run.last !== 0, String(run.last));
ok("完成度涨了", run.done > run.d0, run.d0 + "→" + run.done);
ok("页面上没有「回答错误」，说明按未判分处理", run.wrong === false, String(run.wrong));
ok("页面上有「题源未标注本题答案」的提示", run.na === true, String(run.na));

/* 5. 同一道题再进来：上次选的项要回显，别当成新题 */
const again = await evalJs(`var sid = ${JSON.stringify(sid)};
  var q = BANK.questions.filter(function(x){ return x.subject === sid && !x.answer.length && x.options.length; })[0];
  startSession("practice", sid, "", 0, "");
  var i = S.order.indexOf(q.id); if (i >= 0) S.idx = i;
  render();
  var area = document.getElementById("qArea") || document.querySelector(".q-body") || document.body;
  var html = area.innerHTML;
  return { hasQ: i >= 0, picked: (S.picks && S.picks[q.id]) || null,
           marked: /class="[^"]*sel/.test(html), err: html.indexOf("回答错误") >= 0 };`);
ok("上次选的项回填成选中态", again.hasQ && again.picked && again.marked === true, JSON.stringify(again));
ok("回看旧题也不标错", again.err === false, String(again.err));

/* 6. 交卷：小结要说清有几道没计分 */
const exam = await evalJs(`var sid = ${JSON.stringify(sid)};
  try { closeTop(); } catch (e) {}
  paperInit();
  /* 卷子只抽这一本：别的库也勾着的话，15 道题里可能一道无答案的都没抽到 */
  window.__paperKeep = set.paper.subs;
  set.paper.subs = {}; set.paper.subs[sid] = true; set.paper.total = 20;
  startSession("exam", sid, "", 0, "");
  var guard = 0;
  while (S && S.order && S.idx < S.order.length && guard++ < 50) {
    var q = byId[S.order[S.idx]];
    if (!q) break;
    if (isSubjQ(q)) { S.text[q.id] = "随便写点"; act(); }
    else { pick(q.options.length ? q.options[0][0] : "A"); if (!examDone()) act(); }
  }
  var g = document.querySelector("#glass");
  var out = { done: !!(g && g.classList.contains("on")), desc: g ? g.textContent : "",
              scored: S ? S.order.length : 0 };
  set.paper.subs = window.__paperKeep;
  return out;`);
ok("交卷小结弹出来了", exam.done === true, JSON.stringify(exam).slice(0, 160));
ok("小结写明「N 道题题源未标注答案，未计分」",
   String(exam.desc).indexOf("题源未标注答案，未计分") >= 0, String(exam.desc).slice(0, 160));

/* 7. 清理：删掉这次连同历史遗留的演示题库 */
const clean = await evalJs(`var gone = [];
  BANK.subjects.filter(function (x) {
    return x.name.indexOf("无答案演示") === 0 || x.name === "probe";
  }).forEach(function (x) { gone.push(x.name); removeBank(x.id); });
  return { gone: gone, left: BANK.subjects.map(function (x) { return x.name; }) };`);
ok("演示题库已清掉", (clean.left || []).every(function (n) { return n.indexOf("无答案演示") < 0 && n !== "probe"; }),
   JSON.stringify(clean));

console.log("\n通过 " + pass + " 项，失败 " + fails.length + " 项" + (fails.length ? "：" + fails.join(" / ") : ""));
cdp.close();
process.exit(fails.length ? 1 : 0);
