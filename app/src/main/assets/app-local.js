/* ============================================================================
   本地视频（视频 tab 的第三来源，独立于哔哩哔哩 / 抖音）
   ----------------------------------------------------------------------------
   用户从系统文件选择器导入，或从微信 / QQ「用其他应用打开 / 分享」送进来的视频，
   由原生复制进应用私有目录（LocalVideoStore），不依赖任何账号、不受上游直链过期影响。

   纪律照 B 站 / 抖音：页面只拿回环编号（lvPrepareAsync 回的 src 是
   http://127.0.0.1:8766/local/<hex>.mp4），播放复用 biliPlayerView（含本地实时字幕）。
   本地条目映射成单页（pages=1）作品，biliCur.lv 与 biliCur.dy 同置 true，
   播放器里的分P / 选集 / 官方字幕 / 缓存由 dy 守卫隐藏，来源标签显示「本地」。
   ========================================================================== */

function lvHas() { return !!(window.Android && Android.lvList); }

/* 字节数转人话（列表卡用）。 */
function lvSize(n) {
  n = Number(n) || 0;
  if (n >= 1073741824) return (n / 1073741824).toFixed(1) + " GB";
  if (n >= 1048576) return (n / 1048576).toFixed(1) + " MB";
  if (n >= 1024) return Math.round(n / 1024) + " KB";
  return n + " B";
}

/* ---------------- 列表 ---------------- */
function lvRefresh() {
  var body = document.getElementById("biliBody");
  if (!body) return;
  if (!lvHas()) { body.innerHTML = biliEmpty("当前版本还不支持本地视频"); return; }
  var r = null;
  try { r = JSON.parse(Android.lvList()); } catch (e) {}
  if (!r || !r.ok) {
    body.innerHTML = videoSrcBar("local") + biliEmpty("读不到本地视频：" + (r && r.error ? r.error : "未知错误"));
    return;
  }
  var list = r.list || [];
  for (var i = 0; i < list.length; i++) {
    var it = list[i];
    it.bvid = it.id;
    it.cover = it.thumb || "";
    it.upper = "本地视频";
    /* 原生导入时已经用 MediaExtractor 验过轨道：不支持的容器/编码别装成可播（点开就是黑屏） */
    it.playable = it.playable !== false;
    if (!it.playable && !it.note) it.note = "这个格式播放器可能不支持";
    it.lv = true;
  }
  biliView = "items";
  biliCur = { fid: "local", title: "本地视频", lv: true, dy: true,
              list: list, hasMore: false, bvid: "", idx: -1 };
  body.innerHTML = videoSrcBar("local") +
    '<div class="bili-user">' +
      '<span class="bili-ava bili-ava-txt">本</span>' +
      '<div class="bili-who"><b>本地视频</b>' +
      '<small><i class="bili-dot"></i>' + list.length + ' 个 · 不依赖账号</small></div>' +
      '<button type="button" class="bili-btn" onclick="lvPick()">导入视频</button>' +
    '</div><div id="biliJobs" class="bili-jobs"></div>' +
    '<div id="biliList" class="bili-list"></div>';
  var t = document.getElementById("biliTitle");
  if (t) t.textContent = "本地视频";
  biliTitleFlash();
  lvRenderItems();
  /* 字幕队列状态条：本地与 B 站同一套（暂停/继续、还剩几集等待识别） */
  try { biliJobsPoll(); } catch (e) {}
}

