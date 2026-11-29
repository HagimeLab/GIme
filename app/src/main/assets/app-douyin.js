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

/* 当前视频来源：bili | dy | local，记在本机，下次进视频 tab 沿用。 */
var videoSource = (function () {
  try {
    var s = localStorage.getItem("gime.video.src");
    return (s === "dy" || s === "local") ? s : "bili";
  } catch (e) { return "bili"; }
})();

/* 来源条：B 站 / 抖音 / 本地 三个按钮，active 那个点亮。三条刷新链路共用这一份。 */
function videoSrcBar(active) {
  return '<div class="bili-srcbar">' +
    '<button type="button" class="' + (active === "bili" ? "on" : "") + '" onclick="videoPickSrc(\'bili\')">哔哩哔哩</button>' +
    '<button type="button" class="' + (active === "dy" ? "on" : "") + '" onclick="videoPickSrc(\'dy\')">抖音</button>' +
    '<button type="button" class="' + (active === "local" ? "on" : "") + '" onclick="videoPickSrc(\'local\')">本地</button>' +
    "</div>";
}

function videoPickSrc(src) {
  if (src === videoSource) return;
  try { biliStopVideo(); } catch (e) {}
  videoSource = src;
  try { localStorage.setItem("gime.video.src", src); } catch (e) {}
  /* 换来源：上一来源还在跑的合集抓取一起收掉 */
  try { dyMixNav(true); } catch (e) {}
  biliView = "folders";
  biliCur = null;
  /* 未绑定 / 出错态的刷新不会改顶部标题：先归位成通用名，避免残留上一来源的名字 */
  var vt = document.getElementById("biliTitle");
  if (vt) vt.textContent = "视频收藏";
  if (src === "dy") { dyPrewarmNow(); dyRefresh(); }
  else if (src === "local") lvRefresh();
  else biliRefresh();
}

/* 抖音那条链路（收藏夹/合集/作品）全部跑在一个 WebView 里，第一次用它要现场加载
   douyin.com 再等页面钩子就绪，冷启动 3~5 秒——这就是「点进合集半天没反应」的主因。
   所以只要用户切到抖音来源、或者已经在浏览抖音列表，就提前把这个 Worker 拉起来。 */
function dyPrewarmNow() {
  try { if (window.Android && Android.dyPrewarm) Android.dyPrewarm(); } catch (e) {}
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
    '</div>' + dySegBar() + '<div id="biliJobs" class="bili-jobs"></div>' +
    '<div id="biliList" class="bili-list"></div>';
  if (dyTabMode === "mix") dyShowMixes(); else dyShowFolders();
  /* 字幕队列状态条：抖音与 B 站同一套（暂停/继续、还剩几集等待识别）。
     不挂这块的话，队列是在跑的还是停着的，在抖音这一侧完全看不见。 */
  try { biliJobsPoll(); } catch (e) {}
}

/* 收藏夹 / 合集 两栏：抖音收藏页在 App 里也是这么分）
   切换只重画列表，不重新拉绑定状态。 */
var dyTabMode = "collects";

function dySegBar() {
  return '<div class="dy-seg">' +
    '<button type="button" class="' + (dyTabMode === "collects" ? "on" : "") + '" onclick="dyTabPick(\'collects\')">收藏夹</button>' +
    '<button type="button" class="' + (dyTabMode === "mix" ? "on" : "") + '" onclick="dyTabPick(\'mix\')">合集</button>' +
    '</div>';
}

function dySegSync() {
  /* 直接重画分段条，而不是逐个加/去 .on。
     2026-11-27 真机实测：只改 class 时 WebView 有时不重绘——切换后内容已经换成合集骨架，
     分段条却还高亮着「收藏夹」，过几秒才追上来。换节点必定重绘，代价只有两个按钮。 */
  var bar = document.querySelector(".dy-seg");
  if (!bar) return;
  var onIdx = -1;
  var bs = bar.querySelectorAll("button");
  for (var i = 0; i < bs.length; i++) if (bs[i].classList.contains("on")) { onIdx = i; break; }
  var wantIdx = dyTabMode === "mix" ? 1 : 0;
  if (onIdx === wantIdx) return;
  bar.outerHTML = dySegBar();
}

function dyTabPick(m) {
  if (m === dyTabMode) return;
  if (m === "mix") dyGoMixes(); else dyGoCollects();
}

/* 供返回键等其他脚本调用：切栏 + 同步分段条 + 重画，三件事一起做。
   只给 dyTabMode 赋值而不重画分段条，会出现「内容已是收藏夹、按钮还亮着合集」。 */
function dyGoCollects() {
  dyTabMode = "collects";
  dySegSync();
  dyShowFolders();
}

