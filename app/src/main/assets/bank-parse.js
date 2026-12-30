/* ================= 题库正文解析器 =================
   从 app-admin.js 里整块搬出来：识别规则、报告、去重判据只有这一份实现。
   index.html 先加载本文件再加载 app-admin.js；app-admin 保留同名转发，
   老的调用点（parseBankText / qKey / stemDice …）一个都不用改。
   这一层不碰 DOM、不碰存储，桌面上能直接用 Node 跑。 */
/* ================= 导入题库：正文 → 题目 ================= */
/* 题号四个族：第N题 / 行首数字 / 括号号 / Q 前缀。
   「第N题」没有歧义，从中间截一份也认；其余三族靠「连续 + 前瞻」挡误判——
   题干里以数字开头的行（「19 个节点中……」）不能当新题。 */
var NUM_RE = /^\s*(\d{1,4})\s*[、.．)）]\s*([\s\S]*)$/;
var NUM_PAREN_RE = /^\s*[（(]\s*(\d{1,4})\s*[)）]\s*([\s\S]*)$/;
var NUM_BRACKET_RE = /^\s*[【\[]\s*(\d{1,4})\s*[】\]]\s*([\s\S]*)$/;
var NUM_Q_RE = /^\s*[Qq]\s*[.．、:]?\s*(\d{1,4})\s*[.．、:：]?\s*([\s\S]*)$/;
/* 「第1题」式标题：题号夹在「第 … 题」中间，行首式的「1、」认不了它。 */
var QHEAD_RE = /^\s*第\s*(\d{1,4})\s*[题題]\s*[:：、.．]?\s*([\s\S]*)$/;
/* 带标签的行：「题目：」「题干：」「选项：」。标签是排版记号，不该留在题干里 */
var QLABEL_RE = /^\s*(?:题目|题干|内容|选项)\s*[:：]\s*([\s\S]*)$/;
function unlabel(s) {
  var m = QLABEL_RE.exec(s);
  return nz(m ? m[1] : s);
}
/* 选项：字母族为主；序号族 ①…⑦ 先映射成 A–G 再走同一套拆分（答案那边复用同一张表）。
   分隔符放宽到全角点与冒号——PDF 抽出来的「A．」「A：」两种都见过。 */
var QOPT_RE = /^\s*([A-G])\s*[、.．)）:：]\s*([\s\S]*)$/;
var QOPT_LOOSE_RE = /^\s*([A-G])\s+(\S[\s\S]*)$/;
var ORD = "①②③④⑤⑥⑦⑧⑨⑩";
var ORD2LET = {};
for (var _oi = 0; _oi < ORD.length; _oi++) ORD2LET[ORD.charAt(_oi)] = "ABCDEFG".charAt(_oi);
/* 答案标签必须带冒号、空格或【】外壳。原来是全篇 search，
   「答案是哪一项？」这种题干会被当场截断——现在只认整行。 */
var QANS_RE = /^\s*(?:(?:【|\[)\s*(?:正确|标准|参考)?\s*答\s*案\s*(?:】|\])\s*|(?:正确|标准|参考)?\s*答\s*案\s*[:：]\s*|(?:正确|标准|参考)?\s*答\s*案\s+)([\s\S]*)$/;
/* 主观题常写「参考答案：」，必须排在 QANS_RE 前面判断，
   否则「答案：」会在「参考答案：」里先命中，把「参考」两个字留在题干里 */
var QREF_RE = /^\s*(?:(?:【|\[)\s*参\s*考\s*答\s*案\s*(?:】|\])\s*|参\s*考\s*答\s*案\s*[:：]\s*|参\s*考\s*答\s*案\s+)([\s\S]*)$/;
/* 解析标签和答案标签一样必须整行出现（行首允许「答案」前缀，兼容「答案解析：」）：
   题干句子里冒出「解析：」这种字样不会再被当成解析行截断题干。 */
var QEXPL_RE = /^\s*(?:答\s*案\s*)?解\s*析\s*[:：]\s*([\s\S]*)$/;
/* 题型标记：（多选题）（填空题）（解答题）这类，方括号圆括号都认 */
var QKIND_RE = /[（(【]\s*(单选题|多选题|判断题|填空题|解答题|简答题|问答题|填空|简答|问答|单选|多选|判断)\s*题?\s*[)）】]/;
/* 题干最前面的「判断题：」「单选：」同样算题型标签 */
var QKIND_HEAD_RE = /^\s*(单选题|多选题|判断题|填空题|解答题|简答题|问答题|填空|简答|问答|单选|多选|判断)\s*题?\s*[：:]\s*/;
var QKIND_MAP = {
  "单选题": "single", "单选": "single",
  "多选题": "multi", "多选": "multi",
  "判断题": "judge", "判断": "judge",
  "填空题": "fill", "填空": "fill",
  "解答题": "short", "简答题": "short", "问答题": "short", "简答": "short", "问答": "short"
};
/* 填空题的作答位：连续下划线，或一对空括号。
   下划线两侧如果是标识符字符（__name__ / __init__），那是代码里的双下划线，不是作答位。 */