function lvRenderItems() {
  var box = document.getElementById("biliList");
  if (!box || !biliCur) return;
  var first = box.getAttribute("data-paint") !== "1";
  box.setAttribute("data-paint", "1");
  box.classList.toggle("animv", first);
  var onBvid = biliCur.bvid || "";
  var h = "";
  if (!biliCur.list.length) {
    h = '<div class="bili-blank">' +
          '<i class="bb-ic"><svg class="ico" viewBox="0 0 24 24"><path d="M4 5h16v14H4z" fill="none" stroke="currentColor" stroke-width="1.6"/><path d="M10 9l5 3-5 3z"/></svg></i>' +
          "<b>还没有本地视频</b>" +
          "<em>从文件选择器导入，或在微信 / QQ 里「用其他应用打开」视频。</em>" +
          '<button type="button" class="bili-btn" onclick="lvPick()">导入视频</button>' +
        "</div>";
  } else {
    h = '<div class="bili-sec">共 ' + biliCur.list.length + ' 个视频</div>';
    for (var i = 0; i < biliCur.list.length; i++) {
      var it = biliCur.list[i];
      var cur = onBvid && it.bvid === onBvid;
      var cov = it.cover
        ? '<img src="' + esc(it.cover) + '" alt="" loading="lazy" onerror="this.style.display=\'none\'">'
        : "";
      /* 字幕也挂到列表行上：抖音/B 站选集行有「缓存」胶囊，本地列表原来只有删除——
         同一个来源、同一套管线，凭什么少一个入口。行上带 data-p/data-bvid，
         biliSubsMarks 的常驻心跳照同一套规则刷百分比/CC/取消/重试。 */
      h += '<div class="bili-v' + (cur ? " on" : "") + (it.playable ? "" : " bili-v-off") + '"' +
           (it.playable ? ' data-p="1" data-bvid="' + esc(it.bvid || "") + '"' : "") +
           ' onclick="' + (it.playable ? ("lvPlay(" + i + ")") : ("lvNote(" + i + ")")) + '"' +
           (first ? ' style="--i:' + Math.min(i, 8) + '"' : "") + '>' +
           '<div class="bili-vthumb">' + cov +
             '<i class="bili-vdur">' + biliDur(it.duration) + '</i>' +
             (it.playable ? "" : '<i class="bili-vtag">' + esc(it.note || "不可播") + '</i>') +
           '</div>' +
           '<div class="bili-vmain"><b class="bili-vt">' + esc(it.title || it.id) + '</b>' +
           '<small>' + lvSize(it.size) +
             (cur ? '<i class="bili-now">播放中</i>' : "") + '</small>' +
           (it.playable
             ? '<span class="lv-subline"><span class="ep-pct"></span>' +
               '<span class="ep-act" onclick="event.stopPropagation();biliQueueToggle(1,this)"></span></span>'
             : "") +
           '</div>' +
           '<button type="button" class="lv-del" onclick="event.stopPropagation();lvDelete(this,' + i + ')" aria-label="删除">删除</button>' +
           '</div>';
    }
  }
  box.innerHTML = h;
  var t = document.getElementById("biliTitle");
  if (t) t.textContent = "本地视频";
}

function lvShowItems() { biliView = "items"; lvRenderItems(); }

/* ---------------- 导入 / 删除 ---------------- */
function lvPick() { if (lvHas()) Android.lvPick(); }

/* 删除两步确认：第一下按钮变「确认?」，2.5 秒内再点一下才真删（WebView 无原生 confirm）。 */
function lvDelete(btn, i) {
  var it = biliCur && biliCur.list[i];
  if (!it) return;
  if (btn.getAttribute("data-arm") !== "1") {
    btn.setAttribute("data-arm", "1");
    btn.textContent = "确认?";
    btn.classList.add("arm");
    setTimeout(function () {
      if (btn.isConnected) { btn.removeAttribute("data-arm"); btn.textContent = "删除"; btn.classList.remove("arm"); }
    }, 2500);
    return;
  }
  var r = null;
  try { r = JSON.parse(Android.lvDelete(String(it.id))); } catch (e) {}
  if (!r || !r.ok) { if (window.toast) toast(r && r.error ? r.error : "删除失败"); return; }
  /* 正在播这条：停播并退回列表 */
  if (biliCur.bvid === it.bvid) { try { biliStopVideo(); } catch (e) {} biliCur.bvid = ""; biliView = "items"; }
  biliCur.list.splice(i, 1);
  if (window.toast) toast("已删除");
  lvRefresh();
}

/* 原生导入完成回执（选择器多选 / 微信 QQ 外部打开都走这里）。 */
window.onLvImported = function (metaJson) {
  var meta = null;
  try { meta = JSON.parse(metaJson); } catch (e) {}
  if (window.toast) toast("已导入「" + (meta && meta.title ? meta.title : "视频") + "」");
  /* 正在看别的视频时不打断：只提示，列表下次进本地来源时自然是新的。 */
  if (biliView === "player") return;
  videoSource = "local";
  try { localStorage.setItem("gime.video.src", "local"); } catch (e) {}
  if (typeof goTab === "function") goTab("video");
  if (typeof biliTabRender === "function") biliTabRender();
  lvRefresh();
};
window.onLvImportError = function (msg) {
  if (window.toast) toast(msg || "导入视频失败");
};

/* ---------------- 播放（复用 B 站播放器 + 本地字幕） ---------------- */
var lvPrepSeq = 0, lvPrepWait = {};

function lvNote(i) {
  var it = biliCur && biliCur.list[i];
  if (window.toast) toast((it && it.note) ? it.note : "这个视频播放器解不了");
}

function lvPlay(i) {
  var it = biliCur && biliCur.list[i];
  if (!it) return;
  if (biliView === "player" && biliCur.bvid === it.bvid) {
    var v0 = document.getElementById("biliVideo");
    if (v0 && !v0.error) return;
  }
  if (biliSwitching) return;
  biliSwitching = true;
  var box = document.getElementById("biliList");
  if (box) box.innerHTML = biliSkeleton(1, 64) + '<div class="bili-loadtxt">正在打开视频…</div>';
  var cur = biliCur;
  biliPaintThen(function () { lvPlayDo(cur, i); });
}