function dyGoMixes() {
  dyTabMode = "mix";
  dySegSync();
  dyShowMixes();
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
/* 页面级补发只该补「偶发」的（超时、断连、空回包）。签名/方法类错误原生那边已经
   重试过三轮，页面再补发只会抬高风控触发率——这类错误需要的是刷新签名页，不是重发。 */
function dyJsRetryable(s) {
  s = String(s || "");
  return !(s.indexOf("Sign") >= 0 || s.indexOf("Signature") >= 0 || s.indexOf("405") >= 0
        || s.indexOf("Unsupported") >= 0 || s.indexOf("Method Not Allowed") >= 0
        || s.indexOf("登录态") >= 0 || s.indexOf("重新绑定") >= 0);
}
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
  dyMixes = []; dyMixListAt = 0;
  try { localStorage.removeItem(DY_FOLDER_CACHE_KEY); } catch (e) {}
  /* 作品列表 / 合集选集的首页缓存按收藏夹、合集分键，退出或换绑时一并清掉 */
  try {
    var kill = [];
    for (var i = 0; i < localStorage.length; i++) {
      var k = localStorage.key(i);
      if (k && (k.indexOf(DY_ITEMS_CACHE_PREFIX) === 0 || k.indexOf(DY_MIX_CACHE_PREFIX) === 0)) kill.push(k);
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

/* ---------------- 合集选集首页缓存（秒开） ----------------
   合集那笔接口更重（实测单页回包 0.5~1.6MB），第一次进要等好几秒才看得见选集。
   所以把最近一次的前 40 集连标题/时长一起落本机，再进同一个合先把这 40 行秒画出来，
   后台再拉新第一页原地修补——和收藏夹那套 SWR 同理，只是合集变动少，TTL 放到 30 分钟。 */
var DY_MIX_CACHE_PREFIX = "gime.dy.mix.v1.";
var DY_MIX_CACHE_TTL = 30 * 60 * 1000;
var DY_MIX_CACHE_ROWS = 60;

function dyMixSlim(it) {
  return { id: it.id, bvid: it.bvid || it.id, title: it.title || "", duration: it.duration || 0,
           cover: it.cover || "", upper: it.upper || "", playable: !!it.playable, note: it.note || "" };
}

function dyMixCacheRead(mixId) {
  if (!mixId) return null;
  try {
    var o = JSON.parse(localStorage.getItem(DY_MIX_CACHE_PREFIX + mixId) || "null");
    if (!o || !Array.isArray(o.list) || !o.list.length) return null;
    if (!o.at || Date.now() - o.at > DY_MIX_CACHE_TTL) return null;
    var arr = o.list;
    /* 数组上挂两个只读标记：complete=这份缓存是整册（没有下一页），at=落盘时间 */
    arr.complete = !!o.complete;
    arr.at = o.at;
    return arr;
  } catch (e) { return null; }
}

function dyMixCacheWrite(cur) {
  if (!cur || !cur.mixId || !cur.list || !cur.list.length) return;
  /* 跳集后 list 只是中间那一段，前缀语义已经不对了：不覆盖整册缓存 */
  if (cur.base) return;
  try {
    localStorage.setItem(DY_MIX_CACHE_PREFIX + cur.mixId, JSON.stringify({
      at: Date.now(), complete: !cur.hasMore,
      list: cur.list.slice(0, DY_MIX_CACHE_ROWS).map(dyMixSlim)
    }));
  } catch (e) {}
}

/* 后台刷新回来时只改行文字，不重建 DOM：滚动位置、已展开状态都不动 */
function dyEpPatch(cur) {
  var rows = document.querySelectorAll("#biliList .bili-ep");
  var list = (cur && cur.list) || [];
  if (!rows.length) { dyRenderItems(); return; }
  if (rows.length > list.length) { dyRenderItems(); return; }
  var n = Math.min(rows.length, list.length);
  for (var i = 0; i < n; i++) {
    var it = list[i] || {};
    var t = rows[i].querySelector(".ep-t");
    if (t) t.textContent = it.title || it.id || ("作品 " + (i + 1));
    var d = rows[i].querySelector(".ep-seen");
    if (d) d.textContent = it.duration ? biliDur(it.duration) : "";
  }
  if (list.length > rows.length) dyEpAppend(rows.length);
  var lbl = document.querySelector("#biliList .bili-eptog b");
  if (lbl) {
    var base = cur.base || 0;
    lbl.textContent = "P" + (cur.page || 1) + " / " + (cur.hasMore ? "已载 " : "共 ")
      + (base + list.length) + " 集";
  }
}

function dyShowFolders() {
  dyMixNav(true);
  /* 恢复会话/解绑后直接进列表时，别摆一句死胡同空文案：回 dyRefresh 摆绑定入口 */
  if (!dyState || !dyState.bound) { dyRefresh(); return; }
  dyPrewarmNow();
  if (dyTabMode === "mix") { dyShowMixes(); return; }
  dySegSync();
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
    /* 首屏失败别把「加载失败」钉在屏幕上：抖音这类列表偶发一次超时很常见，
       静默重发两轮（1.5s / 3s）再报错。 */
    var tries = w.tries || 0;
    if (tries < 1 && dyJsRetryable(r && r.error)) {
      w.tries = tries + 1;
      box.innerHTML = biliSkeleton(3, 74) +
        '<div class="bili-loadtxt">加载失败，正在重试…</div>';
      var tok2 = "DC" + (++dyCollectSeq);
      dyCollectWait[tok2] = w;
      setTimeout(function () {
        if (!dyCollectWait[tok2] || biliView !== "folders") return;
        try { Android.dyCollectsAsync("0", tok2); } catch (e) { delete dyCollectWait[tok2]; }
      }, 1500);
      return;
    }
    box.innerHTML = biliEmpty(r && r.error ? r.error : "收藏夹加载失败") +
      '<div class="bili-more" onclick="dyRefresh()">重试</div>';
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

/* ---------------- 收藏的合集（收藏页「合集」栏） ----------------
   接口：mix/listcollection（收藏的合集）→ mix/aweme（合集内作品）。
   作品形状与收藏条目一致，直接复用 dyRenderItems / dyPlay / 连播。 */
var dyMixes = [], dyMixSeq = 0, dyMixWait = {}, dyMixListAt = 0;

function dyShowMixes() {
  /* 离开合集：把没抓完的页当场停掉，别让它在后台继续吞流量 */
  dyMixNav(true);
  if (!dyState || !dyState.bound) { dyRefresh(); return; }
  /* 点到「合集」这一栏时就把帧内传输层拉起来：等会儿进合集不用再等 WebView 冷启动 */
  dyPrewarmNow();
  dySegSync();
  biliView = "mixlist";
  var t = document.getElementById("biliTitle");
  if (t) t.textContent = "收藏的合集";
  biliTitleFlash();
  var box = document.getElementById("biliList");
  if (!box) return;
  /* 刚从某个合集里退回来、或者在两个合集之间来回：列表本身没变化，直接画回内存里的那几行，
     既不闪骨架也不再发一次 57KB 的请求。十分钟内的列表就当作新的。 */
  if (dyMixes.length && Date.now() - dyMixListAt < 10 * 60 * 1000) {
    box.removeAttribute("data-paint");
    dyRenderMixes(true);
    dyMixPrefetch();
    return;
  }
  dyMixes = [];
  box.removeAttribute("data-paint");
  box.innerHTML = biliSkeleton(3, 74);
  biliPaintThen(function () { dyMixesFetch(box); });
}

/* 合集列表整页失败后的手工重试：清掉内存里的旧列表再进一次，
   否则 dyShowMixes 会认为「十分钟内的列表还是新的」直接复用空数据。 */
function dyMixesReload() {
  dyMixes = []; dyMixListAt = 0;
  dyShowMixes();
}
function dyMixesFetch(box) {
  if (biliView !== "mixlist" || !box || !document.body.contains(box)) return;
  var tok = "DM" + (++dyMixSeq);
  dyMixWait[tok] = { box: box, cursor: 0, append: false };
  try { Android.dyMixesAsync("0", tok); }
  catch (e) { box.innerHTML = biliEmpty("合集加载失败"); }
}

function dyMixesMore() {
  var box = document.getElementById("biliList");
  if (!box || biliView !== "mixlist") return;
  var tok = "DM" + (++dyMixSeq);
  dyMixWait[tok] = { box: box, cursor: dyMixCursor, append: true };
  try { Android.dyMixesAsync(String(dyMixCursor), tok); }
  catch (e) {}
}

var dyMixCursor = 0, dyMixHasMore = false;

window.dyMixesCb = function (tok, json) {
  var w = dyMixWait[tok]; delete dyMixWait[tok];
  if (!w) return;
  var box = w.box;
  if (!box || !document.body.contains(box) || biliView !== "mixlist") return;
  var r = null;
  try { r = JSON.parse(json); } catch (e) {}
  if (!r || !r.ok) {
    /* 首屏（非追加）同样静默重试两轮；追加失败只弹一句，已加载的合集列表不撤。 */
    var triesM = w.tries || 0;
    if (!w.append && triesM < 1 && dyJsRetryable(r && r.error)) {
      w.tries = triesM + 1;
      box.innerHTML = biliSkeleton(3, 74) +
        '<div class="bili-loadtxt">加载失败，正在重试…</div>';
      var tok2 = "DM" + (++dyMixSeq);
      dyMixWait[tok2] = w;
      setTimeout(function () {
        if (!dyMixWait[tok2] || biliView !== "mixlist") return;
        try { Android.dyMixesAsync("0", tok2); } catch (e) { delete dyMixWait[tok2]; }
      }, 1500);
      return;
    }
    if (!w.append) {
      box.innerHTML = biliEmpty(r && r.error ? r.error : "合集加载失败") +
        '<div class="bili-more" onclick="dyMixesReload()">重试</div>';
    } else if (window.toast) toast(r && r.error ? r.error : "加载更多失败");
    return;
  }
  var list = r.mixes || [];
  if (w.append) {
    for (var j = 0; j < list.length; j++) dyMixes.push(list[j]);
  } else {
    dyMixes = list;
    box.removeAttribute("data-paint");
  }
  dyMixHasMore = !!r.hasMore;
  dyMixCursor = r.cursor || 0;
  if (!w.append) dyMixListAt = Date.now();
  dyRenderMixes(box.getAttribute("data-paint") !== "1");
  /* 合集列出来了就等于用户随时会点进去——趁他看列表这几秒，先把前两个合集的第一页
     悄悄取回来落到本机缓存。等真点进去时那 1.4MB 已经在手上，直接秒开。 */
  if (!w.append) dyMixPrefetch();
};

/* 预取「合集」栏里前两个合集的第一页（只取数据、不动界面）。
   合集接口一次 1.4MB、低端机上要好几秒，空等的这几秒正好拿来做这件事。 */
var dyMixPrefetching = {};
function dyMixPrefetch() {
  /* 正开着某个合集时不预取：那会儿用户马上要看的正是那一页，两条 1.4MB 抢带宽只会更慢。 */
  if (biliCur && biliCur.mixId) return;
  /* 只预取第一个合集：每个合集单页 1.4MB，多预几个就是十几 MB 白花 */
  var cap = 1;
  for (var i = 0; i < Math.min(cap, dyMixes.length); i++) {
    (function (idx) {
      var m = dyMixes[idx];
      if (!m || !m.id) return;
      if (dyMixPrefetching[m.id]) return;
      if (dyMixCacheRead(m.id)) return;      /* 已经有缓存，不用再花这一笔 */
      dyMixPrefetching[m.id] = 1;
      setTimeout(function () {
        if (dyMixPrefetching[m.id] !== 1) return;
        if (biliCur && biliCur.mixId) { dyMixPrefetching[m.id] = 0; return; }
        var tok = "DX" + (++dyLoadSeq);
        /* 影子 cur：只用来落地缓存，不参与 biliCur / 视图渲染 */
        var ghost = { fid: "mix:" + m.id, mixId: String(m.id), title: m.title || "合集",
                      dy: true, cursor: 0, list: [], hasMore: true, ghost: true };
        dyLoadWait[tok] = { cur: ghost, refresh: true, cursor: 0 };
        try { Android.dyMixItemsAsync(String(m.id), "0", tok); }
        catch (e) { dyMixPrefetching[m.id] = 0; }
      }, 600 + idx * 900);
    })(i);
  }
}

function dyRenderMixes(first) {
  var box = document.getElementById("biliList");
  if (!box || biliView !== "mixlist") return;
  box.setAttribute("data-paint", "1");
  box.classList.toggle("animv", first);
  var h = "";
  if (!dyMixes.length) {
    h = biliEmpty("还没有收藏的合集");
  } else {
    h = '<div class="bili-sec">共 ' + dyMixes.length + ' 个合集</div>';
    for (var i = 0; i < dyMixes.length; i++) {
      var m = dyMixes[i];
      var cov = m.cover
        ? '<img class="bili-fcover" referrerpolicy="no-referrer" src="' + esc(m.cover) + '" alt="" loading="lazy" onerror="this.style.display=\'none\'">'
        : '<span class="bili-fbadge">' + esc((m.title || "合").charAt(0)) + '</span>';
      h += '<div class="bili-folder" onclick="dyOpenMix(' + i + ')"' + (first ? ' style="--i:' + Math.min(i, 8) + '"' : "") + '>' +
           cov +
           '<span class="bili-fmain"><b>' + esc(m.title || "合集") + '</b><small>' +
             '共 ' + esc(String(m.count || 0)) + ' 集' + (m.upper ? ' · ' + esc(m.upper) : "") + '</small></span>' +
           '<span class="bili-rt">›</span></div>';
    }
    if (dyMixHasMore) h += '<div class="bili-more" onclick="dyMixesMore()">加载更多</div>';
  }
  box.innerHTML = h;
  var t = document.getElementById("biliTitle");
  if (t) t.textContent = "收藏的合集";
}

function dyOpenMix(i) {
  var m = dyMixes[i];
  if (!m) return;
  dyPrewarmNow();
  /* 换合集：旧合集未完成的抓取作废；不 abort 预取，预取可能正是这个合集的首屏 */
  dyMixNav(false);
  biliCur = { fid: "mix:" + m.id, mixId: String(m.id), title: m.title || "合集",
              dy: true, cursor: 0, list: [], hasMore: true, bvid: "", idx: -1,
              page: 1, base: 0, gen: dyMixGen };
  biliView = "items";
  var t = document.getElementById("biliTitle");
  if (t) t.textContent = biliCur.title;
  biliTitleFlash();
  var box = document.getElementById("biliList");
  /* 秒开：这份合集上次看过就先把那几十行直接画出来（本地缓存，不再等 1MB 的接口），
     同时后台拉新第一页原地修补，拉全的流程不变。 */
  var cached = dyMixCacheRead(m.id);
  var full = !!(cached && cached.complete && Date.now() - (cached.at || 0) < 10 * 60 * 1000);
  if (cached) {
    biliCur.list = cached;
    biliCur.hasMore = !cached.complete;
    if (box) box.removeAttribute("data-paint");
    dyRenderItems();
    /* 缓存已经是整册（整册都在、十分钟内）就一个请求都不发：
       点进去看到的就是完整选集，这才叫一次性加载完。 */
    if (full) return;
  } else if (box) {
    box.removeAttribute("data-paint");
    box.innerHTML = biliSkeleton(3, 96);
  }
  var cur = biliCur;
  cur.mixTail = cached || null;
  /* 预取还在飞就先等它几百毫秒：等到了直接用缓存开画，就别再白发一次同样的 1.4MB 请求；
     等不到（或预取失败）再自己开抓。 */
  var waitTries = 0;
  function kick() {
    if (biliCur !== cur || biliView !== "items") return;
    if (!dyMixCacheRead(m.id) && dyMixPrefetching[m.id] === 1 && waitTries < 12) {
      waitTries++;
      setTimeout(kick, 400);
      return;
    }
    var c2 = dyMixCacheRead(m.id);
    if (!cached && c2) {
      biliCur.list = c2;
      biliCur.mixTail = c2;
      var b2 = document.getElementById("biliList");
      if (b2) b2.removeAttribute("data-paint");
      dyRenderItems();
    }
    dyMixCrawlStart(cur);
  }
  biliPaintThen(kick);
}

/* ---------------- 收藏条目（cursor 翻页） ---------------- */
function dyOpenFolder(i) {
  if (!dyState || !dyState.bound) { dyRefresh(); return; }
  dyPrewarmNow();
  dyMixNav(true);   /* 从合集切到收藏夹条目，合集的续抓一并作废 */
  /* 进的是收藏夹里的条目：分段条必须归到「收藏夹」，否则标题变了、按钮还亮着「合集」
     （从合集里返回后直接点收藏夹条目就会撞上）。 */
  if (dyTabMode !== "collects") { dyTabMode = "collects"; dySegSync(); }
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
  try {
    if (biliCur.mixId) Android.dyMixItemsAsync(String(biliCur.mixId), String(refresh ? 0 : (biliCur.cursor || 0)), tok);
    else Android.dyItemsAsync(String(biliCur.fid), String(refresh ? 0 : (biliCur.cursor || 0)), tok);
  }
  catch (e) { biliCur.asking = null; }
}

window.dyItemsCb = function (tok, json) { dyItemsApply(tok, json); };
window.dyMixItemsCb = function (tok, json) { dyItemsApply(tok, json); };

/* 收藏夹条目与合集条目回包形状一致（aweme_list），共用这份落地逻辑。 */
function dyItemsApply(tok, json) {
  var w = dyLoadWait[tok]; delete dyLoadWait[tok];
  if (!w) return;
  var cur = w.cur;
  /* 合集并行抓页回来的那一页；代次已经变了（换了合集/离开页面）就直接丢 */
  if (w.mixPage !== undefined) {
    if (!cur.crawl || cur.gen !== w.gen || cur.gen !== dyMixGen) {
      if (cur.crawl) cur.crawl.inflight = Math.max(0, cur.crawl.inflight - 1);
      return;
    }
    var pr = null;
    try { pr = JSON.parse(json); } catch (e) {}
    dyMixPageApply(cur, w.mixPage, pr);
    return;
  }
  /* 影子请求（合集预取）：只落缓存、不碰界面。一页一页接着拉，
     直到 hasMore 为 false 或攒够 3 页（45 集）——这样点进去就是整册，不用再等。 */
  if (cur.ghost) {
    var g = null;
    try { g = JSON.parse(json); } catch (e) {}
    if (!g || !g.ok) { dyMixPrefetching[cur.mixId] = 0; return; }
    var gl = g.list || [];
    for (var gi = 0; gi < gl.length; gi++) gl[gi].bvid = gl[gi].id;
    cur.list = (cur.list || []).concat(gl);
    cur.hasMore = !!g.hasMore || gl.length >= DY_MIX_STRIDE;   /* 满页不信 has_more=0 */
    cur.cursor = cur.list.length;
    cur.ghostPages = (cur.ghostPages || 0) + 1;
    /* 每落一页就写缓存：点进去的人能立刻拿第一页当首屏种子，
       不必等整册预取完，也不会再重复发同一页（预取见 biliCur 已开就会停链）。 */
    dyMixCacheWrite(cur);
    if (cur.hasMore && cur.ghostPages < dyMixPrefetchPages() && !(biliCur && biliCur.mixId)) {
      var tok2 = "DX" + (++dyLoadSeq);
      dyLoadWait[tok2] = { cur: cur, refresh: false, cursor: cur.cursor };
      try { Android.dyMixItemsAsync(String(cur.mixId), String(cur.cursor), tok2); }
      catch (e) { dyMixPrefetching[cur.mixId] = 0; }
      return;
    }
    dyMixPrefetching[cur.mixId] = 0;
    dyMixCacheWrite(cur);
    return;
  }
  /* 播放页里点「加载更多」也要能落地：那会儿 biliView 是 player，
     新拉回来的作品直接追加到选集行尾，不能整块重画（会把正在放的视频重开）。 */
  var playing = biliView === "player" && !!cur.mixId;
  if (biliCur !== cur || (biliView !== "items" && !playing)) return;
  cur.asking = null;
  var r = null;
  try { r = JSON.parse(json); } catch (e) {}
  if (!r || !r.ok) {
    /* 后台刷新失败不打扰：缓存的列表还挂着，照常能看能播 */
    if (w.refresh && cur.list.length) return;
    /* 空列表首屏失败：静默重发两轮（1.5s / 3s）。抖音这类接口偶发一次超时很常见，
       直接甩一句错误给用户，就成了「偶尔打开合集就报错」。 */
    var tries = w.tries || 0;
    if (tries < 1 && dyJsRetryable(r && r.error)) {
      w.tries = tries + 1;
      var box0 = document.getElementById("biliList");
      if (box0 && !cur.list.length) box0.innerHTML = biliSkeleton(1, 56) +
        '<div class="bili-loadtxt">加载失败，正在重试…</div>';
      var tok2 = "DL" + (++dyLoadSeq);
      dyLoadWait[tok2] = w;
      setTimeout(function () {
        if (biliCur !== cur || !dyLoadWait[tok2]) return;
        try {
          if (cur.mixId) Android.dyMixItemsAsync(String(cur.mixId), String(w.cursor || 0), tok2);
          else Android.dyItemsAsync(String(cur.fid), String(w.cursor || 0), tok2);
        } catch (e) { delete dyLoadWait[tok2]; }
      }, 1500);
      return;
    }
    var box = document.getElementById("biliList");
    if (box && !cur.list.length) {
      box.innerHTML = biliEmpty(r && r.error ? r.error : "加载失败") +
        '<div class="bili-more" onclick="dyLoadMore(true)">重试</div>';
    }
    return;
  }
  var list = r.list || [];
  for (var i = 0; i < list.length; i++) { var it = list[i]; it.bvid = it.id; }
  var oldLen = cur.list.length;
  if (w.refresh) {
    if (cur.mixId && cur.list.length > list.length) {
      /* 秒开用的是本机缓存（可能有 40 集），新第一页只有 20 集：
         直接覆盖会把后 20 集当场抹掉，所以按 id 去重合并，保留缓存里没被刷新的尾巴。 */
      var ids = {};
      for (var a = 0; a < list.length; a++) ids[list[a].id] = 1;
      var merged = list.slice();
      for (var b = list.length; b < cur.list.length; b++) {
        if (!ids[cur.list[b].id]) merged.push(cur.list[b]);
      }
      cur.list = merged;
    } else {
      cur.list = list;             /* 新第一页整页替换 */
    }
    oldLen = 0;
  } else {
    /* 翻页追加去重：合并尾巴之后，下一页可能和前一份列表有重叠 */
    var seen = {};
    for (var s = 0; s < cur.list.length; s++) seen[cur.list[s].id] = 1;
    for (var j = 0; j < list.length; j++) {
      if (seen[list[j].id]) continue;
      seen[list[j].id] = 1;
      cur.list.push(list[j]);
    }
  }
  cur.hasMore = !!r.hasMore;
  cur.cursor = r.cursor || 0;
  /* 收藏夹首页落盘（合集另有自己的一份缓存，见 dyMixCacheWrite） */
  if (w.cursor === 0 && !cur.mixId) dyItemsCacheWrite(cur.fid, list, cur.cursor, cur.hasMore);
  dyRenderItems();
}

/* 播放页/列表页把新一页作品追加进选集：只补行、只改计数，播放器一点不动。 */
function dyEpAppend(from) {
  var pages = document.querySelector("#biliList .bili-pages");
  if (!pages || !biliCur) return;
  var more = pages.querySelector(".bili-more");
  var tmp = document.createElement("div");
  tmp.innerHTML = dyEpRows(biliCur, biliCur.bvid, from);
  while (tmp.firstChild) pages.insertBefore(tmp.firstChild, more || null);
  if (!biliCur.hasMore && more && more.parentNode) more.parentNode.removeChild(more);
  else if (biliCur.hasMore && more) more.outerHTML = dyEpMoreRow(biliCur);
  var lbl = document.querySelector("#biliList .bili-eptog b");
  if (lbl) {
    var base = biliCur.base || 0;
    lbl.textContent = "P" + (biliCur.page || 1) + " / " + (biliCur.hasMore ? "已载 " : "共 ")
      + (base + biliCur.list.length) + " 集";
  }
  var ctl = document.getElementById("biliCtl");
  if (ctl) ctl.setAttribute("data-pages", String((biliCur.base || 0) + biliCur.list.length));
  dyMixMapRemember(biliCur);       /* 续抓回来的新集也要记住属于哪个合集 */
}

function dyRenderItems() {
  var box = document.getElementById("biliList");
  if (!box || !biliCur) return;
  var first = box.getAttribute("data-paint") !== "1";
  box.setAttribute("data-paint", "1");
  box.classList.toggle("animv", first);
  var onBvid = biliCur.bvid || "";
  var h = "";
  /* 合集内的作品按 B 站「选集」排：一行一集（P 序号 + 作品标题 + 时长），
     当前播放那条高亮。不再用封面卡片流 —— 合集动辄上千集，卡片一屏看不到三条。 */
  if (biliCur.mixId) {
    if (!biliCur.list.length) {
      h = biliEmpty("这个合集还是空的");
    } else {
      var open = biliEpOpen();
      var pg = biliCur.page || 1;
      var base = biliCur.base || 0;
      var loaded = base + biliCur.list.length;
      h = '<div class="card dy-epcard">' +
          '<button type="button" class="bili-eptog" onclick="biliEpToggle()">' +
            '<span>选集</span><b>P' + pg + ' / ' + (biliCur.hasMore ? "已载 " : "共 ") + loaded + ' 集</b>' +
            '<span class="ep-all" id="biliEpAll" onclick="event.stopPropagation();biliQueueAll(event)">缓存全集</span>' +
            '<i class="chev' + (open ? " up" : "") + '"></i>' +
          '</button>' +
          '<div class="bili-pages' + (open ? "" : " off") + '">' + dyEpRows(biliCur, onBvid) +
          dyEpMoreRow(biliCur) +
          '</div></div>';
    }
    box.innerHTML = h;
    var t0 = document.getElementById("biliTitle");
    if (t0) t0.textContent = biliCur.title || "合集";
    /* 合集归属随这一帧落本机：字幕识别页靠它把同一合集的集数并成一组 */
    dyMixMapRemember(biliCur, first);
    /* 选集行的「缓存 / 取消 / 进度」要在这一帧就写上去：等下一次轮询才写，
       用户先看到的是一排空胶囊（抖音就这么被当成「没缓存按钮」）。
       有在跑/排队的任务再挂轮询。 */
    try { biliSubsMarks(); } catch (e) {}
    try { if (biliQueuePending(biliQueue())) biliSubsPoll(); } catch (e) {}
    return;
  }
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

/* 合集选集行：P 序号 + 标题 + 时长，当前那条高亮（和 B 站选集同一套 .bili-ep 结构）。
   from 用于播放页「加载更多」只追加新拉回来的那几条。 */
function dyEpRows(cur, onBvid, from) {
  var list = cur.list || [];
  var base = cur.base || 0;
  var seen = biliSeenGet((cur && cur.bvid) || "");
  var h = "";
  for (var i = (from || 0); i < list.length; i++) {
    var it = list[i] || {};
    var on = onBvid && (it.bvid === onBvid || it.id === onBvid);
    var pno = base + i + 1;
    var pdur = parseInt(it.duration, 10) || 0;
    var spct = pdur > 0 ? Math.min(100, Math.round((seen[pno] || 0) * 100 / pdur)) : 0;
    h += '<div class="bili-ep' + (on ? " on" : "") + '" data-i="' + i + '" data-p="' + pno +
         '" data-bvid="' + esc(it.id || it.bvid || "") + '" data-dur="' + pdur + '" onclick="dyPlay(' + i + ')">' +
         '<span class="ep-n">P' + pno + '</span>' +
         '<span class="ep-t">' + esc(it.title || it.id || ("作品 " + pno)) + '</span>' +
         '<span class="ep-seen">' + (spct > 0 ? (on ? "看到 " + spct + "%" : spct + "%") : (pdur ? biliDur(pdur) : "")) + '</span>' +
         '<span class="ep-pct"></span>' +
         '<span class="ep-act" onclick="event.stopPropagation();biliQueueToggle(' + pno + ')"></span>' +
         '<i class="ep-bar"><b style="width:' + spct + '%"></b></i>' +
         '</div>';
  }
  return h;
}

/* 合集一页的硬上限是 15 条：count 填 20/50/101 服务端都只回 15（2026-11-27 真机实测）。
   cursor 就是条目偏移，所以可以并发取；但大合集（几万作品）不可能整册拉完——
   自动只抓首屏 2 页（30 集），之后靠滚动续 2 页；再往后用「跳集」按偏移直接取目标那段。
   离开合集/切来源时导航代次变化，未完成的抓取立即停（见 dyMixGen）。 */
var DY_MIX_STRIDE = 15;
var DY_MIX_PARALLEL = 2;
/* 自动抓的页数预算：首屏 2 页，滚到底再加 2 页 */
var DY_MIX_AUTO_PAGES = 2;
var DY_MIX_MORE_PAGES = 2;
/* 内存里的选集上限（跳集不算：跳过去只留一段 15 行） */
var dyMixCap = 800;

/* 导航代次：每次进/出合集、切来源都 +1，旧代次的回包只落缓存不动界面 */
var dyMixGen = 0;
/* 导航代次 +1：未完成的抓取全部作废；cancelNative=true 时再让原生把 Worker 里在飞的
   fetch 一起 abort（离开合集/换来源用）。打开新合集时不要 abort —— 那会把正在跑的预取杀掉。 */
function dyMixNav(cancelNative) {
  dyMixGen++;
  if (cancelNative) {
    try { if (window.Android && Android.dyCancelMix) Android.dyCancelMix(); } catch (e) {}
  }
  return dyMixGen;
}

/* ---------- bvid → 所属合集 ----------
   字幕队列里每条只存 bvid / 标题，合集的归属只有页面知道。打开过合集就把这份
   对应关系记到本机（id → {m: 合集 id, t: 合集名, o: 合集内序号}），识别页读它把
   同一合集的几十集折成一张卡；没打开过的老条目查不到，按单条排在后面。 */
var DY_MIXMAP_KEY = "gime.dy.mixmap";
function dyMixMapRead() {
  try { return JSON.parse(localStorage.getItem(DY_MIXMAP_KEY) || "{}") || {}; }
  catch (e) { return {}; }
}
var dyMixMapT = 0;
function dyMixMapRemember(cur, force) {
  if (!cur || !cur.mixId || !cur.list || !cur.list.length) return;
  /* 选集每帧都会重画：同一份列表短时间反复写整份 JSON 是白花 localStorage 带宽 */
  var now = Date.now();
  if (!force && now - dyMixMapT < 1500) return;
  dyMixMapT = now;
  try {
    var m = dyMixMapRead(), ch = false, base = cur.base || 0, mixName = cur.title || "合集";
    for (var i = 0; i < cur.list.length; i++) {
      var it = cur.list[i] || {};
      var id = it.id || it.bvid;
      if (!id) continue;
      var ord = base + i;
      var old = m[id];
      if (old && old.m === String(cur.mixId) && old.t === mixName && old.o === ord) continue;
      m[id] = { m: String(cur.mixId), t: mixName, o: ord };
      ch = true;
    }
    if (!ch) return;
    var ks = Object.keys(m);
    if (ks.length > 4000) {                 /* 大合集几千集：超量的先丢，别把 localStorage 撑爆 */
      for (var j = 0; j < ks.length - 3200; j++) delete m[ks[j]];
    }
    localStorage.setItem(DY_MIXMAP_KEY, JSON.stringify(m));
  } catch (e) {}
}

/* 预取整册的页数上限：wifi 最多 2 页（30 集），流量卡 1 页，别替用户决定跑大流量。
   真正的「全册」由点进去后的滚动续抓和跳集决定，这里只负责让首屏秒开。 */
function dyMixPrefetchPages() {
  try { if (typeof biliNetKind === "function" && biliNetKind() === "wifi") return 2; } catch (e) {}
  return 1;
}
/* 选集末尾不再有「正在加载…已 N 集」：中途不摆等待文案。
   自动抓满预算后靠滚动续；超过 800 集只在底部留一句可点的提示（引导去跳集）。 */
function dyEpMoreRow(cur) {
  if (!cur) return "";
  if (cur.crawl && cur.crawl.dead)
    return '<div class="bili-more" onclick="dyMixRetry()">' + (cur.crawl.err || "加载出错") + ' · 重新加载</div>';
  if (!cur.hasMore) return "";
  var n = (cur.list || []).length;
  if (n >= dyMixCap)
    return '<div class="bili-more dy-epmore">已加载 ' + n + ' 集 · 往下滑继续</div>';
  return "";
}

/* 整册重抓：清掉本机缓存与抓取状态，从第 0 页再来一遍（丢页/风控后的手动出口）。 */
function dyMixRetry() {
  var cur = biliCur;
  if (!cur || !cur.mixId) return;
  try { localStorage.removeItem(DY_MIX_CACHE_PREFIX + cur.mixId); } catch (e) {}
  dyMixGen++;
  cur.crawl = null; cur.list = []; cur.pages = 0; cur.cursor = 0; cur.hasMore = true; cur.base = 0;
  dyMixCrawlStart(cur);
  if (biliView === "items" || biliView === "player") dyRenderItems();
}

function dyMixCrawlStart(cur) {
  /* budget = 还能自动抓几页（以「页」为单位，不是偏移）；滚到底再 +2 */
  cur.crawl = { pages: {}, inflight: 0, next: 0, limit: -1, budget: DY_MIX_AUTO_PAGES, asks: [], retry: {}, dead: false };
  cur.gen = dyMixGen;      /* 沿用本次打开时的代次，别把刚发的预取一并作废 */
  cur.base = 0;
  /* 本机缓存里已经有整页（>=15 行）时，第一页就不再重复取一遍：
     直接把缓存的前 15 行当作第 0 页，抓取从 offset 15 起跳。省掉一次 1.4MB。 */
  var tail = cur.mixTail || [];
  if (tail.length >= DY_MIX_STRIDE) {
    var seed = [];
    for (var i = 0; i < DY_MIX_STRIDE; i++) seed.push(tail[i]);
    cur.crawl.pages[0] = { items: seed, more: true };
    cur.crawl.next = DY_MIX_STRIDE;
  } else if (tail.length && tail.complete) {
    /* 小合集（不足一页）且缓存已是整册：直接当第 0 页收尾，一个请求都不发 */
    cur.crawl.pages[0] = { items: tail.slice(), more: false };
    cur.crawl.next = DY_MIX_STRIDE;
    cur.crawl.limit = 0;
  }
  dyMixCrawlKick(cur);
}

/* 这次抓取还有没有「预算」：跳集模式下预算按段算，普通模式按页算 */
function dyMixBudgetLeft(c) {
  if (!c) return 0;
  var sent = c.sent || 0;
  return c.budget - sent;
}

function dyMixCrawlKick(cur) {
  var c = cur.crawl;
  if (!c || c.dead) return;
  /* 离开这个合集 / 换了来源 / 换了合集：这一代的抓取就地收手，不再往下发 */
  if (cur.gen !== dyMixGen) return;
  while (c.inflight < DY_MIX_PARALLEL && dyMixBudgetLeft(c) > 0) {
    var off = c.next;
    /* 800 是「从头自动抓」的上限；跳集后的偏移本来就远超它，不能再被这条挡住 */
    if (off >= dyMixCap && !cur.base) return;
    if (c.limit >= 0 && off > c.limit) return;      /* 已知这一页之后没有了 */
    if (c.pages[off]) { c.next = off + DY_MIX_STRIDE; continue; }
    c.next = off + DY_MIX_STRIDE;
    c.inflight++;
    c.sent = (c.sent || 0) + 1;
    dyMixPageAsk(cur, off);
    if (c.jumpOff !== undefined) break;             /* 跳集只取目标这一页 */
  }
}

function dyMixPageAsk(cur, off) {
  var tok = "MX" + (++dyLoadSeq);
  dyLoadWait[tok] = { cur: cur, mixPage: off, gen: cur.gen };
  try { Android.dyMixItemsAsync(String(cur.mixId), String(off), tok); }
  catch (e) { if (cur.crawl) cur.crawl.inflight--; }
}

/* 滚到底续抓：预算 +2 页。不再自动抓整册，避免几万作品的合集白跑几十 MB。 */
function dyMixMore() {
  var cur = biliCur;
  if (!cur || !cur.mixId || !cur.crawl) return;
  if (!cur.hasMore) return;
  if (cur.crawl.limit >= 0 && cur.crawl.next > cur.crawl.limit) return;
  if ((cur.list || []).length >= dyMixCap) return;
  var c = cur.crawl;
  if (c.jumpOff !== undefined) { c.jumpOff = undefined; }   /* 从跳集处继续往后接 */
  c.budget = (c.sent || 0) + DY_MIX_MORE_PAGES;
  dyMixCrawlKick(cur);
}

/* 滚到选集底部再续 2 页：不再自动抓整册。只在合集列表页生效，播放页不管。 */
(function () {
  var last = 0;
  function onScroll() {
    if (typeof biliView === "undefined" || biliView !== "items") return;
    if (!biliCur || !biliCur.mixId) return;
    var now = Date.now();
    if (now - last < 600) return;          /* 滚动事件很密，别每次都补预算 */
    var box = document.getElementById("biliList");
    if (!box) return;
    /* 骨架/空列表阶段不续抓：那会儿盒子很矮，滚动夹位会误触发「到底了」 */
    if (!box.querySelector(".bili-ep")) return;
    var r = box.getBoundingClientRect();
    if (r.bottom - window.innerHeight < 200 && r.bottom > 0) {
      last = now;
      dyMixMore();
    }
  }
  window.addEventListener("scroll", onScroll, { passive: true });
})();

function dyMixCompose(cur) {
  var c = cur.crawl;
  if (!c) return cur.list || [];
  var out = [];
  var off = cur.base || 0;
  while (c.pages[off]) {
    var p = c.pages[off];
    for (var i = 0; i < p.items.length; i++) out.push(p.items[i]);
    if (!p.more) break;
    off += DY_MIX_STRIDE;
    if (off >= dyMixCap && !cur.base) break;
  }
  /* 跳集/续抓时前面那段没拉过：别拿缓存尾巴去垫，否则 P 序号会错位 */
  if (cur.base || c.jumpOff !== undefined) return out;
  var tail = cur.mixTail || [];
  if (tail.length > out.length) {
    var seen = {};
    for (var a = 0; a < out.length; a++) seen[out[a].id] = 1;
    for (var b = out.length; b < tail.length; b++) {
      if (!seen[tail[b].id]) out.push(tail[b]);
    }
  }
  return out;
}

/* 一页回来：存页、推进、重拼前缀、增量上屏。 */
function dyMixPageApply(cur, off, r) {
  var c = cur && cur.crawl;
  if (!c) return;
  c.inflight = Math.max(0, c.inflight - 1);
  if (!r || !r.ok) {
    /* 丢页多半是签名页重载/弱网把在飞请求掐了（原生 25s 看门狗会判失败）。
       同一偏移原样补发两次（900ms / 2.2s 退避），仍失败才收手，
       并给「重新加载」出口，不再永久转圈，也不会把已经拿到的行撤掉。
       原生侧现在也会对超时/空回包自己重试一次，所以这里的补发只在真的不行时才用上。 */
    c.retry = c.retry || {};
    var nRetry = c.retry[off] || 0;
    if (nRetry < 2 && cur.gen === dyMixGen && !c.dead) {
      c.retry[off] = nRetry + 1;
      var self = cur;
      setTimeout(function () {
        if (!self.crawl || self.gen !== dyMixGen || self.crawl.dead) return;
        self.crawl.inflight++;
        dyMixPageAsk(self, off);
        dyMixCrawlKick(self);
      }, nRetry === 0 ? 900 : 2200);
      return;
    }
    c.dead = true;
    c.err = (r && r.error) ? r.error : "合集加载失败";
    c.limit = Math.min(c.limit < 0 ? off : c.limit, off);
    cur.hasMore = false;
    var boxE = document.getElementById("biliList");
    if (!(cur.list || []).length && boxE) {
      boxE.innerHTML = biliEmpty(c.err) + '<div class="bili-more" onclick="dyMixRetry()">重新加载</div>';
    } else if (biliCur === cur && (biliView === "items" || biliView === "player")) {
      dyEpPatch(cur);
    }
    return;
  }
  var list = r.list || [];
  for (var i = 0; i < list.length; i++) list[i].bvid = list[i].id;
  /* has_more 不可尽信：count>服务端上限时满页也会回 0（MIX_PAGE 已改 15，这里再兜一层）。
     满 15 条就当还有下一页，真正的结尾靠「空页 / 不足一页且 has_more=0」确认。 */
  var pageMore = list.length >= DY_MIX_STRIDE || !!r.hasMore;
  c.pages[off] = { items: list, more: pageMore };
  if (!list.length || (!r.hasMore && list.length < DY_MIX_STRIDE))
    c.limit = Math.min(c.limit < 0 ? off : c.limit, off);
  var had = (cur.list || []).length;
  cur.list = dyMixCompose(cur);
  cur.pages = (cur.base || 0) + cur.list.length;
  cur.cursor = cur.pages;
  /* 还有没有下一页，看「0 开始连续」那串页里最远一页的 more，而不是只看第一页 */
  var chainMore = false, coff = cur.base || 0;
  while (c.pages[coff]) { chainMore = c.pages[coff].more; if (!chainMore) break; coff += DY_MIX_STRIDE; }
  cur.hasMore = chainMore && !(c.limit >= 0 && coff >= c.limit);
  /* 落到服务端没开放的区间：别摆「空合集」，给重新加载的出口 */
  if (!list.length && cur.base && !(cur.list || []).length && biliCur === cur) {
    var boxJ = document.getElementById("biliList");
    if (boxJ) boxJ.innerHTML = biliEmpty("抖音网页接口没开放第 " + (cur.base + 1) + " 集往后的内容") +
      '<div class="bili-more" onclick="dyMixRetry()">重新加载</div>';
    return;
  }
  var first = !had;
  if (biliCur === cur && (biliView === "items" || biliView === "player")) {
    if (first || !document.querySelector("#biliList .bili-pages")) dyRenderItems();
    else dyEpPatch(cur);
  }
  dyMixCacheWrite(cur);
  dyMixCrawlKick(cur);
}

function dyNote(i) {
  var it = biliCur && biliCur.list[i];
  if (window.toast) toast(it && it.note ? it.note : "这条不能播");
}
function dyShowItems() { biliView = "items"; dyRenderItems(); }

/* ---------------- 播放（复用 B 站播放器 + 本地字幕） ---------------- */
function dyPlay(i, force) {
  var it = biliCur && biliCur.list[i];
  if (!it) return;
  if (!force && biliView === "player" && biliCur.bvid === it.bvid) {
    var v0 = document.getElementById("biliVideo");
    if (v0 && !v0.error) return;
  }
  if (biliSwitching) return;
  biliSwitching = true;
  var box = document.getElementById("biliList");
  /* 换集只在列表→播放器时才铺骨架。已经在播放器里点「下一集」：
     谁都不想在等取址的那一两秒先看一屏黑底 + 竖着的一行「正在取播放地址」——
     原地留画面、只压一个转圈，地址回来自动换源（见 biliSwapPlayerInPlace）。 */
  if (box && biliView !== "player") {
    box.innerHTML = biliSkeleton(1, 64) + '<div class="bili-loadtxt">正在取播放地址…</div>';
  } else if (biliView === "player") {
    try { biliShowLoading(); } catch (e) {}
  }
  var cur = biliCur;
  biliPaintThen(function () { dyPlayDo(cur, i, force); });
}

function dyPlayDo(cur, i, force) {
  var it = cur && cur.list[i];
  if (!it || biliCur !== cur) { biliSwitching = false; return; }
  var tok = "DP" + (++dyPrepSeq);
  dyPrepWait[tok] = { cur: cur, i: i, it: it };
  /* force：跳过短缓存重新取址。暂停久了/地址到期后，缓存里那份就是失效的那个直链，
     再拿一次只会再失败一次（用户看到的是「点了重试还是转圈」）。 */
  try {
    if (force && typeof Android.dyPrepareAsyncForce === "function") Android.dyPrepareAsyncForce(String(it.id), tok);
    else Android.dyPrepareAsync(String(it.id), tok);
  } catch (e) { biliSwitching = false; }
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
    /* 取址失败原来三件事一起做错：立刻把整页列表换成一行错误、把用户正在浏览的合集
       全抹掉、也不重试。25 秒看门狗超时或连接被掐本来就该重发——原生那边也会重试，
       这里再补一次页面级兜底：静默重试两轮，仍失败才回列表（列表照旧还在）。 */
    var tries = w.tries || 0;
    if (tries < 1 && dyJsRetryable(r && r.error)) {
      w.tries = tries + 1;
      if (box) box.innerHTML = biliSkeleton(1, 64) +
        '<div class="bili-loadtxt">网络抖了一下，正在重试…</div>';
      var tok2 = "DP" + (++dyPrepSeq);
      dyPrepWait[tok2] = w;
      setTimeout(function () {
        if (biliCur !== cur || !dyPrepWait[tok2]) return;
        try { Android.dyPrepareAsync(String(it.id), tok2); }
        catch (e) { delete dyPrepWait[tok2]; biliSwitching = false; }
      }, 1500);
      return;
    }
    biliSwitching = false;
    if (biliCur === cur) { biliView = "items"; dyRenderItems(); }
    if (window.toast) toast((r && r.error ? r.error : "取播放地址失败") + " · 再点一次这条试试");
    return;
  }
  /* 已经在播放器里（同一合集内点「下一集」/选集行）：原地换源，不重建播放器。
     重建 = 旧画面立刻黑、新播放器等 poster/首帧，中间那一段就是用户看到的闪屏；
     而且它会顺手把全屏态退出、把手势与字幕绑定重绑一遍。 */
  var inPlace = biliView === "player" && document.getElementById("biliVideo");
  if (!inPlace) biliReleaseVideo();
  cur.bvid = it.bvid || it.id;
  cur.idx = i;
  /* 合集里的作品当「集」：第 i 条是 P{base+i+1}，共 base+list.length 集（跳集时 base>0）。
     选集行直接读 list（标题/时长），点哪条就播哪条 —— 和 B 站分P是同一套交互。 */
  var isMix = !!cur.mixId && cur.list.length > 1;
  var base = cur.base || 0;
  var parts = [];
  if (isMix) {
    for (var k = 0; k < cur.list.length; k++) {
      var lk = cur.list[k] || {};
      /* id 必须带上：选集行靠 data-bvid 认这一行是哪条作品，字幕状态、缓存按钮、
         重试全按它查队列。之前只给 t/d，行拿到空 data-bvid 就退回「按 P 号查当前视频」，
         于是整列状态错一行 —— 表现就是一集明明缓存好了，行里还写着在缓存/没缓存。 */
      parts.push({ t: lk.title || ("作品 " + (base + k + 1)), d: lk.duration || 0,
                   id: lk.id || lk.bvid || lk.aweme_id || "" });
    }
  }
  cur.page = isMix ? (base + i + 1) : 1;
  cur.pages = isMix ? (base + cur.list.length) : 1;
  biliView = "player";
  /* 单页作品交给 B 站播放器：pages=1 → 不出选集 / 分P / 缓存全集；
     官方字幕 / 缓存由 biliCur.dy 守卫隐藏；本地实时字幕照常可用。
     合集（isMix）反过来：pages=N 让选集整块出现。 */
  var pr = {
    src: r.src, title: r.title || it.title || "", cover: r.cover || it.cover || "",
    duration: r.duration || it.duration || 0, page: cur.page, pages: cur.pages,
    width: r.width || 0, height: r.height || 0,
    epBase: base, epCount: isMix ? cur.list.length : 0,
    qualityName: "", parts: parts, upper: r.upper || it.upper || ""
  };
  biliHistoryPush(it, cur.page, cur.pages);
  var sv = biliHistoryGetTime(cur.bvid, cur.page);
  /* 抖音作品不能「续播到末尾」：上次播完（或自动连播把整列播到尾）留下的 119/120，
     重进时会被 <video> 夹到片尾，表现就是「一点开进度条就在末尾」。
     只在真正的中段（>3 秒且离结尾还有 5 秒以上）才恢复，其余一律从头。 */
  var dsec = r.duration || it.duration || 0;
  var resumeAt = (sv > 3 && (dsec <= 0 || sv < dsec - 5)) ? sv : 0;
  if (inPlace && biliSwapPlayerInPlace(pr, it)) {
    /* 原地换源时时间轴已归零，这里按续播点补回来 */
    if (resumeAt > 0) biliPendingSeek = resumeAt;
    setTimeout(function () { biliSwitching = false; biliScrollToPlayer(); }, 350);
    return;
  }
  biliPendingSeek = resumeAt;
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
  /* 从合集里看的作品：记录里 fid 形如 mix:123，回来时回到「合集」那一栏 */
  if (biliCur.fid.indexOf("mix:") === 0) {
    dyTabMode = "mix";
    biliCur.mixId = biliCur.fid.substring(4);
  }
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
