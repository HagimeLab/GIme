/**
 * t81：ask_user 询问弹窗的真机验收：
 *   弹窗升起 → 选项齐全、最后一项是「自己写一个答案」→ 点选项/写字/关掉 三种收口 → MCP 侧拒绝
 * 用法：node tools/t81_ask_user.mjs <ws-url>
 */
import net from "node:net";
import crypto from "node:crypto";
import fs from "node:fs";
import { execSync } from "node:child_process";

const wsUrl = process.argv[2];
if (!wsUrl) { console.error("用法: node t81_ask_user.mjs <ws-url>"); process.exit(2); }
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

/* 1. 工具表里有 ask_user */
const list = await evalJs(`
  var tl = mcpDispatch({ jsonrpc: "2.0", id: 1, method: "tools/list" }).result.tools;
  var t = null; tl.forEach(function (x) { if (x.name === "ask_user") t = x; });
  return { n: tl.length, names: tl.map(function (x) { return x.name; }),
           has: !!t, required: t && t.inputSchema.required,
           optMin: t && t.inputSchema.properties.options && t.inputSchema.properties.options.minItems,
           ro: t && t.annotations.readOnlyHint, de: t && t.annotations.destructiveHint };
`);
console.log("[T81-1] " + JSON.stringify(list));
ok("tools/list 里有 ask_user，合计 12 个", list.has === true && list.n === 12, String(list.n));
ok("只要 question 必填，options 是非空数组", JSON.stringify(list.required) === '["question"]' && list.optMin === 1,
   JSON.stringify(list));
ok("ask_user 只读、不 destructive", list.ro === true && list.de === false);

/* 2. 弹窗长什么样：问题 + 选项 + 自己写 */
const opened = await evalJs(`
  closeTop(); goTab("bank"); renderAll(); openChatTab();
  window.__askPromise = chatAskSheet({ question: "这份题库里有两道重复题，你想怎么处理？",
    options: ["删掉后出现的那道", "两道都留着", "先别动，我自己看"] });
  var sh = document.getElementById("sheet3");
  return { on: sh.classList.contains("on"), text: sh.innerText.replace(/\\s+/g, " ").slice(0, 300),
           items: sh.querySelectorAll(".pick-opt").length,
           hasCustom: sh.innerText.indexOf("自己写一个答案") >= 0 };
`);
console.log("[T81-2] " + JSON.stringify(opened));
ok("底部弹窗升起，问题与三个选项都在", opened.on === true && opened.text.indexOf("两道重复题") >= 0, opened.text);
ok("选项 3 个 + 最后一项「自己写一个答案」", opened.items === 4 && opened.hasCustom === true, JSON.stringify(opened));
await sleep(650); shot("20_ask_sheet");

/* 3. 点一个现成选项 */
const picked = await evalJs(`
  window.askPick(1);
  var res = await window.__askPromise;
  return { res: res, sheetOn: document.getElementById("sheet3").classList.contains("on"),
           note: (chatMsgs[chatMsgs.length - 1] || {}).text };
`, true);
console.log("[T81-3] " + JSON.stringify(picked));
ok("点选项后 promise 带回那一项，弹窗收起",
   picked.res && picked.res.answer === "两道都留着" && picked.res.custom === false && picked.sheetOn === false,
   JSON.stringify(picked));
ok("对话里记一句「你的选择：…」", String(picked.note || "").indexOf("你的选择：两道都留着") >= 0, picked.note);

/* 4. 自己写：展开输入框 */
const writeOpen = await evalJs(`
  window.__askPromise2 = chatAskSheet({ question: "新题库叫什么名字？", options: [] });
  askWriteOpen();
  return { boxShown: (document.getElementById("askWrite") || {}).style.display,
           hasArea: !!document.getElementById("askText"),
           items: document.getElementById("sheet3").querySelectorAll(".pick-opt").length };
`);
console.log("[T81-4] " + JSON.stringify(writeOpen));
ok("没给选项时就只剩「自己写」，且输入框能展开",
   writeOpen.hasArea === true && writeOpen.boxShown === "block" && writeOpen.items === 1,
   JSON.stringify(writeOpen));
