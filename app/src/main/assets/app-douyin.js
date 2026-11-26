/* ============================================================================
   抖音收藏（视频 tab 的第二来源）
   ----------------------------------------------------------------------------
   纪律照 B 站那条链路：① 页面永远拿不到 cookie 与上游直链；② 播放只走 127.0.0.1
   回环代理（dyPrepareAsync 回的 src 是回环编号）；③ 全程只读。

   与 B 站的差别：抖音收藏/详情接口在 a_bogus 之外还有 Argus/UIFID + secsdk 逐请求
   签名，纯原生重放会被 403。所以请求由登录后的常驻轻量 WebView 页内 fetch 发出
   （抖音自己的 JS 自动补全全部签名），JSON 经桥回原生再回页面。见 DouyinWorker。

   列表 / 收藏夹 / 历史复用 B 站的视觉语言与播放器（含本地实时字幕）：dy 条目映射成
   单页（pages=1）作品交给 biliPlayerView，播放器里的分P/清晰度/官方字幕/缓存对 dy
   由 biliCur.dy 守卫隐藏。小屏按视频真实宽高比定框（横屏作品不留大黑边）；全屏与
   旋转完全走 B 站那条路——进全屏即横屏 90°，和哔哩哔哩一致。
   ========================================================================== */

/* 当前视频来源：bili | dy，记在本机，下次进视频 tab 沿用。 */
var videoSource = (function () {
  try { return localStorage.getItem("gime.video.src") === "dy" ? "dy" : "bili"; }
  catch (e) { return "bili"; }
})();

/* 来源条：B 站 / 抖音 两个按钮，active 那个点亮。B 站刷新与抖音刷新共用这一份。 */
function videoSrcBar(active) {
  return '<div class="bili-srcbar">' +
    '<button type="button" class="' + (active === "bili" ? "on" : "") + '" onclick="videoPickSrc(\'bili\')">哔哩哔哩</button>' +
    '<button type="button" class="' + (active === "dy" ? "on" : "") + '" onclick="videoPickSrc(\'dy\')">抖音</button>' +
    "</div>";
}

function videoPickSrc(src) {
  if (src === videoSource) return;
  try { biliStopVideo(); } catch (e) {}
  videoSource = src;
  try { localStorage.setItem("gime.video.src", src); } catch (e) {}
  biliView = "folders";
  biliCur = null;
  if (src === "dy") dyRefresh(); else biliRefresh();
}

/* ---------------- 绑定状态 / 登录 ---------------- */
var dyState = null;
function dyHas() { return !!(window.Android && Android.dyStatus); }

function dyRefresh() {
  var body = document.getElementById("biliBody");
  if (!body) return;
  if (!dyHas()) { body.innerHTML = biliEmpty("当前版本还不支持抖音收藏"); return; }
  var s = null;
  try { s = JSON.parse(Android.dyStatus()); } catch (e) {}
  if (!s || !s.ok) {
    body.innerHTML = videoSrcBar("dy") + biliEmpty("读不到绑定状态：" + (s && s.error ? s.error : "未知错误"));
    return;
  }
  dyState = s;
  if (!s.bound) {
    body.innerHTML = videoSrcBar("dy") +
      '<div class="bili-blank">' +
        '<i class="bb-ic"><svg class="ico" viewBox="0 0 24 24"><path d="M9 3.5h6v17l-3-2.2-3 2.2z"/></svg></i>' +
        "<b>还没有绑定抖音</b>" +
        "<em>绑定后直接读你的收藏与收藏夹，只读不写入。</em>" +
        '<button type="button" class="bili-btn" onclick="dyLogin()">去绑定</button>' +
      "</div>";
    return;
  }
  body.innerHTML = videoSrcBar("dy") +
    '<div class="bili-user">' +
      (s.avatar ? '<img class="bili-ava" referrerpolicy="no-referrer" src="' + esc(s.avatar) + '" alt="">' : '<span class="bili-ava bili-ava-txt">抖</span>') +
      '<div class="bili-who"><b>' + esc(s.nick || (s.uid > 0 ? "uid " + s.uid : "抖音账号")) + '</b>' +
      '<small><i class="bili-dot"></i>已绑定 · 只读</small></div>' +
      '<button type="button" class="bili-btn bili-ghost" onclick="dyLogout()">退出绑定</button>' +
    '</div><div id="biliList" class="bili-list"></div>';
  dyShowFolders();
}

function dyLogin() { Android.dyLogin(); }
function dyLogout() { Android.dyLogout(); }

