/**
 * MCP 工具 edit_questions（题库内增/删题）真机专项。
 * 用一份临时题库跑：建库 → 加题 → 删题 → 删到空 → 删库，全程不碰用户自己的题库。
 * 用法：node tools/t79_edit_questions.mjs <ws-url>
 */
import net from "node:net";
import crypto from "node:crypto";

const wsUrl = process.argv[2];
if (!wsUrl) { console.error("用法: node t79_edit_questions.mjs ws://127.0.0.1:9334/devtools/page/<id>"); process.exit(2); }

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

const ONE_Q = ["一、单选题", "1、临时库里的第一题（　）。", "A、甲", "B、乙", "C、丙", "答案：A", "解析：选甲。"].join("\n");

const list = await evalJs(`
  var tl = mcpDispatch({ jsonrpc: "2.0", id: 1, method: "tools/list" }).result.tools;
  var t = null; tl.forEach(function (x) { if (x.name === "edit_questions") t = x; });
  return { names: tl.map(function (x) { return x.name; }),
           has: !!t,
           action: t && t.inputSchema.properties.action.enum,
           required: t && t.inputSchema.required,
           qRequired: t && t.inputSchema.properties.question.required,
           annotations: t && t.annotations };
`);
console.log("[T79] MCP 工具表");
ok("tools/list 里有 edit_questions 且与方案工具同列",
   list.has === true && list.names.length === 11, list.names.join(","));
ok("action 只认 add / delete，bank+action 必填",
   JSON.stringify(list.action) === JSON.stringify(["add", "delete"]) &&
   JSON.stringify(list.required) === JSON.stringify(["bank", "action"]) &&
   JSON.stringify(list.qRequired) === JSON.stringify(["type", "stem"]), JSON.stringify(list).slice(0, 200));
ok("标注成会改题库（非只读、destructive）",
   list.annotations && list.annotations.readOnlyHint === false && list.annotations.destructiveHint === true,
   JSON.stringify(list.annotations));

const base = await evalJs(`
  var b = mcpDispatch({ jsonrpc: "2.0", id: 2, method: "tools/call",
    params: { name: "list_banks", arguments: {} } }).result.structuredContent;
  return { n: b.banks.length, names: b.banks.map(function (x) { return x.name; }) };
`);
console.log("\n[T79] 建一份临时题库");
ok("测试前先记下题库数量", typeof base.n === "number", JSON.stringify(base).slice(0, 160));

const made = await evalJs(`
  var r = mcpDispatch({ jsonrpc: "2.0", id: 3, method: "tools/call",
    params: { name: "import_bank", arguments: { name: "增删测试临时库", text: ${JSON.stringify(ONE_Q)} } } });
  if (r.result && r.result.isError) return { err: r.result.content[0].text };
  var sc = r.result.structuredContent;
  var lq = mcpDispatch({ jsonrpc: "2.0", id: 4, method: "tools/call",
    params: { name: "list_questions", arguments: { bank: sc.bank.id, limit: 100 } } }).result.structuredContent;
  return { sid: sc.bank.id, count: sc.bank.count, listed: lq.questions.length,
           qid: lq.questions[0] && lq.questions[0].id, src: lq.questions[0] && lq.questions[0].source };
`);
ok("临时题库建好，里面有 1 题", !!made.sid && made.count === 1 && made.listed === 1, JSON.stringify(made));
if (!made.sid) { console.log("建库失败，后面的用例无从谈起"); process.exit(1); }

const added = await evalJs(`
  var b = "${made.sid}";
  var dry = mcpDispatch({ jsonrpc: "2.0", id: 5, method: "tools/call",
    params: { name: "edit_questions", arguments: { bank: b, action: "add", dryRun: true,
      question: { type: "single", stem: "大肥鱼新加的题", options: ["甲", "乙", "丙"], answer: ["C"] } } } }).result.structuredContent;
  var before = mcpDispatch({ jsonrpc: "2.0", id: 6, method: "tools/call",
    params: { name: "list_questions", arguments: { bank: b, limit: 100, compact: true } } }).result.structuredContent.ids.length;
  var r = mcpDispatch({ jsonrpc: "2.0", id: 7, method: "tools/call",
    params: { name: "edit_questions", arguments: { bank: b, action: "add",
      question: { type: "single", stem: "大肥鱼新加的题", options: ["甲", "乙", "丙"], answer: ["C"], explain: "新解析" } } } });
  if (r.result.isError) return { err: r.result.content[0].text };
  var sc = r.result.structuredContent;
  var lq = mcpDispatch({ jsonrpc: "2.0", id: 8, method: "tools/call",
    params: { name: "list_questions", arguments: { bank: b, limit: 100 } } }).result.structuredContent;
  var nq = null; lq.questions.forEach(function (q) { if (q.id === sc.added.id) nq = q; });
  return { dryCount: dry.count, dryId: dry.added.id, before: before, sid: b, addRes: sc, bankFile: subjectOf(b).file || "",
           listed: lq.questions.length, num: nq && nq.num, ans: nq && nq.answer,
           stem: nq && nq.stem, source: nq && nq.source };
`);
console.log("\n[T79] 加一道题");
ok("dryRun 只算预览，不提前占 id / 不写库", added.dryCount === 2 && added.dryId === undefined, JSON.stringify(added).slice(0, 140));
ok("加题后题库变 2 题，题目能按 id 查回",
   added.listed === 2 && added.ans && added.ans.join("") === "C", JSON.stringify(added).slice(0, 200));
