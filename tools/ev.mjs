/**
 * 通用页面求值：把一段 JS 文件送进真机 WebView 执行，打印返回值。
 * 用法：node tools/ev.mjs <ws-url> <脚本文件.js>
 */
import net from "node:net";
import crypto from "node:crypto";
import fs from "node:fs";

const wsUrl = process.argv[2];
const jsPath = process.argv[3];
if (!wsUrl || !jsPath) {
  console.error("用法: node tools/ev.mjs <ws-url> <脚本文件.js>");
  process.exit(2);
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
          }
        });
      } else {
        let off = 0;
        while (buf.length - off >= 2) {
          const b0 = buf[off], b1 = buf[off + 1];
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

const conn = await connect(wsUrl);
const expr = fs.readFileSync(jsPath, "utf8");
const r = await conn.call("Runtime.evaluate", {
  expression: expr, returnByValue: true, awaitPromise: true, userGesture: true
});
if (r.result && r.result.exceptionDetails) {
  console.log("EXCEPTION:", JSON.stringify(r.result.exceptionDetails).slice(0, 4000));
} else {
}
const out = r.result && r.result.result ? r.result.result.value : r.result;
console.log(JSON.stringify(out, null, 1));
process.exit(0);
