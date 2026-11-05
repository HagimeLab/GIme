/* 哔哩哔哩收藏（v1.1.7 P5）
 *
 * 这一页只做一件事：把「你账号收藏的视频」点开就能看。
 * 三条线画在这里，别的地方都没有：
 *   ① 页面永远拿不到 cookie，也拿不到上游的播放直链；
 *   ② 播放地址只会是 http://127.0.0.1:8766/bili/<hex>.mp4 这种本机回环串；
 *   ③ 全程只读 —— 不投币、不收藏、不发弹幕。
 *
 * 所有 Android.bili* 方法都是同步返回 JSON 字符串，页面侧 parse 一下即可。
 */

var biliState = null;    /* 最近一次 biliStatus() 的结果 */
var biliFolders = [];     /* 收藏夹清单，点进某个夹时拿标题用 */
var biliCur = null;       /* { fid, title, pn, list, hasMore, bvid } */
var biliView = "folders"; /* folders | items | player */

function biliHas() {
  return !!(window.Android && Android.biliStatus);
}

/* 「我的」设置卡里那一行的副标题。列表每次重画都会同步问一次原生，
   所以绑定/退出之后不用手动刷新这一行。 */
function biliSub() {
  if (!biliHas()) return "当前版本不支持";
  try {
    var s = JSON.parse(Android.biliStatus());
    if (s && s.bound) return "已绑定 · " + s.uname;
    return "绑定后可直接看收藏";
  } catch (e) {
    return "绑定后可直接看收藏";
  }
}

function biliOpen() {
  if (!biliHas()) {
    if (window.toast) toast("当前版本还不支持哔哩哔哩收藏");
    return;
  }
  var el = document.getElementById("biliPage");
  el.innerHTML =
    '<div class="fs-head"><button type="button" onclick="biliBack()">‹</button>' +
    '<h2 id="biliTitle">哔哩哔哩收藏</h2><i></i></div>' +
    '<div class="fs-body" id="biliBody"></div>';
  if (openLayers.indexOf(el) < 0) openLayers.push(el);
  el.classList.add("on");
  syncLayerScrim();
  biliView = "folders";
  biliRefresh();
}

/* 返回键分三层退：播放 → 列表 → 收藏夹 → 关页 */
function biliBack() {
  if (biliView === "player") {
    if (biliIsFull()) { biliExitFull(); return; }
    biliStopVideo();
    if (biliCur) biliShowItems();
    return;
  }
  if (biliView === "items") {
    biliShowFolders();
    return;
  }
  biliClose();
}

function biliClose() {
  biliStopVideo();
  var el = document.getElementById("biliPage");
  if (!el) return;
  el.classList.remove("on");
  var i = openLayers.indexOf(el);
  if (i >= 0) openLayers.splice(i, 1);
  syncLayerScrim();
}

/* 离开播放页必须把 <video> 的 src 拔掉：不然回环串还占着一条连接，
   原生侧那张票也要等到 TTL 才回收。 */
function biliStopVideo() {
  biliExitFull();
  var v = document.getElementById("biliVideo");
  if (!v) return;
  try { v.pause(); } catch (e) {}
  v.removeAttribute("src");
  try { v.load(); } catch (e) {}
}

function biliRefresh() {
  var body = document.getElementById("biliBody");
  if (!body) return;
  var s = null;
  try { s = JSON.parse(Android.biliStatus()); } catch (e) {}
  if (!s || !s.ok) {
    body.innerHTML = biliEmpty("读不到绑定状态：" + (s && s.error ? s.error : "未知错误"));
    return;
  }
  biliState = s;
  if (!s.bound) {
    body.innerHTML =
      '<div class="bili-card"><b>还没绑定哔哩哔哩</b>' +
      '<p class="bili-note">绑定后用你自己账号的权限看收藏夹。全程只读，' +
      '不投币、不收藏、不发弹幕。</p>' +
      '<button type="button" class="bili-btn" onclick="biliLogin()">去绑定</button></div>';
    return;
  }
  body.innerHTML =
    '<div class="bili-card bili-user">' +
      (s.face ? '<img class="bili-ava" src="' + esc(s.face) + '" alt="">' : "") +
      '<div class="bili-who"><b>' + esc(s.uname || ("mid " + s.mid)) + '</b>' +
      '<small>已绑定 · 只读</small></div>' +
      '<button type="button" class="bili-btn" onclick="biliLogout()">退出绑定</button>' +
    '</div><div id="biliList"></div>';
  biliShowFolders();
}