var BLANK_RE = /(?<![A-Za-z0-9_])_{2,}(?![A-Za-z0-9_])|＿{2,}|[（(]\s*[)）]/;
function kindOf(stem) {
  var m = QKIND_RE.exec(stem);
  if (m) return QKIND_MAP[m[1]] || "";
  /* 「判断题：……」这种写在题干最前面的题型标签，同样是题型信号。
     无答案题库里它是唯一的线索：不认这个，判断题会被当成解答题收进去。 */
  var h = QKIND_HEAD_RE.exec(stem);
  return h ? (QKIND_MAP[h[1]] || "") : "";
}
var LET = "ABCDEFG";
var OPT_INLINE_RE = [];
for (var _i = 0; _i < 7; _i++) {
  /* 分隔符后面那一档空格必须吃掉：西文写法是「A. \du  B. dr」，点号后面带空格。
     少了这个 \s*，(?=\S) 会卡在空格上，一行四个选项就只拆出一个。
     带点号的允许停在行末：PDF 会把「… C.」和选项正文断在两行，行末那个
     「C.」仍是选项标记，正文从下一行接着写。空格分隔的写法不允许，
     否则正文里行末的「选项 C」会被当成空选项。 */
  OPT_INLINE_RE.push(new RegExp("(?:^|(?<=\\s))" + LET.charAt(_i)
    + "(?:\\s*[.、．)）]\\s*(?=\\S|$)|\\s+(?=\\S))"));
}

/* 章节 / 小节标题：不并进题干，记作 unit。
   题库页的章节筛选（P2）和「按章刷题」都从这列取，先只存字段不画 UI。 */
var UNIT_CH_RE = /^\s*第\s*[一二三四五六七八九十百零〇0-9]+\s*[章节篇部]/;
var UNIT_PART_RE = /^\s*(?:[Pp]art\s*\d+|第\s*\d+\s*部分)/;
var UNIT_CN_RE = /^\s*[一二三四五六七八九十]+\s*[、.．]\s*/;
function unitOf(line) {
  if (UNIT_CH_RE.test(line) || UNIT_PART_RE.test(line)) return nz(line);
  /* 「一、单项选择题（每题 2 分）」这种小节标题：短、且带题型/分值/章字样才算，
     免得把以「一、」开头的普通题干吞掉 */
  if (UNIT_CN_RE.test(line) && line.length <= 24 && /题|分|部分|章/.test(line)) return nz(line);
  return "";
}
/* 单独成行的页码（「12」「- 12 -」「第 12 页」）；只在正文里认，代码块里不动 */
var PAGE_RE = /^\s*[-—–]?\s*(?:第\s*)?\d{1,4}\s*(?:页)?\s*[-—–]?\s*$/;

function nz(s) { return String(s == null ? "" : s).replace(/\s+/g, " ").trim(); }
/* PDF 是按行断的，中文词会被切在两行：「序」在行末、「列等对象」在下一行。
   逐行拼接时如果两边都是汉字就不要补空格，否则会拼出「序 列」；英文单词之间照旧留空。 */
var CJK_TAIL = /[\u4e00-\u9fff\u3400-\u4dbf\u3000-\u303f\uff00-\uffef\ufe30-\ufe4f]$/;
var CJK_HEAD = /^[\u4e00-\u9fff\u3400-\u4dbf\u3000-\u303f\uff00-\uffef\ufe30-\ufe4f]/;
function joinText(parts) {
  var out = "";
  for (var i = 0; i < parts.length; i++) {
    var s = String(parts[i] == null ? "" : parts[i]).trim();
    if (!s) continue;
    out = out ? out + (CJK_TAIL.test(out) && CJK_HEAD.test(s) ? "" : " ") + s : s;
  }
  return out;
}
/* 抽正文时红字被包在 \u0001 \u0002 里：出题库时去掉，判答案时要用它。
   markdown 的两个排版记号也在这里落地：行内代码的反引号、**加粗**——
   界面按纯文本渲染题干，留着就会在题里看到一排 ` 和 * */