ok("新题题号接在末尾（2）、题源跟题库文件",
   added.num === 2 && added.source === (added.bankFile || "大肥鱼"),
   JSON.stringify({ num: added.num, src: added.source, file: added.bankFile }));

const dup = await evalJs(`
  var r = mcpDispatch({ jsonrpc: "2.0", id: 9, method: "tools/call",
    params: { name: "edit_questions", arguments: { bank: "${made.sid}", action: "add",
      question: { type: "single", stem: "大肥鱼新加的题", options: ["甲", "乙", "丙"], answer: ["C"] } } } });
  return { err: r.result.isError ? r.result.content[0].text : "" };
`);
ok("同一道题重复添加被拒", String(dup.err).indexOf("已经有这道题") >= 0, dup.err);

const bad = await evalJs(`
  var r = mcpDispatch({ jsonrpc: "2.0", id: 10, method: "tools/call",
    params: { name: "edit_questions", arguments: { bank: "${made.sid}", action: "add",
      question: { type: "single", stem: "没答案的题", options: ["甲", "乙"] } } } });
  return { err: r.result.isError ? r.result.content[0].text : "" };
`);
ok("缺答案的新题不收（不替调用方补）", String(bad.err).indexOf("缺答案") >= 0, bad.err);

const newId = added.addRes && added.addRes.added && added.addRes.added.id;
const del2 = newId ? await evalJs(`
  var b = "${made.sid}";
  var r = mcpDispatch({ jsonrpc: "2.0", id: 13, method: "tools/call",
    params: { name: "edit_questions", arguments: { bank: b, action: "delete", id: ${JSON.stringify(newId)} } } });
  if (r.result.isError) return { err: r.result.content[0].text };
  var sc = r.result.structuredContent;
  var lq = mcpDispatch({ jsonrpc: "2.0", id: 14, method: "tools/call",
    params: { name: "list_questions", arguments: { bank: b, limit: 100 } } }).result.structuredContent;
  return { count: sc.count, listed: lq.questions.length,
           still: lq.questions.some(function (q) { return q.id === ${JSON.stringify(newId)}; }) };
`) : { err: "no added id" };
console.log("\n[T79] 删一道题");
ok("删掉刚加的那题：题库回到 1 题，名单里也没了",
   del2.err === undefined && del2.count === 1 && del2.listed === 1 && del2.still === false,
   JSON.stringify(del2));

const delAll = await evalJs(`
  var b = "${made.sid}";
  var r = mcpDispatch({ jsonrpc: "2.0", id: 15, method: "tools/call",
    params: { name: "edit_questions", arguments: { bank: b, action: "delete", id: ${JSON.stringify(made.qid)} } } });
  if (r.result.isError) return { err: r.result.content[0].text };
  var sc = r.result.structuredContent;
  var lq = mcpDispatch({ jsonrpc: "2.0", id: 16, method: "tools/call",
    params: { name: "list_questions", arguments: { bank: b, limit: 100 } } }).result.structuredContent;
  return { count: sc.count, bankEmpty: sc.bankEmpty, listed: lq.questions.length };
`);
ok("删到最后一题：题库留在列表里但已空（0 题）",
   delAll.err === undefined && delAll.count === 0 && delAll.bankEmpty === true && delAll.listed === 0,
   JSON.stringify(delAll));

const wrong = await evalJs(`
  var r = mcpDispatch({ jsonrpc: "2.0", id: 17, method: "tools/call",
    params: { name: "edit_questions", arguments: { bank: "${made.sid}", action: "delete", id: "no-such-q" } } });
  var r2 = mcpDispatch({ jsonrpc: "2.0", id: 18, method: "tools/call",
    params: { name: "edit_questions", arguments: { bank: "${made.sid}", action: "rename" } } });
  return { del: r.result.isError ? r.result.content[0].text : "",
           act: r2.result.isError ? r2.result.content[0].text : "" };
`);
ok("删不存在的题报错", String(wrong.del).indexOf("不属于该题库") >= 0, wrong.del);
ok("action 只认 add / delete", String(wrong.act).indexOf("只能是 add 或 delete") >= 0, wrong.act);

/* 清理：临时库整个删掉，题库数量回到测试前 */
const clean = await evalJs(`
  removeBank("${made.sid}");
  var b = mcpDispatch({ jsonrpc: "2.0", id: 19, method: "tools/call",
    params: { name: "list_banks", arguments: {} } }).result.structuredContent;
  return { n: b.banks.length, names: b.banks.map(function (x) { return x.name; }),
           gone: !subjectOf("${made.sid}") };
`);
ok("临时库已删掉，题库数量回到测试前",
   clean.gone === true && clean.n === base.n &&
   clean.names.indexOf("增删测试临时库") < 0, JSON.stringify(clean).slice(0, 200));

console.log("\n" + "=".repeat(46));
cdp.close();
if (fails.length) { console.log("失败 " + fails.length + " 项"); fails.forEach(f => console.log("  - " + f)); process.exit(1); }
console.log("通过：" + pass + " 项");