function biliLogin() {
  Android.biliLogin();
}

function biliLogout() {
  Android.biliLogout();
}

/* 原生侧登录页回来：成功就重画，失败只提示，不动现有状态 */
window.onBiliLogin = function (okFlag, msg) {
  if (window.toast) toast(msg || (okFlag ? "绑定成功" : "已取消"));
  if (okFlag) biliRefresh();
};

window.onBiliLogout = function () {
  if (window.toast) toast("已退出绑定");
  biliRefresh();
};

function biliShowFolders() {
  biliView = "folders";
  var t = document.getElementById("biliTitle");
  if (t) t.textContent = "哔哩哔哩收藏";
  var box = document.getElementById("biliList");
  if (!box) return;
  box.innerHTML = '<div class="bili-empty">加载中…</div>';
  var r = null;
  try { r = JSON.parse(Android.biliFolders()); } catch (e) {}
  if (!r || !r.ok) {
    box.innerHTML = biliEmpty(r && r.error ? r.error : "收藏夹加载失败");
    return;
  }
  biliFolders = r.folders || [];
  if (!biliFolders.length) {
    box.innerHTML = biliEmpty("这个账号没有收藏夹");
    return;
  }
  var h = "";
  for (var i = 0; i < biliFolders.length; i++) {
    var f = biliFolders[i];
    h += '<div class="row bili-item" onclick="biliOpenFolder(' + i + ')"><span>' +
         esc(f.title) + '<em>' + f.count + ' 个视频</em></span>' +
         '<span class="bili-rt">›</span></div>';
  }
  box.innerHTML = h;
}

function biliOpenFolder(i) {
  var f = biliFolders[i];
  if (!f) return;
  biliCur = { fid: f.mediaId, title: f.title, pn: 0, list: [], hasMore: true, bvid: "" };
  biliView = "items";
  var t = document.getElementById("biliTitle");
  if (t) t.textContent = f.title || "收藏夹";
  var box = document.getElementById("biliList");
  if (box) box.innerHTML = '<div class="bili-empty">加载中…</div>';
  biliLoadMore();
}

function biliLoadMore() {
  if (!biliCur || !biliCur.hasMore) return;
  var pn = biliCur.pn + 1;
  var r = null;
  try { r = JSON.parse(Android.biliItems(String(biliCur.fid), String(pn))); } catch (e) {}
  if (!r || !r.ok) {
    biliCur.hasMore = false;
    if (!biliCur.list.length) {
      var box = document.getElementById("biliList");
      if (box) box.innerHTML = biliEmpty(r && r.error ? r.error : "收藏夹加载失败");
    }
    return;
  }
  biliCur.pn = pn;
  biliCur.hasMore = !!r.hasMore;
  var list = r.list || [];
  for (var i = 0; i < list.length; i++) biliCur.list.push(list[i]);
  biliRenderItems();
}

function biliRenderItems() {
  var box = document.getElementById("biliList");
  if (!box || !biliCur) return;
  var h = "";
  if (!biliCur.list.length) h = biliEmpty("这个收藏夹还是空的");
  for (var i = 0; i < biliCur.list.length; i++) {
    var it = biliCur.list[i];
    var act = it.playable
      ? ' onclick="biliPlay(' + i + ')"'
      : ' onclick="biliNote(' + i + ')"';
    h += '<div class="row bili-item' + (it.playable ? "" : " bili-off") + '"' + act + '><span>' +
         esc(it.title || it.bvid) +
         '<em>' + (it.upper ? esc(it.upper) + " · " : "") + biliDur(it.duration) +
         (it.playable ? "" : " · " + esc(it.note || "不可播")) + '</em></span>' +
         '<span class="bili-rt">›</span></div>';
  }
  if (biliCur.hasMore) {
    h += '<div class="bili-more" onclick="biliLoadMore()">加载更多</div>';
  }
  box.innerHTML = h;
  var t = document.getElementById("biliTitle");
  if (t) t.textContent = biliCur.title || "收藏夹";
}

