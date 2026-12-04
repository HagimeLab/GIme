/** t80f：只重拍「暂存后的对话栏」——收起键盘，让空输入框和附件条同框。 */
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
          }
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
await evalJs(`closeTop(); try { exitQuiz(); } catch(e){} goTab("bank"); renderAll(); return true;`);
await sleep(600);
const a = await evalJs(`
  try { if (chatBusy && typeof chatStop === "function") chatStop(); } catch(e){}
  chatNewConv(true, true); closeTop();
  var box = document.getElementById("chatText"); box.value = "";
  onExternalFile("Python程序设计试题库.docx", ${JSON.stringify(DOC)});
  externalImportByAgent();
  document.getElementById("chatText").blur();
  try { Android.hideKeyboard && Android.hideKeyboard(); } catch(e){}
  return { input: document.getElementById("chatText").value, msgs: chatMsgs.length, chars: chatFile && chatFile.chars };
`);
console.log("[f] " + JSON.stringify(a));
await sleep(550); shot("03_staged");
cdp.close();
