/** t80d：干净的「暂存 → 空提示词被拦 → 用户自写提示词」三连拍（先清空输入框，避免上一轮残值）。 */
import net from "node:net";
import crypto from "node:crypto";
import fs from "node:fs";
import { execSync } from "node:child_process";

const wsUrl = process.argv[2];
const DOC = fs.readFileSync("build/tmp/docx.txt", "utf8");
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
async function evalJs(expr) {
  const r = await cdp.call("Runtime.evaluate", {
    expression: `(function(){try{return JSON.stringify((function(){${expr}})())}catch(e){return JSON.stringify({__err:String(e&&e.message||e)})}})()`,
    returnByValue: true, awaitPromise: true, userGesture: true
  });
  const raw = r.result?.result?.value;
  return raw == null ? { __err: JSON.stringify(r.result) } : JSON.parse(raw);
}

const a = await evalJs(`
  try { if (chatBusy && typeof chatStop === "function") chatStop(); } catch(e){}
  chatNewConv(true, true); closeTop();
  var box = document.getElementById("chatText");
  box.value = ""; chatAutoGrow(box);
  onExternalFile("Python程序设计试题库.docx", ${JSON.stringify(DOC)});
  externalImportByAgent();
  return { msgs: chatMsgs.length, before: "empty", input: document.getElementById("chatText").value,
           file: chatFile && { name: chatFile.name, chars: chatFile.chars }, toasts: (window.__toasts||[]).slice(-1) };
`);
console.log("[d-1] 暂存：" + JSON.stringify(a));
await sleep(650); shot("03_staged");

const b = await evalJs(`
  window.__toasts.length = 0;
  var before = chatMsgs.length;
  chatSend();
  return { before: before, after: chatMsgs.length, busy: chatBusy, toasts: (window.__toasts||[]).slice(-1),
           input: document.getElementById("chatText").value };
`);
console.log("[d-2] 空提示词点发送：" + JSON.stringify(b));
await sleep(480); shot("04_empty_blocked");

const c = await evalJs(`
  var box = document.getElementById("chatText");
  box.value = "把这份题库里的题全部认出来存成一个题库；文档里没写答案的题，你自己按 Python 知识点把答案补齐。";
  chatAutoGrow(box); box.blur();
  return { len: box.value.length, msgs: chatMsgs.length };
`);
console.log("[d-3] 用户自写提示词：" + JSON.stringify(c));
await sleep(1000); shot("05_typed_prompt");
cdp.close();