function biliNote(i) {
  var it = biliCur && biliCur.list[i];
  if (window.toast) toast(it && it.note ? it.note : "这条不能播");
}

/* 从播放页退回列表：列表数据还在内存里，只重画，别再打一次接口。 */
function biliShowItems() {
  biliView = "items";
  biliRenderItems();
}

function biliPlay(i) {
  var it = biliCur && biliCur.list[i];
  if (!it) return;
  biliCur.bvid = it.bvid;
  biliCur.idx = i;
  biliView = "player";
  var box = document.getElementById("biliList");
  if (box) box.innerHTML = '<div class="bili-empty">正在取播放地址…</div>';
  var r = null;
  try { r = JSON.parse(Android.biliPrepare(it.bvid, "1")); } catch (e) {}
  if (!r || !r.ok) {
    biliView = "items";
    if (box) box.innerHTML = biliEmpty(r && r.error ? r.error : "取播放地址失败");
    return;
  }
  biliPlayerView(r, it);
}

function biliPlayPage(page) {
  var bvid = biliCur && biliCur.bvid;
  if (!bvid) return;
  var r = null;
  try { r = JSON.parse(Android.biliPrepare(bvid, String(page))); } catch (e) {}
  if (!r || !r.ok) {
    biliView = "items";
    var box = document.getElementById("biliList");
    if (box) box.innerHTML = biliEmpty(r && r.error ? r.error : "切换分 P 失败");
    return;
  }
  biliPlayerView(r, null);
}

function biliPlayerView(r, it) {
  var box = document.getElementById("biliList");
  if (!box) return;
  var poster = (it && it.cover) ? it.cover : "";
  if (biliCur) { biliCur.page = r.page; biliCur.pages = r.pages; }
  var h = '<div class="bili-player"><video id="biliVideo" playsinline preload="metadata"' +
          (poster ? ' poster="' + esc(poster) + '"' : "") +
          ' src="' + esc(r.src) + '"></video>' +
          '<div class="bili-ctl" id="biliCtl">' +
            '<button type="button" class="bili-cb" onclick="biliEp(-1)" title="上一集">⏮</button>' +
            '<button type="button" class="bili-cb" id="biliPlayBtn" onclick="biliPlayPause()">▶</button>' +
            '<span class="bili-time" id="biliTime">0:00 / 0:00</span>' +
            '<input type="range" class="bili-seek" id="biliSeek" min="0" max="1000" value="0" oninput="biliSeekTo(this.value)">' +
            '<button type="button" class="bili-cb" onclick="biliEp(1)" title="下一集">⏭</button>' +
            '<button type="button" class="bili-cb" id="biliMuteBtn" onclick="biliMute()">🔊</button>' +
            '<button type="button" class="bili-cb" id="biliFsBtn" onclick="biliToggleFull()" title="全屏">⛶</button>' +
          '</div>' +
          '<button type="button" class="bili-fs-exit" onclick="biliToggleFull()">退出全屏</button></div>' +
          '<div class="bili-meta"><b>' + esc(r.title || (it && it.title) || "") + '</b>' +
          '<small>' + esc(r.part || "") + ' · P' + r.page + '/' + r.pages +
          (r.qualityName ? ' · ' + esc(r.qualityName) : "") +
          (r.duration ? ' · ' + biliDur(r.duration) : "") + '</small></div>';
  if (r.pages > 1) {
    h += '<div class="bili-pages">';
    for (var p = 1; p <= r.pages; p++) {
      h += '<button type="button" class="bili-pg' + (p === r.page ? " on" : "") +
           '" onclick="biliPlayPage(' + p + ')">P' + p + '</button>';
    }
    h += "</div>";
  }
  box.innerHTML = h;
  var v = document.getElementById("biliVideo");
  if (v) {
    try { v.load(); } catch (e) {}
    v.addEventListener("timeupdate", biliSyncTime);
    v.addEventListener("loadedmetadata", function () { biliSyncTime(); biliSizeVideo(); });
    v.addEventListener("durationchange", biliSyncTime);
    v.addEventListener("play", biliShowCtl);
    v.addEventListener("pause", biliShowCtl);
    v.addEventListener("click", biliToggleCtl);
  }
  biliSyncTime();
  biliShowCtl();
  biliSizeVideo();
}