window.onDyLogin = function (okFlag, msg) {
  if (window.toast) toast(msg || (okFlag ? "绑定成功" : "已取消"));
  if (okFlag) { dyCacheClear(); dyRefresh(); }
};
window.onDyLogout = function () {
  if (window.toast) toast("已退出绑定");
  dyCacheClear();
  dyFolders = [];
  dyRefresh();
};

/* ---------------- 收藏夹列表 ---------------- */
var dyFolders = [];
var dyCollectSeq = 0, dyCollectWait = {};
var dyLoadSeq = 0, dyLoadWait = {};
var dyPrepSeq = 0, dyPrepWait = {};
var DY_FOLDER_CACHE_KEY = "gime.dy.folders.v1";
var DY_FOLDER_CACHE_TTL = 5 * 60 * 1000;

function dyCacheRead(uid) {
  if (!uid || uid <= 0) return null;
  try {
    var raw = localStorage.getItem(DY_FOLDER_CACHE_KEY);
    if (!raw) return null;
    var o = JSON.parse(raw);
    if (!o || String(o.uid) !== String(uid) || !Array.isArray(o.folders)) return null;
    if (!o.at || Date.now() - o.at > DY_FOLDER_CACHE_TTL) return null;
    return o.folders;
  } catch (e) { return null; }
}

function dyCacheWrite(uid, folders) {
  if (!uid || uid <= 0) return;
  try {
    localStorage.setItem(DY_FOLDER_CACHE_KEY, JSON.stringify({
      uid: uid, at: Date.now(), folders: folders || []
    }));
  } catch (e) {}
}

function dyCacheClear() {
  try { localStorage.removeItem(DY_FOLDER_CACHE_KEY); } catch (e) {}
  /* 作品列表的首页缓存按收藏夹分键，退出/换绑时一并清掉 */
  try {
    var kill = [];
    for (var i = 0; i < localStorage.length; i++) {
      var k = localStorage.key(i);
      if (k && k.indexOf(DY_ITEMS_CACHE_PREFIX) === 0) kill.push(k);
    }
    for (var j = 0; j < kill.length; j++) localStorage.removeItem(kill[j]);
  } catch (e) {}
}

/* ---------------- 作品列表首页缓存（秒开 + 后台刷新） ----------------
   进收藏夹最慢的是那笔 ~1MB 的列表接口（实测 1~1.6s）。首页先落本机，
   再进同一个收藏夹直接渲染上次的 10 条，同时后台拉新第一页原地替换。 */
var DY_ITEMS_CACHE_PREFIX = "gime.dy.items.v1.";
var DY_ITEMS_CACHE_TTL = 5 * 60 * 1000;

function dyItemsCacheRead(fid) {
  try {
    var o = JSON.parse(localStorage.getItem(DY_ITEMS_CACHE_PREFIX + fid) || "null");
    if (!o || !Array.isArray(o.list) || !o.list.length) return null;
    if (!o.at || Date.now() - o.at > DY_ITEMS_CACHE_TTL) return null;
    return o;
  } catch (e) { return null; }
}

function dyItemsCacheWrite(fid, list, cursor, hasMore) {
  try {
    localStorage.setItem(DY_ITEMS_CACHE_PREFIX + fid, JSON.stringify({
      at: Date.now(), list: list || [], cursor: cursor || 0, hasMore: !!hasMore
    }));
  } catch (e) {}
}

function dyShowFolders() {
  /* 恢复会话/解绑后直接进列表时，别摆一句死胡同空文案：回 dyRefresh 摆绑定入口 */
  if (!dyState || !dyState.bound) { dyRefresh(); return; }
  biliView = "folders";
  var t = document.getElementById("biliTitle");
  if (t) t.textContent = "抖音收藏";
  biliTitleFlash();
  var box = document.getElementById("biliList");
  if (!box) return;
  dyFolders = [];
  var uid = dyState && dyState.uid > 0 ? dyState.uid : 0;
  var cached = dyCacheRead(uid);
  if (cached) {
    box.setAttribute("data-cache", "1");
    dyFolders = cached;
    dyRenderFolders(true);
  } else {
    box.removeAttribute("data-cache");
    box.removeAttribute("data-paint");
    box.innerHTML = biliSkeleton(3, 74);
  }
  biliPaintThen(function () { dyCollectsFetch(box); });
}

function dyCollectsFetch(box) {
  if (biliView !== "folders" || !box || !document.body.contains(box)) return;
  var tok = "DC" + (++dyCollectSeq);
  dyCollectWait[tok] = { box: box };
  try { Android.dyCollectsAsync("0", tok); }
  catch (e) { box.innerHTML = biliEmpty("收藏夹加载失败"); }
}