function lvPlayDo(cur, i) {
  var it = cur && cur.list[i];
  if (!it || biliCur !== cur) { biliSwitching = false; return; }
  var tok = "LP" + (++lvPrepSeq);
  lvPrepWait[tok] = { cur: cur, i: i, it: it };
  try { Android.lvPrepareAsync(String(it.id), tok); }
  catch (e) { biliSwitching = false; }
}

window.lvPrepareCb = function (tok, json) {
  var w = lvPrepWait[tok]; delete lvPrepWait[tok];
  if (!w) return;
  var cur = w.cur, it = w.it, i = w.i;
  if (biliCur !== cur) { biliSwitching = false; return; }
  var r = null;
  try { r = JSON.parse(json); } catch (e) {}
  var box = document.getElementById("biliList");
  if (!r || !r.ok) {
    biliSwitching = false;
    biliView = "items";
    if (box) box.innerHTML = biliEmpty(r && r.error ? r.error : "打开视频失败");
    return;
  }
  biliReleaseVideo();
  cur.bvid = it.bvid || it.id;
  cur.idx = i;
  cur.page = 1; cur.pages = 1;
  biliView = "player";
  var pr = {
    src: r.src, title: r.title || it.title || "", cover: r.cover || it.cover || "",
    duration: r.duration || it.duration || 0, page: 1, pages: 1,
    qualityName: "",
    /* 单集也要给一行 parts：选集行拿它的 t 当行标题，否则本地这条写出来是「第 1 集」，
       旁边还挂着「缓存」，不知道缓的是哪个视频。 */
    parts: [{ t: r.title || it.title || "", d: r.duration || it.duration || 0 }],
    upper: "本地视频"
  };
  biliHistoryPush(it, 1, 1);
  var sv = biliHistoryGetTime(cur.bvid, 1);
  var dsec = r.duration || it.duration || 0;
  biliPendingSeek = (sv > 3 && (dsec <= 0 || sv < dsec - 5)) ? sv : 0;
  biliPlayerView(pr, it);
  setTimeout(function () { biliSwitching = false; biliScrollToPlayer(); }, 350);
};

/* 首页「最近观看」点本地条目：bvid 是 lv+hex，由 biliResume 分发到这里。 */
function lvResume(bvid) {
  if (!lvHas()) { if (window.toast) toast("当前版本还不支持本地视频"); return; }
  var rec = null;
  try {
    var arr = JSON.parse(localStorage.getItem("gime.video.history") || "[]") || [];
    if (arr instanceof Array) for (var i = 0; i < arr.length; i++) { if (arr[i] && arr[i].bvid === bvid) { rec = arr[i]; break; } }
  } catch (e) {}
  videoSource = "local";
  try { localStorage.setItem("gime.video.src", "local"); } catch (e) {}
  if (typeof goTab === "function") goTab("video");
  if (typeof biliTabRender === "function") biliTabRender();
  var box = document.getElementById("biliList");
  if (!box) {
    var body = document.getElementById("biliBody");
    if (!body) {
      var host = document.getElementById("biliHost");
      if (!host) return;
      host.innerHTML = '<div class="bili-head"><button type="button" class="bili-back" onclick="biliBack()">‹</button>' +
                       '<h2 id="biliTitle">本地视频</h2><i></i></div><div class="bili-body" id="biliBody"></div>';
      host.setAttribute("data-mounted", "1");
      body = document.getElementById("biliBody");
    }
    if (!body) return;
    body.innerHTML = '<div id="biliList" class="bili-list"></div>';
    box = document.getElementById("biliList");
  }
  biliCur = { fid: "local", title: "本地视频", lv: true, dy: true,
              list: [], hasMore: false, bvid: bvid, idx: -1 };
  biliView = "player";
  if (box) box.innerHTML = biliSkeleton(1, 64) + '<div class="bili-loadtxt">正在打开视频…</div>';
  biliPendingSeek = 0;
  if (rec) {
    var rt = parseFloat(rec.time) || 0;
    var rd = parseFloat(rec.dur) || 0;
    if (rt > 3 && (rd <= 0 || rt < rd - 5)) biliPendingSeek = rt;
  }
  var tok = "LR" + (++lvPrepSeq);
  lvPrepWait[tok] = { cur: biliCur, i: -1, it: { id: bvid, bvid: bvid, title: (rec && rec.title) || "", cover: (rec && rec.cover) || "", duration: (rec && rec.dur) || 0 } };
  try { Android.lvPrepareAsync(String(bvid), tok); } catch (e) {}
  var t = document.getElementById("biliTitle");
  if (t) t.textContent = "本地视频";
}