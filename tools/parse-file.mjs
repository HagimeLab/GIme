/**
 * 桌面自测：拿一份已经抽成文本的稿子，直接跑页面里的解析器，看认成什么样。
 * 用法：node tools/parse-file.mjs <文本文件> [--dump N]
 * 目的不是替代真机，只是改解析规则时能一眼看到题数、题型、答案有没有认上。
 */
import fs from "node:fs";
import vm from "node:vm";
import path from "node:path";

const file = process.argv[2];
if (!file) { console.error("用法: node tools/parse-file.mjs <文本文件> [--dump N]"); process.exit(2); }
const dumpAt = process.argv.indexOf("--dump");
const dumpN = dumpAt > 0 ? Number(process.argv[dumpAt + 1] || 5) : 0;

const src = fs.readFileSync(path.join(process.cwd(), "app/src/main/assets/bank-parse.js"), "utf8");
const sandbox = { console };
sandbox.window = sandbox;
vm.createContext(sandbox);
vm.runInContext(src, sandbox, { filename: "bank-parse.js" });

const text = fs.readFileSync(file, "utf8");
const qs = sandbox.parseBankText(text);
const by = {};
let noAns = 0, noRef = 0;
qs.forEach((q) => {
  by[q.type] = (by[q.type] || 0) + 1;
  if ((q.type === "single" || q.type === "multi" || q.type === "judge") && !q.answer.length) noAns++;
  if ((q.type === "fill" || q.type === "short") && !String(q.ref || "").trim()) noRef++;
});
const rep = qs.report || {};
console.log("题数      " + qs.length);
console.log("题型      " + JSON.stringify(by));
console.log("无答案    " + noAns + "（客观题）");
console.log("无参考    " + noRef + "（填空/解答）");
console.log("去重合并  " + (rep.dup || 0));
console.log("告警      " + ((rep.issues || []).length) + " 条");
(rep.issues || []).slice(0, 6).forEach((x) => console.log("  · 第" + x.line + "行 " + x.kind + "：" + x.text));
console.log("统计      " + JSON.stringify(rep.stats || {}));
if (dumpN) {
  qs.slice(0, dumpN).forEach((q, i) => {
    console.log("--- " + (i + 1) + " [" + q.type + "] 题号" + q.num + " 答案=" + JSON.stringify(q.answer) +
      " 参考答案=" + JSON.stringify(String(q.ref || "").slice(0, 40)));
    console.log("    题干: " + q.stem.slice(0, 80));
    console.log("    选项: " + JSON.stringify(q.options.map((o) => o[0] + "." + o[1].slice(0, 12))));
  });
}