window.dyCollectsCb = function (tok, json) {
  var w = dyCollectWait[tok]; delete dyCollectWait[tok];
  if (!w) return;
  var box = w.box;
  if (!box || !document.body.contains(box) || biliView !== "folders") return;
  var r = null;
  try { r = JSON.parse(json); } catch (e) {}
  if (!r || !r.ok) {
    if (box.getAttribute("data-cache") === "1") {
      if (window.toast) toast("刷新失败，先显示上次收藏夹");
      return;
    }
    box.innerHTML = biliEmpty(r && r.error ? r.error : "收藏夹加载失败");
    return;
  }
  dyFolders = r.folders || [];
  var uid = dyState && dyState.uid > 0 ? dyState.uid : 0;
  dyCacheWrite(uid, dyFolders);
  dyRenderFolders(box.getAttribute("data-paint") !== "1");
};

function dyRenderFolders(first) {
  var box = document.getElementById("biliList");
  if (!box || biliView !== "folders") return;
  box.setAttribute("data-paint", "1");
  box.classList.toggle("animv", first);
  var h = '<div class="bili-folder" onclick="dyOpenFolder(-1)"' + (first ? ' style="--i:0"' : "") + '>' +
          '<span class="bili-fbadge">全</span>' +
          '<span class="bili-fmain"><b>全部收藏</b><small>所有收藏的作品</small></span>' +
          '<span class="bili-rt">›</span></div>';
  for (var i = 0; i < dyFolders.length; i++) {
    var f = dyFolders[i];
    h += '<div class="bili-folder" onclick="dyOpenFolder(' + i + ')"' + (first ? ' style="--i:' + Math.min(i + 1, 8) + '"' : "") + '>' +
         '<span class="bili-fbadge">' + esc((f.title || "收").charAt(0)) + '</span>' +
         '<span class="bili-fmain"><b>' + esc(f.title) + '</b><small>' + esc(String(f.count || 0)) + ' 个作品</small></span>' +
         '<span class="bili-rt">›</span></div>';
  }
  box.innerHTML = h;
}

/* ---------------- 收藏条目（cursor 翻页） ---------------- */
function dyOpenFolder(i) {
  if (!dyState || !dyState.bound) { dyRefresh(); return; }
  var fid, title;
  if (i < 0) { fid = "all"; title = "全部收藏"; }
  else { var f = dyFolders[i]; if (!f) return; fid = f.id; title = f.title; }
  biliCur = { fid: fid, title: title, dy: true, cursor: 0, list: [], hasMore: true, bvid: "", idx: -1 };
  biliView = "items";
  var t = document.getElementById("biliTitle");
  if (t) t.textContent = title || "收藏夹";
  biliTitleFlash();
  var box = document.getElementById("biliList");
  var cached = dyItemsCacheRead(fid);
  if (cached) {
    /* 缓存秒开：先画上次的首页，后台拉新第一页原地替换（SWR） */
    biliCur.list = cached.list;
    biliCur.cursor = cached.cursor || 0;
    biliCur.hasMore = !!cached.hasMore;
    if (box) { box.removeAttribute("data-paint"); }
    dyRenderItems();
  } else if (box) {
    box.removeAttribute("data-paint");
    box.innerHTML = biliSkeleton(3, 96);
  }
  var cur = biliCur;
  biliPaintThen(function () {
    if (biliCur === cur && biliView === "items") dyLoadMore(!!cached);
  });
}

function dyLoadMore(refresh) {
  if (!biliCur || !biliCur.dy) return;
  if (!refresh && !biliCur.hasMore) return;
  if (biliCur.asking) return;
  var tok = "DL" + (++dyLoadSeq);
  biliCur.asking = tok;
  /* refresh：无视缓存里的 cursor，从第一页重拉，回来后整页替换而不是追加 */
  dyLoadWait[tok] = { cur: biliCur, refresh: !!refresh, cursor: refresh ? 0 : (biliCur.cursor || 0) };
  try { Android.dyItemsAsync(String(biliCur.fid), String(refresh ? 0 : (biliCur.cursor || 0)), tok); }
  catch (e) { biliCur.asking = null; }
}