/* —— 自制控制条：压在视频底部（原来原生 controls 那一排的位置） —— */
var biliHideT = null;

function biliShowCtl() {
  var c = document.getElementById("biliCtl");
  if (!c) return;
  c.classList.remove("hide");
  if (biliHideT) { clearTimeout(biliHideT); biliHideT = null; }
  var v = document.getElementById("biliVideo");
  if (v && !v.paused) {
    biliHideT = setTimeout(function () {
      var v2 = document.getElementById("biliVideo");
      var c2 = document.getElementById("biliCtl");
      if (c2 && v2 && !v2.paused) c2.classList.add("hide");
    }, 3200);
  }
}

function biliToggleCtl() {
  var c = document.getElementById("biliCtl");
  if (!c) return;
  if (c.classList.contains("hide")) { biliShowCtl(); return; }
  if (biliHideT) { clearTimeout(biliHideT); biliHideT = null; }
  c.classList.add("hide");
}

function biliSyncTime() {
  var v = document.getElementById("biliVideo");
  if (!v) return;
  var d = v.duration || 0;
  var t = v.currentTime || 0;
  var tm = document.getElementById("biliTime");
  if (tm) tm.textContent = biliDur(Math.floor(t)) + " / " + biliDur(Math.floor(d));
  var sk = document.getElementById("biliSeek");
  if (sk && d > 0 && !sk.dataset.drag) sk.value = String(Math.round(t / d * 1000));
  biliSetPlayIcon(!v.paused);
  var mb = document.getElementById("biliMuteBtn");
  if (mb) mb.textContent = (v.muted || v.volume === 0) ? "🔇" : "🔊";
}

function biliSeekTo(val) {
  var v = document.getElementById("biliVideo");
  var sk = document.getElementById("biliSeek");
  if (!v || !v.duration) return;
  if (sk) sk.dataset.drag = "1";
  v.currentTime = v.duration * (parseInt(val, 10) || 0) / 1000;
  if (sk) setTimeout(function () { delete sk.dataset.drag; }, 400);
}

function biliPlayPause() {
  var v = document.getElementById("biliVideo");
  if (!v) return;
  if (v.paused) { try { v.play(); } catch (e) {} } else { try { v.pause(); } catch (e) {} }
  biliShowCtl();
}

function biliSetPlayIcon(playing) {
  var b = document.getElementById("biliPlayBtn");
  if (b) b.textContent = playing ? "❚❚" : "▶";
}

function biliMute() {
  var v = document.getElementById("biliVideo");
  if (!v) return;
  v.muted = !v.muted;
  biliSyncTime();
  biliShowCtl();
}

/* 上一集/下一集：多 P 视频在分 P 里走（到头就提示，不跨视频）；
   单 P 视频（收藏夹里绝大多数）顺着收藏夹找上/下一个能播的。 */