await evalJs(`
  var ta = document.getElementById("askText"); ta.value = "Python 基础（第 1 班）"; return true;
`);
await sleep(350); shot("21_ask_write");
const wrote = await evalJs(`
  window.askWriteSend();
  var res = await window.__askPromise2;
  return { res: res, note: (chatMsgs[chatMsgs.length - 1] || {}).text };
`, true);
console.log("[T81-5] " + JSON.stringify(wrote));
ok("自己写的回答带回给模型，标 custom", wrote.res && wrote.res.answer === "Python 基础（第 1 班）" && wrote.res.custom === true,
   JSON.stringify(wrote));

/* 5. 空着点「用这句话回答」不给过 */
const empty = await evalJs(`
  window.__askPromise3 = chatAskSheet({ question: "要不要继续？", options: ["继续"] });
  askWriteOpen();
  var tEl = document.getElementById("toast");
  tEl.classList.remove("on"); tEl.textContent = "";
  askWriteSend();
  return { toastOn: tEl.classList.contains("on"), toast: tEl.textContent, still: !!chatAskReq };
`);
ok("一个字没写就点「用这句话回答」：提示且不关窗",
   empty.toastOn === true && String(empty.toast).indexOf("先写一句") >= 0 && empty.still === true,
   JSON.stringify(empty));
await evalJs(`askPick(0); await window.__askPromise3; return true;`, true);

/* 6. 直接关掉弹窗 = 跳过 */
const skip = await evalJs(`
  window.__askPromise4 = chatAskSheet({ question: "还要再刷一遍错题吗？", options: ["要", "不要"] });
  closeTop();
  var sh = document.getElementById("sheet3");
  var res = await window.__askPromise4;
  return { res: res, sheetOn: sh.classList.contains("on"),
           note: (chatMsgs[chatMsgs.length - 1] || {}).text };
`, true);
console.log("[T81-6] " + JSON.stringify(skip));
ok("关掉弹窗按「跳过」收口，模型能拿到明确结果继续",
   skip.res && skip.res.cancelled === true && skip.sheetOn === false, JSON.stringify(skip));

/* 7. 别的路径不能偷偷执行 */
const guard = await evalJs(`
  var mcp = mcpDispatch({ jsonrpc: "2.0", id: 9, method: "tools/call",
    params: { name: "ask_user", arguments: { question: "x" } } });
  var viaTool = "";
  try { chatTool("ask_user", { question: "x" }); } catch (e) { viaTool = e.message; }
  return { mcpErr: mcp.result && mcp.result.isError ? mcp.result.content[0].text : "",
           viaTool: viaTool };
`);
console.log("[T81-7] " + JSON.stringify(guard));
ok("MCP 侧调 ask_user 直接报错（那边没有界面）",
   String(guard.mcpErr).indexOf("只能在大肥鱼的对话里用") >= 0, guard.mcpErr);
ok("chatTool 直调也不执行", String(guard.viaTool).indexOf("弹窗") >= 0, guard.viaTool);

/* 8. 挂着弹窗时按「停止」：这一轮也要收口 */
const stopped = await evalJs(`
  window.__askPromise5 = chatAskSheet({ question: "先停一下？", options: ["好"] });
  chatBusy = true;            /* 真实场景里点停止时这一轮正在跑 */
  chatStop();
  chatBusy = false;
  var res = await window.__askPromise5;
  return { res: res, ask: chatAskReq ? 1 : 0,
           sheet: document.getElementById("sheet3").classList.contains("on") };
`, true);
console.log("[T81-8] " + JSON.stringify(stopped));
ok("挂着弹窗时按「停止」：按取消收口、弹窗收起、不留悬挂的 promise",
   stopped.res && stopped.res.cancelled === true && stopped.ask === 0 && stopped.sheet === false,
   JSON.stringify(stopped));

console.log("\n" + "=".repeat(46));
cdp.close();if (fails.length) { console.log("失败 " + fails.length + " 项"); fails.forEach((f) => console.log("  - " + f)); process.exit(1); }
console.log("通过：" + pass + " 项");