window.dyItemsCb = function (tok, json) {
  var w = dyLoadWait[tok]; delete dyLoadWait[tok];
  if (!w) return;
  var cur = w.cur;
  if (biliCur !== cur || biliView !== "items") return;
  cur.asking = null;
  var r = null;
  try { r = JSON.parse(json); } catch (e) {}
  if (!r || !r.ok) {
    /* 后台刷新失败不打扰：缓存的列表还挂着，照常能看能播 */
    if (w.refresh && cur.list.length) return;
    var box = document.getElementById("biliList");
    if (box && !cur.list.length) box.innerHTML = biliEmpty(r && r.error ? r.error : "加载失败");
    return;
  }
  var list = r.list || [];
  for (var i = 0; i < list.length; i++) { var it = list[i]; it.bvid = it.id; }
  if (w.refresh) {
    cur.list = list;               /* 新第一页整页替换 */
  } else {
    for (var j = 0; j < list.length; j++) cur.list.push(list[j]);
  }
  cur.hasMore = !!r.hasMore;
  cur.cursor = r.cursor || 0;
  /* 只有第一页（cursor 从 0 发起）才写缓存，翻页追加的不落盘 */
  if (w.cursor === 0) dyItemsCacheWrite(cur.fid, list, cur.cursor, cur.hasMore);
  dyRenderItems();
};

function dyRenderItems() {
  var box = document.getElementById("biliList");
  if (!box || !biliCur) return;
  var first = box.getAttribute("data-paint") !== "1";
  box.setAttribute("data-paint", "1");
  box.classList.toggle("animv", first);
  var onBvid = biliCur.bvid || "";
  var h = "";
  if (!biliCur.list.length) h = biliEmpty("这个收藏夹还是空的");
  else h = '<div class="bili-sec">共 ' + biliCur.list.length + ' 个作品</div>';
  for (var i = 0; i < biliCur.list.length; i++) {
    var it = biliCur.list[i];
    var act = it.playable ? ' onclick="dyPlay(' + i + ')"' : ' onclick="dyNote(' + i + ')"';
    var cur = onBvid && it.bvid === onBvid;
    var cov = it.cover
      ? '<img referrerpolicy="no-referrer" src="' + esc(it.cover) + '" alt="" loading="lazy" onerror="this.style.display=\'none\'">'
      : "";
    h += '<div class="bili-v' + (it.playable ? "" : " bili-v-off") + (cur ? " on" : "") + '"' + act +
         (first ? ' style="--i:' + Math.min(i, 8) + '"' : "") + '>' +
         '<div class="bili-vthumb">' + cov +
           '<i class="bili-vdur">' + biliDur(it.duration) + '</i>' +
           (it.playable ? "" : '<i class="bili-vtag">' + esc(it.note || "不可播") + '</i>') +
         '</div>' +
         '<div class="bili-vmain"><b class="bili-vt">' + esc(it.title || it.id) + '</b>' +
         '<small>' + (it.upper ? esc(it.upper) : "未知作者") +
           (cur ? '<i class="bili-now">播放中</i>' : "") + '</small></div>' +
         '</div>';
  }
  if (biliCur.hasMore) h += '<div class="bili-more" onclick="dyLoadMore()">加载更多</div>';
  box.innerHTML = h;
  var t = document.getElementById("biliTitle");
  if (t) t.textContent = biliCur.title || "收藏夹";
}

function dyNote(i) {
  var it = biliCur && biliCur.list[i];
  if (window.toast) toast(it && it.note ? it.note : "这条不能播");
}
function dyShowItems() { biliView = "items"; dyRenderItems(); }

/* ---------------- 播放（复用 B 站播放器 + 本地字幕） ---------------- */
function dyPlay(i) {
  var it = biliCur && biliCur.list[i];
  if (!it) return;
  if (biliView === "player" && biliCur.bvid === it.bvid) {
    var v0 = document.getElementById("biliVideo");
    if (v0 && !v0.error) return;
  }
  if (biliSwitching) return;
  biliSwitching = true;
  var box = document.getElementById("biliList");
  if (box) box.innerHTML = biliSkeleton(1, 64) + '<div class="bili-loadtxt">正在取播放地址…</div>';
  var cur = biliCur;
  biliPaintThen(function () { dyPlayDo(cur, i); });
}

function dyPlayDo(cur, i) {
  var it = cur && cur.list[i];
  if (!it || biliCur !== cur) { biliSwitching = false; return; }
  var tok = "DP" + (++dyPrepSeq);
  dyPrepWait[tok] = { cur: cur, i: i, it: it };
  try { Android.dyPrepareAsync(String(it.id), tok); }
  catch (e) { biliSwitching = false; }
}

