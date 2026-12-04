/* 旧内核的 flex gap 兜底
   ------------------------------------------------------------------
   这台设备的 WebView（Chromium < 84）不认 flex 容器的 `gap`，但样式表里
   有四十来处留白是这么写的：在旧内核上等于 0 间距，字和字贴在一起。
   grid 的 gap 一直有效，所以只处理 display:flex 的规则。

   做法：先量一次（两个空元素在 flex 里排开，看位移差值），确认真不生效，
   再把整张样式表里「flex + 数值 gap」的规则翻成子元素 margin 注入 <style>。
   新内核上量出来是生效的，这里一行都不写，不会和 gap 叠加成双倍留白。 */
(function () {
  try {
    if (!document.styleSheets || !document.head) return;

    function flexGapWorks() {
      var box = document.createElement("div");
      box.style.cssText = "display:flex;gap:10px;position:absolute;left:-9999px;top:-9999px";
      box.appendChild(document.createElement("i"));
      box.appendChild(document.createElement("i"));
      (document.body || document.head).appendChild(box);
      var a = box.children[0].offsetLeft, b = box.children[1].offsetLeft;
      var ok = (b - a) > 6;
      if (box.parentNode) box.parentNode.removeChild(box);
      return ok;
    }

    function px(v) {
      var n = parseFloat(v);
      return isFinite(n) && n > 0 ? n : 0;
    }

    /* gap 简写：一个值是横纵相同，两个值是「行 列」 */
    function parts(style) {
      var row = px(style.rowGap || ""), col = px(style.columnGap || "");
      var g = String(style.gap || "").trim();
      if (g) {
        var p = g.split(/\s+/);
        row = px(p[0]);
        col = p.length > 1 ? px(p[1]) : row;
      }
      return { row: row, col: col };
    }

    /* 一条 flex 规则翻成「除第一个孩子外都留出间距」 */
    function build(rule) {
      var st = rule.style;
      if (!st || !rule.selectorText) return "";
      if (String(st.display || "").indexOf("flex") < 0) return "";
      var g = parts(st);
      if (!g.row && !g.col) return "";
      var sel = rule.selectorText.trim();
      if (String(st.flexDirection || "").indexOf("column") >= 0) {
        return g.row ? sel + ">*+*{margin-top:" + g.row + "px}" : "";
      }
      return g.col ? sel + ">*+*{margin-left:" + g.col + "px}" : "";
    }

    if (flexGapWorks()) return;

    var chunks = [], i, j;
    var sheets = document.styleSheets;
    for (i = 0; i < sheets.length; i++) {
      var list = null;
      try { list = sheets[i].cssRules; } catch (e) { list = null; }
      if (!list) continue;
      for (j = 0; j < list.length; j++) {
        var r = list[j];
        if (r.type === 4) {
          /* @media 里的（全屏态、小屏态）要带着条件一起翻，否则覆盖顺序会乱 */
          var inner = [], k;
          for (k = 0; k < r.cssRules.length; k++) {
            if (r.cssRules[k].type === 1) {
              var t2 = build(r.cssRules[k]);
              if (t2) inner.push(t2);
            }
          }
          if (inner.length) {
            chunks.push("@media " + r.conditionText.replace(/^@media\s*/i, "") + "{" + inner.join("") + "}");
          }
        } else if (r.type === 1) {
          var t = build(r);
          if (t) chunks.push(t);
        }
      }
    }
    if (!chunks.length) return;
    var el = document.createElement("style");
    el.id = "flexgap-fix";
    el.textContent = chunks.join("\n");
    document.head.appendChild(el);
  } catch (e) {}
})();
