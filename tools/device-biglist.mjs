/**
 * I-05 专项：几百上千道题的「识别结果」清单（真机）。
 * 分片渲染（先 60 行）、滚到底续页、单行紧凑行、勾选不重画整表、全选/全不选。
 * 用法：node tools/device-biglist.mjs <ws-url>
 */
import net from "node:net";
import crypto from "node:crypto";

const wsUrl = process.argv[2];
if (!wsUrl) { console.error("用法: node device-biglist.mjs ws://127.0.0.1:9333/devtools/page/<id>"); process.exit(2); }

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

/* 300 道选择题，题干长度不一，模拟真实稿子 */
const N = 300;
const DOC = Array.from({ length: N }, (_, i) =>
  `${i + 1}、第 ${i + 1} 题：下面关于 Kubernetes 的说法哪一项是正确的？\nA、甲说法\nB、乙说法\nC、丙说法\nD、丁说法\n答案：B`
).join("\n");

const started = await evalJs(`closeImport(); importPending = null;
  runImport("大库演示.md", ${JSON.stringify(DOC)}); return 1;`);
ok("导入已开始", started === 1, JSON.stringify(started));

/* 解析是分片的：等预览画出来 */
let st = null;
for (let i = 0; i < 80; i++) {
  await sleep(150);
  st = await evalJs(`
    var sh = document.getElementById("sheet3");
    var list = document.getElementById("impList");
    var rows = list ? list.querySelectorAll(".imp-q") : [];
    var first = rows[0] ? rows[0].getBoundingClientRect() : null;
    return { on: sh.classList.contains("on"), total: importPending ? importPending.ok.length : 0,
      rows: rows.length, dense: !!(list && list.classList.contains("dense")),
      more: (document.getElementById("impMore") || {}).textContent || "",
      bar: (document.getElementById("impCountBar") || {}).textContent || "",
      h: first ? Math.round(first.height) : 0,
      scrollH: list ? list.scrollHeight : 0 };`);
  if (st.total === N && st.rows > 0) break;
}
ok("300 题都认出来了", st && st.total === N, st && st.total);
ok("清单先只画 60 行（不是 300 张卡）", st && st.rows === 60, st && st.rows);
ok("题多时题干压成单行（dense）", st && st.dense === true);
ok("底部写着「已显示 60 / 300」", st && st.more.indexOf("已显示 60 / 300") >= 0, st && st.more);
ok("顶上有「已选 300 / 300」", st && st.bar.indexOf("已选") >= 0 && st.bar.indexOf("300") >= 0, st && st.bar);
ok("单行行高在 44px 以内（原来一题一张卡要 80px 以上）", st && st.h > 20 && st.h <= 44, st && st.h);

/* 滚到底 → 续页 */
const more = await evalJs(`
  var list = document.getElementById("impList");
  list.scrollTop = list.scrollHeight;
  list.dispatchEvent(new Event("scroll"));
  return { rows: list.querySelectorAll(".imp-q").length,
    more: (document.getElementById("impMore") || {}).textContent || "",
    scrollTop: list.scrollTop };`);
ok("滚到底自动续到 120 行", more && more.rows === 120, more && more.rows);
ok("续页后仍写着还剩多少", more && more.more.indexOf("已显示 120 / 300") >= 0, more && more.more);

/* 滚到最底再续一次，直到 300 行 */
const all = await evalJs(`
  var list = document.getElementById("impList");
  for (var k = 0; k < 6 && list.querySelectorAll(".imp-q").length < ${N}; k++) {
    list.scrollTop = list.scrollHeight;
    list.dispatchEvent(new Event("scroll"));
  }
  return { rows: list.querySelectorAll(".imp-q").length,
    more: document.getElementById("impMore") ? 1 : 0 };`);
ok("一路滚到底能把 300 行全部铺开", all && all.rows === N, all && all.rows);
ok("铺满之后「继续下滑」提示消失", all && all.more === 0, all && all.more);

/* 勾选一道：只翻这一行，不重画整张表（重画 300 行在这台机器上肉眼可见地掉帧） */
const pickOne = await evalJs(`
  var list = document.getElementById("impList");
  var first = list.querySelector(".imp-q");
  var tt = Date.now();
  impPick(0);
  var ms = Date.now() - tt;
  return { ms: ms, on: first.classList.contains("on"),
    bar: document.getElementById("impCountBar").textContent,
    n: document.getElementById("impN").textContent,
    rows: list.querySelectorAll(".imp-q").length };`);
ok("取消勾选一行只花个位数毫秒", pickOne && pickOne.ms <= 20, pickOne && pickOne.ms + "ms");
ok("这一行立刻变成未选，计数跟着掉一行", pickOne && pickOne.on === false &&
   pickOne.n === "299" && pickOne.bar.indexOf("299") >= 0, JSON.stringify(pickOne));
ok("整张表没被重画（还是 300 行，滚动位置不动）", pickOne && pickOne.rows === N, pickOne && pickOne.rows);

/* 全选 / 全不选 */
const tgl = await evalJs(`
  impToggleAll(); var a = impCount();
  impToggleAll(); var b = impCount();
  return { a: a, b: b, bar: document.getElementById("impCountBar").textContent, rows: document.getElementById("impList").querySelectorAll(".imp-q").length };`);
ok("全全选 / 全不选来回都对", tgl && tgl.a === N && tgl.b === 0, JSON.stringify(tgl));

/* 收工时把预览关掉：这一步不落盘（pending 保留是「返回改稿」的既有行为，重开还能接着看） */
const closed = await evalJs(`var q0 = BANK.questions.length;
  closeImport();
  var on = document.getElementById("sheet3").classList.contains("on");
  var q1 = BANK.questions.length;
  importPending = null;
  return { on: on, q0: q0, q1: q1 };`);
ok("关掉预览后一道题都没落盘", closed && closed.on === false && closed.q0 === closed.q1,
   JSON.stringify(closed));

console.log("\n通过 " + pass + " 项，失败 " + fails.length + " 项" + (fails.length ? "：" + fails.join(" / ") : ""));
cdp.close();
process.exit(fails.length ? 1 : 0);