window.dyPrepareCb = function (tok, json) {
  var w = dyPrepWait[tok]; delete dyPrepWait[tok];
  if (!w) return;
  var cur = w.cur, it = w.it, i = w.i;
  if (biliCur !== cur) { biliSwitching = false; return; }
  var r = null;
  try { r = JSON.parse(json); } catch (e) {}
  var box = document.getElementById("biliList");
  if (!r || !r.ok) {
    biliSwitching = false;
    biliView = "items";
    if (box) box.innerHTML = biliEmpty(r && r.error ? r.error : "取播放地址失败");
    return;
  }
  biliReleaseVideo();
  cur.bvid = it.bvid || it.id;
  cur.idx = i;
  cur.page = 1; cur.pages = 1;
  biliView = "player";
  /* 单页作品交给 B 站播放器：pages=1 → 不出选集 / 分P / 缓存全集；
     官方字幕 / 缓存由 biliCur.dy 守卫隐藏；本地实时字幕照常可用。 */
  var pr = {
    src: r.src, title: r.title || it.title || "", cover: r.cover || it.cover || "",
    duration: r.duration || it.duration || 0, page: 1, pages: 1,
    qualityName: "", parts: [], upper: r.upper || it.upper || ""
  };
  biliHistoryPush(it, 1, 1);
  var sv = biliHistoryGetTime(cur.bvid, 1);
  /* 抖音作品不能「续播到末尾」：上次播完（或自动连播把整列播到尾）留下的 119/120，
     重进时会被 <video> 夹到片尾，表现就是「一点开进度条就在末尾」。
     只在真正的中段（>3 秒且离结尾还有 5 秒以上）才恢复，其余一律从头。 */
  var dsec = r.duration || it.duration || 0;
  biliPendingSeek = (sv > 3 && (dsec <= 0 || sv < dsec - 5)) ? sv : 0;
  biliPlayerView(pr, it);
  setTimeout(function () { biliSwitching = false; biliScrollToPlayer(); }, 350);
};

/* 首页「最近观看」点抖音条目：bvid 是纯数字 aweme_id，由 biliResume 分发到这里。 */
function dyResume(bvid, pg) {
  if (!dyHas()) { if (window.toast) toast("当前版本还不支持抖音收藏"); return; }
  var rec = null;
  try {
    var arr = JSON.parse(localStorage.getItem("gime.video.history") || "[]") || [];
    if (arr instanceof Array) for (var i = 0; i < arr.length; i++) { if (arr[i] && arr[i].bvid === bvid) { rec = arr[i]; break; } }
  } catch (e) {}
  videoSource = "dy";
  try { localStorage.setItem("gime.video.src", "dy"); } catch (e) {}
  if (typeof goTab === "function") goTab("video");
  if (typeof biliTabRender === "function") biliTabRender();
  var box = document.getElementById("biliList");
  if (!box) {
    var body = document.getElementById("biliBody");
    if (!body) {
      var host = document.getElementById("biliHost");
      if (!host) return;
      host.innerHTML = '<div class="bili-head"><button type="button" class="bili-back" onclick="biliBack()">‹</button>' +
                       '<h2 id="biliTitle">抖音收藏</h2><i></i></div><div class="bili-body" id="biliBody"></div>';
      host.setAttribute("data-mounted", "1");
      body = document.getElementById("biliBody");
    }
    if (!body) return;
    body.innerHTML = '<div id="biliList" class="bili-list"></div>';
    box = document.getElementById("biliList");
  }
  biliCur = { fid: (rec && rec.fid) || "all", title: (rec && rec.folder) || "抖音收藏",
              dy: true, cursor: 0, list: [], hasMore: false, bvid: bvid, idx: -1 };
  biliView = "player";
  if (box) box.innerHTML = biliSkeleton(1, 64) + '<div class="bili-loadtxt">正在取播放地址…</div>';
  biliPendingSeek = 0;
  if (rec) {
    var rt = parseFloat(rec.time) || 0;
    var rd = parseFloat(rec.dur) || 0;
    /* 和收藏夹里点开同一条纪律：停在末尾的续播点不算续播，从头开始 */
    if (rt > 3 && (rd <= 0 || rt < rd - 5)) biliPendingSeek = rt;
  }
  var tok = "DR" + (++dyPrepSeq);
  dyPrepWait[tok] = { cur: biliCur, i: -1, it: { id: bvid, bvid: bvid, title: (rec && rec.title) || "", cover: (rec && rec.cover) || "" } };
  try { Android.dyPrepareAsync(String(bvid), tok); } catch (e) {}
  var t = document.getElementById("biliTitle");
  if (t) t.textContent = biliCur.title;
}