function biliEp(d) {
  if (!biliCur) return;
  var pg = biliCur.page || 1;
  var tp = biliCur.pages || 1;
  if (tp > 1) {
    var np = pg + d;
    if (np >= 1 && np <= tp) { biliPlayPage(np); return; }
    if (window.toast) toast(d > 0 ? "已经是最后一集了" : "已经是第一集了");
    return;
  }
  var i = (biliCur.idx == null ? -1 : biliCur.idx) + d;
  var list = biliCur.list || [];
  for (; i >= 0 && i < list.length; i += d) {
    if (list[i] && list[i].playable) { biliPlay(i); return; }
  }
  if (window.toast) toast(d > 0 ? "已经是最后一个了" : "已经是第一个了");
}

/* 全屏：不动原生旋转，整页铺黑 + 竖屏时把 <video> 转 90°，
   手机横过来就是正常横屏全屏，也躲开了 Activity 重建丢状态。 */
function biliIsFull() {
  var p = document.getElementById("biliPage");
  return !!(p && p.classList.contains("bili-full"));
}

function biliEnterFull() {
  var p = document.getElementById("biliPage");
  if (!p) return;
  p.classList.add("bili-full");
  biliSizeVideo();
  var b = document.querySelector("#biliList .bili-fs-btn");
  if (b) b.textContent = "退出全屏";
}

function biliExitFull() {
  var p = document.getElementById("biliPage");
  if (p) p.classList.remove("bili-full");
  var v = document.getElementById("biliVideo");
  if (v) { v.style.width = ""; v.style.height = ""; v.style.left = ""; v.style.top = ""; v.style.transform = ""; }
  var c = document.getElementById("biliCtl");
  if (c) { c.style.top = ""; c.style.left = ""; c.style.right = ""; c.style.width = ""; }
  var b = document.querySelector("#biliList .bili-fs-btn");
  if (b) b.textContent = "全屏";
}

function biliToggleFull() {
  if (biliIsFull()) biliExitFull(); else biliEnterFull();
}

/* 全屏布局：按视频真实比例算出画面大小，控制条紧贴在画面正下方，
   整块（画面 + 条）一起居中；不转屏、不动原生旋转。 */
function biliSizeVideo() {
  var v = document.getElementById("biliVideo");
  if (!v) return;
  var c = document.getElementById("biliCtl");
  if (!biliIsFull()) {
    v.style.width = ""; v.style.height = ""; v.style.left = ""; v.style.top = ""; v.style.transform = "";
    if (c) { c.style.top = ""; c.style.left = ""; c.style.right = ""; c.style.width = ""; }
    return;
  }
  var W = window.innerWidth;
  var H = window.innerHeight;
  var bh = c ? (c.offsetHeight || 0) : 0;
  if (!bh) bh = 46;
  var aw = W;
  var ah = Math.max(60, H - bh - 8);
  var vw = v.videoWidth || 16;
  var vh = v.videoHeight || 9;
  var scale = Math.min(aw / vw, ah / vh);
  var w = Math.round(vw * scale);
  var h = Math.round(vh * scale);
  var top = Math.max(0, Math.round((ah - h) / 2)) + 4;
  var left = Math.round((W - w) / 2);
  v.style.width = w + "px";
  v.style.height = h + "px";
  v.style.left = left + "px";
  v.style.top = top + "px";
  v.style.transform = "none";
  if (c) {
    c.style.top = (top + h) + "px";
    c.style.left = left + "px";
    c.style.right = "auto";
    c.style.width = w + "px";
  }
}

window.addEventListener("resize", function () {
  if (biliIsFull()) biliSizeVideo();
});
window.addEventListener("orientationchange", function () {
  setTimeout(function () { if (biliIsFull()) biliSizeVideo(); }, 120);
});

function biliDur(sec) {
  sec = parseInt(sec, 10);
  if (!sec || sec < 0) return "00:00";
  var m = Math.floor(sec / 60);
  var s = sec % 60;
  if (m >= 60) {
    var hh = Math.floor(m / 60);
    m = m % 60;
    return hh + ":" + (m < 10 ? "0" : "") + m + ":" + (s < 10 ? "0" : "") + s;
  }
  return m + ":" + (s < 10 ? "0" : "") + s;
}

function biliEmpty(msg) {
  return '<div class="bili-empty">' + esc(msg) + "</div>";
}