function plain(s) {
  return nz(String(s).replace(/[\u0001\u0002]/g, "")
    .replace(/\*\*([^*]+)\*\*/g, "$1").replace(/`/g, ""));
}
function redRatio(s) {
  var tot = 0, red = 0, on = false;
  for (var i = 0; i < s.length; i++) {
    var c = s.charAt(i);
    if (c === "\u0001") { on = true; continue; }
    if (c === "\u0002") { on = false; continue; }
    if (c === " ") continue;
    tot++;
    if (on) red++;
  }
  return tot ? red / tot : 0;
}
/* 「①甲 ②乙 ③丙」→「A、甲 B、乙 C、丙」。只从 ① 起手的行才动，
   避免把题干里随手写的「②」也改掉。 */
function mapOrdinals(line) {
  if (!/^\s*[①②③④⑤⑥⑦]/.test(line)) return line;
  return line.replace(/[①②③④⑤⑥⑦]/g, function (c) {
    return (ORD2LET[c] ? ORD2LET[c] : c) + "、";
  });
}
/* 答案取值：ABD / A、B、D / A/B/D / ①③ / （1）（3）/ 1,3。
   纯数字只在「这道题有选项」时按序号解——没有选项的「答案：2」可能是填空答案本身。 */
function answerLetters(v, hasOpts) {
  var t = String(v || "");
  if (!t) return [];
  t = t.replace(/[①②③④⑤⑥⑦⑧⑨⑩]/g, function (c) { return ORD2LET[c] || c; })
    .replace(/[（(]\s*(\d{1,2})\s*[)）]/g, function (m, d) {
      var i = +d - 1;
      return i >= 0 && i < 7 ? "ABCDEFG".charAt(i) : m;
    })
    .replace(/[\s,，、.。;；:：/／|]/g, "");
  if (!t || t.length > 8) return [];
  /* 没有选项时 T / F / Y / N 是判断题的答案写法，不是选项字母 */
  if (!hasOpts && /^(T|F|Y|N)$/i.test(t)) return [];
  if (/^\d+$/.test(t)) {
    if (!hasOpts) return [];
    t = t.split("").map(function (d) {
      var i = +d - 1;
      return i >= 0 && i < 7 ? "ABCDEFG".charAt(i) : "?";
    }).join("");
  }
  var up = t.toUpperCase(), out = [], i, n;
  for (i = 0; i < up.length; i++) if (LET.indexOf(up.charAt(i)) < 0) return [];
  for (i = 0; i < up.length; i++) {
    n = up.charAt(i);
    if (out.indexOf(n) < 0) out.push(n);
  }
  return out.sort();
}
function judgeLetters(v) {
  var t = String(v || "").replace(/[\s.。]/g, "");
  if (/^(正确|对|√|✓|是|T|TRUE|Y|YES)$/i.test(t)) return ["A"];
  if (/^(错误|错|×|✗|X|否|F|FALSE|N|NO)$/i.test(t)) return ["B"];
  return [];
}
/* 一行里塞了多个选项："A、x B、y C、z" */
function inlineOptions(text, want) {
  var idx = LET.indexOf(want), pos = 0, bounds = [], guard = 0;
  while (idx >= 0 && idx < LET.length && guard++ < 12) {
    var rest = text.slice(pos), m = OPT_INLINE_RE[idx].exec(rest);
    if (!m) break;
    bounds.push([pos + m.index, pos + m.index + m[0].length, LET.charAt(idx)]);
    pos = pos + m.index + m[0].length;
    idx++;
  }
  var out = [];
  for (var i = 0; i < bounds.length; i++) {
    var nxt = i + 1 < bounds.length ? bounds[i + 1][0] : text.length;
    out.push([bounds[i][2], nz(text.slice(bounds[i][1], nxt))]);
  }
  return out;
}
/* 疑似题号但不在连续窗口里时，往前看 12 行：出现答案行、或两个以上选项行，
   才算它真是一道新题。撞上下一个「第N题」则直接否掉。 */
function looksLikeStart(raw, li) {
  var seenOpt = 0, end = Math.min(raw.length, li + 13);
  for (var k = li + 1; k < end; k++) {
    var s = nz(raw[k]);
    if (!s) continue;
    if (QANS_RE.test(s) || QREF_RE.test(s)) return true;
    if (QOPT_RE.test(s)) { if (++seenOpt >= 2) return true; }
    if (QHEAD_RE.test(s)) return false;
  }
  return false;
}

function createParser(text) {
  var src = String(text).replace(/\r\n?/g, "\n").replace(/\r/g, "\n");
  var raw = src.split("\n");
  var qs = [], cur = null, expect = 1, inFence = false, unit = "";
  var issues = [], units = [], GAP_MAX = 3;
  var noAnsQs = [];
  /* 文末集中答案区（「一、单项选择题答案」+「1.A」逐行）：
     每一段答案区单独一张表——「三、函数题答案」「四、编程题答案」「五、主观题答案」
     题号都是从 1 开始的，合用一张表后面会把前面的答案全盖掉。
     ansSecs 按出现顺序存 {kind, map}，回填时同类题按顺序认领。 */
  var ansKind = null, ansSecs = [], ansLast = null;
  var stats = { numLines: 0, ansLines: 0, optLines: 0, skipped: 0, lines: raw.length };
  /* 页眉页脚判定：同一行出现 ≥3 次且足够短，才当重复行跳过 */
  var freq = {}, fi, fh;
  for (fi = 0; fi < raw.length; fi++) {
    fh = nz(raw[fi]);
    if (!fh || fh.length > 24) continue;
    freq[fh] = (freq[fh] || 0) + 1;
  }
  function close() { if (cur) qs.push(cur); cur = null; }
  function issue(kind, lineNo, text) {
    if (issues.length >= 300) return;
    issues.push({ line: lineNo, kind: kind, text: String(text || "").slice(0, 80) });
  }
  function significant(s) {
    return QANS_RE.test(s) || QREF_RE.test(s) || QEXPL_RE.test(s) || QOPT_RE.test(s)
      || QHEAD_RE.test(s) || NUM_RE.test(s) || UNIT_CN_RE.test(s);
  }
  /* 「一、单项选择题答案」「二、程序填空题答案」「三、函数题参考答案」这类小节标题。
     去掉空格再认，Word 里常见「参 考 答 案」这种字间距排版。 */
  var ANS_SEC_RE = /^(?:[一二三四五六七八九十]+\s*[、.．]\s*)?(.{0,10}?)\s*(?:的)?\s*(?:参考)?答案(?:要点|及解析|与解析)?$/;
  var ANS_KIND_WORD = [
    [/(单项选择|单选)/, "single"], [/(多项选择|多选)/, "multi"], [/(判断)/, "judge"],
    [/(程序填空|填空)/, "fill"], [/(函数|编程|主观|解答|简答|问答)/, "short"]
  ];
  function ansSectionKind(line) {
    var flat = line.replace(/\s+/g, "");
    if (flat.length > 24) return null;
    var m = ANS_SEC_RE.exec(flat);
    if (!m) return null;
    var hasKind = false, kind = null;
    for (var i = 0; i < ANS_KIND_WORD.length; i++) {
      if (ANS_KIND_WORD[i][0].test(m[1])) { kind = ANS_KIND_WORD[i][1]; hasKind = true; break; }
    }
    /* 只有「答案」两个字、没说题型的，也算答案区开头，题型按行里自带的前缀走 */
    if (!hasKind && m[1] && !/^(参考|正确|标准)$/.test(m[1])) return null;
    return { kind: kind };
  }
  /* 答案区的一行：「1.A」「1、s += i」「12．参考要点」 */
  var ANS_LINE_RE = /^\s*(\d{1,4})\s*[.、．:：]\s*(.+)$/;

  function feed(li) {
    var line = nz(raw[li]);
    if (!line) return;
    /* 答案区：切进来之后每一行都是「题号. 答案」，不再产题 */
    var sec = ansSectionKind(line);
    if (sec) {
      close();
      ansKind = sec.kind || "mixed";
      ansSecs.push({ kind: ansKind, map: {} });
      ansLast = null;
      stats.ansLines++;
      return;
    }
    if (ansKind && !inFence) {
      /* 答案区里冒出新的章节标题：说明答案区结束了，后面的照常当正文解析 */
      if (UNIT_CH_RE.test(line) || UNIT_PART_RE.test(line)) { ansKind = null; ansLast = null; }
    }
    if (ansKind && !inFence) {
      var am = ANS_LINE_RE.exec(line);
      if (am) {
        var secNow = ansSecs[ansSecs.length - 1];
        ansLast = { num: +am[1], text: am[2] };
        secNow.map[ansLast.num] = ansLast.text;
        stats.ansLines++;
        return;
      }
      /* 续行（代码块、多行要点）：接在上一条答案后面 */
      if (ansLast && line.length < 400 && ansSecs.length) {
        ansLast.text += "\n" + line;
        ansSecs[ansSecs.length - 1].map[ansLast.num] = ansLast.text;
        return;
      }
      return;
    }
    /* markdown 的代码围栏是排版记号，不是题干；里面的代码行照旧收进题干 */
    if (/^[`~]{3,}/.test(line)) { inFence = !inFence; return; }
    if (!inFence) {
      if (PAGE_RE.test(line)) { stats.skipped++; return; }
      if (freq[line] >= 3 && line.length <= 20 && !significant(line)) { stats.skipped++; return; }
      var un = unitOf(line);
      if (un) {
        close();                       /* 章节标题不并进上一题的题干 */
        unit = un;
        expect = 1;                    /* 每章题号多半从 1 重新开始，接着上一章的 101 往下等会全被判成可疑 */
        if (units.indexOf(un) < 0) units.push(un);
        return;
      }
    }
    var head, answer = null, explain = null, ref = null;
    var me = QEXPL_RE.exec(line);
    if (me) { explain = me[1].trim(); line = nz(line.slice(0, me.index)); }
    /* 先认「参考答案：」再认「答案：」，顺序不能反 */
    var mr = QREF_RE.exec(line);
    if (mr) { ref = mr[1].trim(); line = ""; }
    else {
      var ma = QANS_RE.exec(line);
      if (ma) { answer = ma[1].trim(); line = ""; stats.ansLines++; }
    }
    /* 「正确答案：A」「答案解析：X」这类带前缀/后缀的标签，切完会剩下一截光杆标签
       （「正确」「答案」）。它不是题干也不是选项，留着会被当成选项的续行拼到最后一个选项上。 */
    if (/^\s*(?:参考|正确|标准|答案|答|解|解答|作答|题目|题干|选项|解析|答案解析)*\s*[:：]?\s*$/.test(line)) line = "";
    head = unlabel(line);

    var isHead = QHEAD_RE.test(head);
    var mn = isHead ? QHEAD_RE.exec(head) : (NUM_RE.exec(head) || NUM_PAREN_RE.exec(head)
      || NUM_BRACKET_RE.exec(head) || NUM_Q_RE.exec(head));
    var numOk = false, num = 0;
    if (mn) {
      num = +mn[1];
      if (isHead) numOk = true;
      else if (num === expect || (num > expect && num <= expect + GAP_MAX)) numOk = true;
      else {
        /* 括号号在本题目还没进选项区、且正好是下一个序号时，更像选项而不是新题号 */
        var asOpt = !!cur && !cur.answer_text && NUM_PAREN_RE.test(head)
          && num === cur.options.length + 1;
        if (!asOpt) numOk = looksLikeStart(raw, li);
      }
      if (!numOk) issue("num-suspect", li + 1, head);
    }
    if (numOk) {
      close();
      cur = { num: num, stem: [unlabel(mn[2])], options: [], answer_text: "", ref_text: "",
              explain: [], in_expl: false, unit: unit, line: li + 1 };
      expect = num + 1;
      stats.numLines++;
    } else if (cur && head) {
      if (cur.in_expl) {
        cur.explain.push(head);
      } else {
        /* ①…⑦ 与小节里的（1）(2)，先进选项区再按字母处理 */
        head = mapOrdinals(head);
        var mp = NUM_PAREN_RE.exec(head);
        if (mp && cur.options.length && +mp[1] === cur.options.length + 1) {
          head = LET.charAt(cur.options.length) + "、" + mp[2];
        }
        var want = LET.charAt(cur.options.length);
        var mo = QOPT_RE.exec(head) || QOPT_LOOSE_RE.exec(head);
        if (mo && mo[1] === "A" && cur.options.length && !cur.answer_text) {
          // 第二次从 A 开始，说明上一批 A/B/C 是题干里的子项，不是选项
          for (var k = 0; k < cur.options.length; k++) {
            cur.stem.push(cur.options[k][0] + "、" + cur.options[k][1]);
          }
          cur.options = [];
          want = "A";
        }
        if (mo && mo[1] === want) {
          /* 已经收过前几个选项，这一行以 C. 开头也不代表 C 是最后一个：
             PDF 换行后同一行里可能还塞着 D. */
          var multi = inlineOptions(head, want);
          if (multi.length > 1) {
            for (var m2 = 0; m2 < multi.length; m2++) {
              cur.options.push([multi[m2][0], multi[m2][1], redRatio(multi[m2][1])]);
            }
          } else {
            cur.options.push([mo[1], nz(mo[2]), redRatio(mo[2])]);
          }
          stats.optLines++;
        } else if (!cur.options.length) {
          cur.stem.push(head);
        } else {
          /* 选项整段是连续的「A. … B. … C. …」，PDF 换行会从中间切断：
             「… C. 数据」在行末，剩下的「在存储时加密 D. …」落到下一行。
             续行里再出现的 C. / D. 不拆开，就会被并进上一个选项，
             答案字母（D）也就对不上任何选项，整题变成「无答案」。 */
          var more = cur.options.length < LET.length ? inlineOptions(head, LET.charAt(cur.options.length)) : [];
          var last = cur.options[cur.options.length - 1];
          if (more.length) {
            var cut = OPT_INLINE_RE[cur.options.length].exec(head);
            var keep = head.slice(0, cut.index);
            if (keep.trim()) {
              last[1] = nz(joinText([last[1], keep]));
              last[2] = Math.max(last[2], redRatio(keep));
            }
            for (var m3 = 0; m3 < more.length; m3++) {
              cur.options.push([more[m3][0], more[m3][1], redRatio(more[m3][1])]);
            }
            stats.optLines++;
          } else {
            last[1] = nz(joinText([last[1], head]));
            last[2] = Math.max(last[2], redRatio(head));
          }
        }
      }
    }
    if (cur) {
      if (answer !== null) cur.answer_text = nz(cur.answer_text + " " + answer);
      if (ref !== null) cur.ref_text = nz(cur.ref_text + " " + ref);
      if (explain !== null) { cur.in_expl = true; cur.explain.push(explain); }
    }
  }
  function finish() {
    close();

  var out = [];
  var lineOf = [];
  for (var i = 0; i < qs.length; i++) {
    var q = qs[i], stem = nz(joinText(q.stem)), opts = [];
    for (var j = 0; j < q.options.length; j++) opts.push([q.options[j][0], plain(q.options[j][1])]);
    var letters = answerLetters(q.answer_text, opts.length >= 2);
    var ans = letters.length ? letters : judgeLetters(q.answer_text);
    var type = "single";
    /* 显式题型标记优先级最高：写了「填空题」就是填空题，后面所有靠答案形态
       猜出来的结论都不能把它改回客观题——那正是「把主观题伪装成自动对错」 */
    var kind = kindOf(stem);
    /* 写了「判断题」却没给答案：它还是判断题，选项补成正确/错误、答案留空（进库不判分）。
       不补这一步，无答案库里的判断题会被当成解答题收走，题就刷不对了。 */
    if (kind === "judge" && !opts.length && !ans.length) {
      type = "judge";
      opts = [["A", "正确"], ["B", "错误"]];
      stem = nz(stem.replace(/(\s*(正确|错误|对|错)){1,2}$/, ""));
    }
    if (!letters.length && ans.length && kind !== "fill" && kind !== "short") {
      type = "judge";
      if (!opts.length) {
        opts = [["A", "正确"], ["B", "错误"]];
        stem = nz(stem.replace(/(\s*(正确|错误|对|错)){1,2}$/, ""));
      }
    }
    if (ans.length > 1 && kind !== "fill" && kind !== "short") type = "multi";
    if (!ans.length && kind !== "fill" && kind !== "short") {
      var red = [];
      for (j = 0; j < q.options.length; j++) if (q.options[j][2] > 0.3) red.push(q.options[j][0]);
      if (red.length) { ans = red; type = red.length > 1 ? "multi" : "single"; }
    }
    if (/[（(【]\s*多选/.test(stem) && kind !== "fill" && kind !== "short") type = "multi";
    if (/[（(【]\s*单选/.test(stem) && kind !== "fill" && kind !== "short") type = "single";
    if (type === "single" && opts.length === 2) {
      var pair = opts[0][1] + "|" + opts[1][1];
      if (pair === "正确|错误" || pair === "对|错") type = "judge";
    }
    if (kind === "fill" || kind === "short") {
      /* 主观题：选项不是选项，是正文的一部分（有些题库会把「要点」排成 A/B/C） */
      if (opts.length) {
        var extra = opts.map(function (o) { return o[0] + "、" + o[1]; }).join(" ");
        stem = nz(joinText([stem, extra]));
        opts = [];
      }
      type = kind;
      ans = [];
    } else if (!opts.length && !ans.length && BLANK_RE.test(stem)) {
      /* 没写题型标记，但题干里有作答横线：按填空题收，总比当成无答案的选择题丢掉好 */
      type = "fill";
    } else if (!opts.length && !ans.length && q.ref_text) {
      /* 有参考答案、没选项、也没有可判的字母：这是解答题 */
      type = "short";
    }
    /* 选项没拆出来（少于两个）的「选择题」：按选择题收就是一块点不动的板子，
       答案字母也无处可落。题干有作答横线按填空，否则按解答——少判一次分，
       好过给一道打不开的题。唯一那个选项的文字并回题干，别丢内容。 */
    if ((type === "single" || type === "multi" || type === "judge") && opts.length < 2) {
      var optsLen1 = opts.length === 1;
      if (optsLen1) {
        stem = nz(joinText([stem, opts[0][0] + "、" + opts[0][1]]));
      }
      type = BLANK_RE.test(stem) ? "fill" : "short";
      opts = [];
      ans = [];
      /* 只有「明明有道选项/标了选择题、却只拆出一个」才值得在明细里点名；
         一个选项都没有的多半本来就是解答题，逐题报会把明细刷满。 */
      if (optsLen1 || /[（(【]\s*(单选|多选|选择)/.test(stem)) {
        issue("no-option", q.line || 1, "第" + q.num + "题：选项没认出来，按" + (type === "fill" ? "填空" : "解答") + "收");
      }
    }
    ans = ans.filter(function (a) {
      for (var n = 0; n < opts.length; n++) if (opts[n][0] === a) return true;
      return false;
    }).sort();
    var refText = plain(q.ref_text);
    if ((type === "fill" || type === "short") && !refText) refText = plain(q.answer_text);
    var body = plain(stem.replace(/[（(【]\s*(多选|单选|判断|填空|解答|简答|问答)[题]?\s*[)）】]/g, " "));
    /* 答案字母一个都对不上选项：多半是选项没拆干净，得在明细里点名 */
    if (ans.length === 0 && letters.length) issue("answer-miss", q.line || 1, body.slice(0, 60));
    /* 无答案不再逐题报：整份都没答案的题库会刷出上千条告警，把真问题埋了。
       先记下来，等整份解析完按比例决定要不要点名（见下面 noAns 收尾） */
    if (type !== "fill" && type !== "short" && !ans.length && !q.answer_text && !/^\s*$/.test(body)) {
      noAnsQs.push({ line: q.line || 1, num: q.num, text: body.slice(0, 50) });
    }
    out.push({
      num: q.num, pnum: q.num,
      stem: body,
      type: type, options: opts, answer: ans, ans_raw: q.answer_text,
      ref: (type === "fill" || type === "short") ? refText : "",
      explain: plain(joinText(q.explain)), note: "", flag: "", unit: q.unit || ""
    });
    lineOf.push(q.line || 1);
  }

  var seen = {}, ded = [], dup = 0;
  /* 文末答案区回填：写在文末的「1.A」「1、s += i」按题号认领到前面那些题上。
     同一题型可能有好几段答案区（函数题、编程题、主观题都归 short，题号各自从 1 起），
     所以按「同类题的出现顺序 ↔ 同类答案区的出现顺序」对应；题号回头了（又变回 1）
     就换到下一段答案区。题里已经写了答案的不动——以题目旁边那份为准。 */
  var ansPtr = {}, ansLastNum = {};
  function ansOf(kind, num) {
    var list = [], i;
    for (i = 0; i < ansSecs.length; i++) if (ansSecs[i].kind === kind) list.push(ansSecs[i]);
    if (!list.length) return "";
    var p = ansPtr[kind] || 0;
    var prev = ansLastNum[kind];
    if (prev != null && num <= prev && p < list.length - 1) p++;
    ansLastNum[kind] = num;
    /* 题号在本段里找不到（比如这份稿子把两段写混了）就往前找一段，仍找不到再退回原文 */
    while (p < list.length && !Object.prototype.hasOwnProperty.call(list[p].map, num)
           && p < list.length - 1 && list[p + 1].map[num]) p++;
    ansPtr[kind] = p;
    if (Object.prototype.hasOwnProperty.call(list[p].map, num)) return String(list[p].map[num]).trim();
    for (i = 0; i < list.length; i++) {
      if (Object.prototype.hasOwnProperty.call(list[i].map, num)) return String(list[i].map[num]).trim();
    }
    return "";
  }
  var filled = 0;
  out.forEach(function (q) {
    var v = "";
    if (q.type === "single" || q.type === "multi" || q.type === "judge") {
      if (!q.answer.length) {
        v = ansOf(q.type, q.num) || ansOf("mixed", q.num);
        if (v) {
          var ls = answerLetters(v.replace(/[\s、,，/]/g, ""), q.options.length >= 2)
            .filter(function (a) {
              for (var n = 0; n < q.options.length; n++) if (q.options[n][0] === a) return true;
              return false;
            }).sort();
          if (ls.length) {
            q.answer = ls;
            q.ans_raw = v;
            filled++;
          }
        }
      }
    } else if (q.type === "fill" || q.type === "short") {
      if (!String(q.ref || "").trim()) {
        v = ansOf(q.type, q.num) || ansOf("mixed", q.num);
        if (v) { q.ref = v; filled++; }
      }
    }
  });
  if (filled) stats.ansFilled = filled;
  /* 回填之后重算「还差答案」的名单：写在本体里的、文末答案区认领到的都算有了 */
  noAnsQs = [];
  out.forEach(function (q, i) {
    if (q.type === "fill" || q.type === "short") return;
    if (q.answer.length || !q.stem) return;
    noAnsQs.push({ line: lineOf[i] || 1, num: q.num, text: q.stem.slice(0, 50) });
  });
  out.forEach(function (x) {
    var k = qKey(x);
    if (seen[k]) { dup++; return; }
    seen[k] = 1;
    ded.push(x);
  });
  /* 无答案的题：整份都没有就不逐题报（那是「这份题库本来就没答案」，
     不是解析出错）；只是零星几道才值得点名，多半是答案行没被认出来 */
  if (noAnsQs.length && noAnsQs.length * 3 <= ded.length) {
    for (var na = 0; na < noAnsQs.length && na < 50; na++) {
      issue("no-answer", noAnsQs[na].line, "第" + noAnsQs[na].num + "题：" + noAnsQs[na].text);
    }
  }
  ded.noAns = noAnsQs.length;
  ded.report = {
    raw: out.length, dup: dup,
    units: units, issues: issues, stats: stats,
    preNum: stats.numLines, preAns: stats.ansLines, preOpt: stats.optLines,
    skipped: stats.skipped
  };
  return ded;
  }
  return { lines: raw.length, feed: feed, finish: finish };
}

/* ===== 去重判据：本地解析和模型分批出题共用一份 ===== */
/* 同一道题的判据：题干（去掉标点空格）+ 选项正文。本地解析去重和模型分批出题都用它，
   两份口径不能各写一遍——一边算重复、另一边不算，题数就对不上了。 */
function qKey(x) {
  return String(x.stem || "").replace(/[^0-9A-Za-z一-鿿]/g, "") +
         "||" + (x.options || []).map(function (o) { return o[1]; }).join("|");
}
/* 题干相似度：只用来兜「同一题被改写一两个字」这种，阈值 0.95。
   实测同一份 253 题的库里，两道**不同**的题最高能到 0.898，
   所以阈值放低会把真题并掉——宁可漏合并，不能误合并。 */
var STEM_SIM_MERGE = 0.95;
function stemNorm(s) { return String(s || "").replace(/[^0-9A-Za-z一-鿿]/g, ""); }
function stemDice(a, b) {
  if (a === b) return 1;
  if (a.length < 6 || b.length < 6) return 0;
  var i, hit = 0, ca = {};
  for (i = 0; i < a.length - 1; i++) ca[a.substr(i, 2)] = (ca[a.substr(i, 2)] || 0) + 1;
  for (i = 0; i < b.length - 1; i++) {
    var g = b.substr(i, 2);
    if (ca[g]) { ca[g]--; hit++; }
  }
  return (2 * hit) / ((a.length - 1) + (b.length - 1));
}

/* ================= 对外接口 =================
   parse(text)                      同步解析（老接口）
   createParser(text)               可步进：feed(行号) 逐行喂、finish() 收尾
   parseChunked(text, opts, done)   分片解析，opts = { chunkLines, onProgress(0..1) } */
function parseBankText(text) {
  var p = createParser(text);
  for (var i = 0; i < p.lines; i++) p.feed(i);
  return p.finish();
}
/* 分片跑：每片之间让出主线程，长稿也不会把界面顶成假死。
   片数按行算——解析的成本几乎和行数成正比，按字符算会让超长行把一片拖长。 */
function parseChunked(text, opts, done) {
  opts = opts || {};
  var chunk = Math.max(10, +opts.chunkLines || 400);
  var p = createParser(text);
  var li = 0;
  function tick() {
    var end = Math.min(p.lines, li + chunk);
    try {
      for (; li < end; li++) p.feed(li);
    } catch (e) {
      if (opts.onError) { opts.onError(e); return; }
      throw e;
    }
    if (opts.onProgress) {
      try { opts.onProgress(p.lines ? li / p.lines : 1); } catch (e) { }
    }
    if (li < p.lines) { setTimeout(tick, 0); return; }
    done(p.finish());
  }
  setTimeout(tick, 0);
}
window.GimeParse = {
  parse: parseBankText,
  parseChunked: parseChunked,
  createParser: createParser,
  qKey: qKey,
  stemNorm: stemNorm,
  stemDice: stemDice,
  STEM_SIM_MERGE: STEM_SIM_MERGE,
  unitOf: unitOf,
  kindOf: kindOf,
  answerLetters: answerLetters,
  judgeLetters: judgeLetters,
  usableType: function (t) { return t; }
};