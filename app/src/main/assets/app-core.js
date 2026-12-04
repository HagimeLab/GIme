"use strict";

/* ================= 数据与持久化 ================= */
var BANK = window.BANK || { subjects: [], questions: [] };
var LS = { p: "stk.progress.v2", s: "stk.settings.v2", j: "stk.session.v2", u: "stk.update.v1", c: "stk.chat.v1", r: "stk.resume.v1" };
var store = {
  read: function (k, d) { try { var v = localStorage.getItem(k); return v ? JSON.parse(v) : d; } catch (e) { return d; } },
  /* 返回 true/false：以前吞掉异常，配额写满时用户以为存了、其实没存，重启就回滚到旧存档。
     现在把成败交回调用方，由上层决定瘦身重试或提示用户。 */
  write: function (k, v) {
    try { localStorage.setItem(k, JSON.stringify(v)); return true; }
    catch (e) { return false; }
  }
};
/* 存储写满只提示一次，别让每帧流式都弹一遍。成功写入后由 chatConvSave 复位。 */
var storeWarned = false;
function storeWarnFull() {
  if (storeWarned) return;
  storeWarned = true;
  try {
    if (typeof toast === "function") toast("本地存储已满，最近的对话可能没保存上；请到「我的 · 清理」释放空间后重试");
  } catch (e) { }
}
var prog = store.read(LS.p, {});
/* 主记录空、备份有货：说明上一次写盘把记录写没了，用备份救回来。
   合法的清空（清空做题记录 / 删掉最后一个题库）会连备份一起删，所以不会复活。 */
var LS_PROG_BAK = "stk.progress.bak";
function restoreProgFromBackup() {
  if (Object.keys(prog).length) return;
  var b = store.read(LS_PROG_BAK, null);
  if (b && Object.keys(b).length) prog = b;
}
restoreProgFromBackup();
var set = store.read(LS.s, { theme: "light", fscale: 100 });
/* 老版本可能把开关存成字符串 / 0 / 1（手改存档、早期迁移残留都出现过）。
   统一归一成布尔：只有明确关掉的值才算关，其余按默认开。
   归一之后 vibrate() 里的判断才有意义——否则 "false" 这种真值会被当成开启。 */
function asBool(v, dft) {
  if (v === true || v === 1 || v === "1" || v === "true" || v === "on") return true;
  if (v === false || v === 0 || v === "0" || v === "false" || v === "off") return false;
  return dft;
}
set.haptics = asBool(set.haptics, true);
set.autoExp = asBool(set.autoExp, true);
/* ================= T3 记忆：长期画像 + 会话摘要 =================
   画像按题库/进度现算，摘要由 chatSave 在历史超过 30 条时本地滚动压缩；
   两者都落 filesDir/memory/memory.json（Java MemoryStore），页面不另存一份。 */
var MEM = { profile: {}, session: {} };
var memSaveTimer = 0;
var LS_MEM = "stk.memory.v1";

function memoryCall(op, payload) {
  try {
    if (window.Android && Android.memoryCall) {
      return JSON.parse(Android.memoryCall(String(op || ""), JSON.stringify(payload || {})));
    }
  } catch (e) { }
  return null;
}
function memoryLoad() {
  var s = memoryCall("snapshot", {});
  if (s && !s.error) {
    MEM.profile = s.profile || {};
    MEM.session = s.session || {};
    return;
  }
  var local = store.read(LS_MEM, null);
  if (local && typeof local === "object") {
    MEM.profile = local.profile || {};
    MEM.session = local.session || {};
  }
}
function memorySaveSoon() {
  clearTimeout(memSaveTimer);
  memSaveTimer = setTimeout(function () { memorySaveNow(); }, 800);
}
function memorySaveNow() {
  MEM.profile = memoryProfile();
  var out = memoryCall("save", { profile: MEM.profile, session: MEM.session });
  if (!out || out.error) store.write(LS_MEM, { profile: MEM.profile, session: MEM.session });
}
function memDays() {
  var d = MEM.profile && MEM.profile.days;
  return d && typeof d === "object" ? d : {};
}
function memDayKey() {
  var d = new Date(), p2 = function (n) { return n < 10 ? "0" + n : "" + n; };
  return d.getFullYear() + "-" + p2(d.getMonth() + 1) + "-" + p2(d.getDate());
}
/* 每答一题记一次；只留最近 30 天，避免无限长 */
function memDay(ok) {
  var days = memDays(), k = memDayKey();
  var x = days[k] || { n: 0, w: 0 };
  x.n++;
  if (!ok) x.w++;
  days[k] = x;
  var keys = Object.keys(days).sort();
  while (keys.length > 30) { delete days[keys.shift()]; }
  MEM.profile.days = days;
  memorySaveSoon();
}
function memoryProfile() {
  var by = {}, weak = null, i;
  BANK.questions.forEach(function (q) {
    var p = prog[q.id] || { n: 0, w: 0 };
    var t = by[q.type] || (by[q.type] = { n: 0, w: 0 });
    t.n += p.n || 0;
    t.w += p.w || 0;
  });
  Object.keys(by).forEach(function (t) {
    var x = by[t];
    if (!x.w) return;
    var acc = x.n ? Math.round((x.n - x.w) * 100 / x.n) : 0;
    if (!weak || acc < weak.acc || (acc === weak.acc && x.w > weak.w)) {
      weak = { type: t, name: typeName(t), n: x.n, w: x.w, acc: acc };
    }
  });
  var days = memDays(), keys = Object.keys(days).sort(), trend = { n: 0, w: 0, rate: null };
  for (i = Math.max(0, keys.length - 7); i < keys.length; i++) {
    var d = days[keys[i]] || {};
    trend.n += d.n || 0;
    trend.w += d.w || 0;
  }
  if (trend.n) trend.rate = Math.round((trend.n - trend.w) * 100 / trend.n);
  var plan = null;
  if (typeof PLAN !== "undefined" && PLAN.list) {
    for (i = 0; i < PLAN.list.length; i++) {
      var p = PLAN.list[i];
      if (!p.enabled) continue;
      var td = p.today || [], done = 0;
      for (var j = 0; j < td.length; j++) if (td[j].done) done++;
      plan = { id: p.id, title: p.title, pct: p.pct || 0,
               todayDone: done, todayTotal: td.length };
      break;
    }
  }
  return { weakest: weak, trend7: trend, plan: plan,
           prefs: { theme: set.theme === "dark" ? "dark" : "light", fscale: set.fscale || 100,
                    autoExp: set.autoExp !== false, haptics: set.haptics !== false },
           days: days, updatedAt: Date.now() };
}
function memorySummary() {
  return MEM.session && MEM.session.summary ? String(MEM.session.summary) : "";
}
function memoryClear() {
  memoryCall("clear", {});
  MEM = { profile: {}, session: {} };
  try { store.write(LS_MEM, MEM); } catch (e) { }
  closeTop();
  toast("记忆已清除");
  renderAll();
}
function memoryClearAsk() {
  glass({ title: "清除记忆", desc: "画像与会话摘要会被删掉；题库、进度、方案不受影响。",
    no: ["取消", null], ok: ["清除", function () { memoryClear(); }] });
}
function openMemory() {
  if (typeof planLoad === "function") planLoad();
  var p = memoryProfile();
  var weak = p.weakest ? esc(p.weakest.name) + "（正确率 " + p.weakest.acc + "%）" : "暂无";
  var trend = p.trend7 && p.trend7.n ? p.trend7.rate + "%（" + p.trend7.n + " 次）" : "暂无";
  var plan = p.plan ? esc(p.plan.title) + " · " + p.plan.pct + "% · 今天 " +
    p.plan.todayDone + "/" + p.plan.todayTotal : "无";
  var summary = memorySummary();
  var sh = document.getElementById("sheet3");
  sh.innerHTML = '<div class="handle"></div><h2>记忆</h2>' +
    '<div class="card pad" style="font-size:.8125rem;line-height:1.9">' +
      "<div>最弱题型：" + weak + "</div>" +
      "<div>近 7 天正确率：" + trend + "</div>" +
      "<div>进行中方案：" + plan + "</div>" +
      "<div>偏好：主题 " + (p.prefs.theme === "dark" ? "深色" : "浅色") + " · 字号 " + p.prefs.fscale + "%</div>" +
    "</div>" +
    '<div class="sec-title"><b>会话摘要</b><span>超过 30 条后自动压缩</span></div>' +
    '<div class="card pad" style="font-size:.8125rem;line-height:1.8">' +
      (summary ? esc(summary) : "还没有摘要") + "</div>" +
    '<button class="sheet-act" onclick="memoryClearAsk()">清除记忆</button>';
  openLayer(sh);
}

/* 旧版本可以「隐藏内置题库」，那套数据已经没有对应题库了。
   这里只做兼容清理：不再读它，但也不动它，免得降级回旧版时用户发现隐藏状态被重置 */
if (set.hidden && typeof set.hidden !== "object") set.hidden = {};
var S = store.read(LS.j, null);
var openLayers = [];
var curTab = "home";
var foldOpen = true;

var byId = {};
BANK.questions.forEach(function (q) { byId[q.id] = q; });

function P(id) { if (!prog[id]) prog[id] = { n: 0, w: 0, last: -1, b: 0, t: 0, x: 0 }; return prog[id]; }
/* 错题本是你自己维护的清单：答错过就留下，再答对也不会自动移出，只有手动/批量移出才消失。
   p.in 一旦被显式写过就以它为准；老数据没写过 p.in，退化成"答错过就算在里头" */
function inWrong(x) {
  var p = prog[x.id];
  if (!p) return false;
  if (p.in !== undefined) return p.in === 1;
  return p.w > 0;
}
function subjQs(sid, tf, unit) {
  return BANK.questions.filter(function (q) {
    return (sid === "all" || q.subject === sid) && (!tf || q.type === tf) && (!unit || q.unit === unit);
  });
}
function subjName(sid) {
  if (sid === "all") return "全部题库";
  for (var i = 0; i < BANK.subjects.length; i++) if (BANK.subjects[i].id === sid) return BANK.subjects[i].name;
  return sid;
}
function esc(s) {
  /* 引号也要转义：这些字符串不只落在正文里，还会落进 value="…" 这类属性里，
     而题库名来自用户自己选的文件名，不转义就能从属性里跳出去 */
  return String(s == null ? "" : s).replace(/[&<>"']/g, function (c) {
    return { "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" }[c];
  });
}
function shuffle(a) {
  for (var i = a.length - 1; i > 0; i--) { var j = Math.floor(Math.random() * (i + 1)), t = a[i]; a[i] = a[j]; a[j] = t; }
  return a;
}
function save() { store.write(LS.j, S); saveProg(); store.write(LS.s, set); saveResume(); }
/* 做题记录「凭空消失」只有一个可见形态：一次空的 prog 覆盖了磁盘上有记录的 prog。
   合法的空只有两种——用户点「清空做题记录」，或删掉最后一个有记录的题库（走 progMayEmpty）。
   其余情况宁可这次不写，也不能把记录抹掉：先把现场记进 stk.diag，再给用户一句提示。 */
var progMayEmpty = false;
function progCount(o) { try { return Object.keys(o || {}).length; } catch (e) { return -1; } }
function diag(kind, n) {
  try {
    var d = store.read("stk.diag", []);
    d.push({ k: kind, n: n, at: Date.now() });
    store.write("stk.diag", d.slice(-10));
  } catch (e) { /* 诊断自己不能成为新的故障源 */ }
}
function saveProg() {
  var next = progCount(prog), prev = 0, old = null;
  try {
    var raw = localStorage.getItem(LS.p);
    if (raw) { old = JSON.parse(raw); prev = progCount(old); }
  } catch (e) {
    /* 旧值本身坏了：不能把"读不出来"当成"原来是空的"，这时照常写新的 */
    prev = -1;
  }
  if (!next && prev > 0 && !progMayEmpty) {
    diag("prog-empty-blocked", prev);
    toast("做题记录这次没有写入：新进度为空，已保留原有 " + prev + " 条记录");
    return;
  }
  /* 写之前把上一份「有记录」的版本留成备份；真要清空时反而要把备份删掉，
     否则下次开机会被 restoreProgFromBackup 复活成"删不掉"的记录 */
  if (!next) { try { localStorage.removeItem(LS_PROG_BAK); } catch (e) {} }
  else if (prev > 0) store.write(LS_PROG_BAK, old);
  progMayEmpty = false;
  store.write(LS.p, prog);
}
window.saveProgress = save;

/* ================= 中途退出续刷 =================
   会话 S 只记「当前打开的那一组」，换一个题库就会被覆盖；所以退出时另存一份按题库
   归档的快照（order / 当前题 / 已选 / 已判 / 主观题自评 / 输入中的文字）。
   「最近练习」和题库页的「继续刷」都从这里恢复，两条入口共用同一份进度。
   快照只收顺序练习：考试有交卷/放弃语义，错题/收藏/背题每次都是重新抽的清单，
   恢复旧的一组反而会跳过用户这次想练的范围。 */
var resume = store.read(LS.r, {});
function resumeKey(sid, tf) { return sid + "|" + (tf || ""); }
function practiceLeft(s) {
  var left = 0;
  s.order.forEach(function (id) {
    var x = byId[id];
    if (!x) return;
    if (isSubjective(x.type)) { if (!s.sub || !s.sub[id]) left++; }
    else if (!s.graded || s.graded[id] === undefined) left++;
  });
  return left;
}
function dropResume(key) {
  if (!resume[key]) return;
  delete resume[key];
  store.write(LS.r, resume);
}
function saveResume() {
  if (!S || S.mode !== "practice" || !S.order || !S.order.length) return;
  var key = resumeKey(S.subject, S.tf);
  if (!practiceLeft(S)) { dropResume(key); return; }
  resume[key] = { sid: S.subject, tf: S.tf || "", order: S.order.slice(), idx: S.idx,
                  picks: S.picks || {}, graded: S.graded || {}, text: S.text || {},
                  sub: S.sub || {}, refShut: S.refShut || {},
                  at: Date.now() };
  store.write(LS.r, resume);
}
/* 先找同一筛选条件的；没有再看这个题库最近退出的那一组。
   题库页的「继续刷」因此总能回到用户真正的退出位置，而不只是「第一道没刷过的」。 */
function latestResume(sid) {
  var best = null;
  Object.keys(resume).forEach(function (k) {
    var r = resume[k];
    if (r.sid !== sid) return;
    if (!best || (r.at || 0) > (best.at || 0)) best = r;
  });
  return best;
}
function findResume(sid, tf) {
  /* 选了题型就是明确要那一类，不能拿别的题型的旧会话顶替；
     「整个题库」这一档才回退到这个题库最近退出的一组。 */
  if (tf) return resume[resumeKey(sid, tf)] || null;
  return latestResume(sid);
}
function validResume(r) {
  if (!r || !r.order || !r.order.length) return false;
  if (typeof r.idx !== "number" || r.idx < 0 || r.idx >= r.order.length) return false;
  for (var i = 0; i < r.order.length; i++) if (!byId[r.order[i]]) return false;
  return true;
}
function restorePractice(r, from) {
  if (!validResume(r)) {
    Object.keys(resume).forEach(function (k) { if (resume[k] === r) delete resume[k]; });
    store.write(LS.r, resume);
    return false;
  }
  S = { subject: r.sid, mode: "practice", tf: r.tf || "", order: r.order.slice(), idx: r.idx,
        title: "", state: "",
        picks: r.picks || {}, graded: r.graded || {}, text: r.text || {},
        sub: r.sub || {}, refShut: r.refShut || {},
        started: Date.now(), dur: 0 };
  save();
  render();
  shAbort();
  SH = (from && !shRM()) ? (from === "cat" ? { tf: r.tf } : { sid: r.sid }) : null;
  if (SH && !shCard()) SH = null;
  if (SH) shOpen(); else shPlain();
  return true;
}
function resumeRecent(sid) {
  if (!subjectOf(sid)) return;
  var r = findResume(sid, "");
  if (r && restorePractice(r, null)) return;
  startSession("practice", sid, "", null);
}

/* ================= 统计 ================= */
function stats(sid, tf, unit) {
  var qs = subjQs(sid, tf, unit), seen = 0, mark = 0, lastT = 0;
  /* 正确率只统计客观题：主观题是自己核对出来的「掌握 / 待复习」，
     把它算进正确率等于给了个假分数 */
  var rated = 0, right = 0;
  qs.forEach(function (q) {
    var p = prog[q.id];
    if (!p) return;
    if (p.n > 0) seen++;
    /* 正确率只算真的判过对错的题：无答案题 last 一直是 -1，别拿它当答错 */
    if (isObjective(q.type) && (p.last === 0 || p.last === 1)) { rated++; if (p.last === 1) right++; }
    if (p.b) mark++;
    if (p.t > lastT) lastT = p.t;
  });
  var wrong = qs.filter(inWrong).length;
  return { total: qs.length, seen: seen, rated: rated, right: right, wrong: wrong, mark: mark, lastT: lastT,
           /* 完成率 = 已刷 / 总数：题库卡片与今日待刷用的是这一格，别和 rate（答对率）混用 */
           done: qs.length ? Math.round(seen / qs.length * 100) : 0,
           rate: rated ? Math.round(right / rated * 100) : 0 };
}

/* ================= 会话 ================= */
/* 六类卡片：前五种是题型，最后一张是组卷入口。
   scored=false 的主观题不参与自动判分，只在练习里给参考答案和自我核对，
   也永远不进模拟考试——没有可靠判分规则就不能假装它是客观题。 */
var TYPES = [
  { tf: "single", name: "单选题", scored: true,
    ico: '<circle cx="12" cy="12" r="8"/><circle cx="12" cy="12" r="2.6" fill="currentColor" stroke="none"/>' },
  { tf: "multi", name: "多选题", scored: true,
    ico: '<rect x="4.5" y="4.5" width="15" height="15" rx="4.5"/><path d="M8.6 12.2l2.4 2.4 4.4-4.8"/>' },
  { tf: "judge", name: "判断题", scored: true,
    ico: '<circle cx="12" cy="12" r="8"/><path d="M9.2 12.2l2 2 3.6-4.2"/>' },
  { tf: "fill", name: "填空题", scored: false,
    ico: '<path d="M4 7h16M4 12h10M4 17h6"/><path d="M17.5 14.5v6M14.5 17.5h6"/>' },
  { tf: "short", name: "解答题", scored: false,
    ico: '<rect x="4.5" y="3.5" width="15" height="17" rx="4"/><path d="M8.5 8.5h7M8.5 12.5h7M8.5 16.5h3"/>' },
  { tf: "exam", name: "真题套卷", scored: true,
    ico: '<rect x="4.5" y="3.5" width="15" height="17" rx="4"/><path d="M8.5 8.5h7M8.5 12.5h7M8.5 16.5h4"/>' }
];
var OBJECTIVE = { single: 1, multi: 1, judge: 1 };
function isObjective(t) { return OBJECTIVE[t] === 1; }
function isSubjective(t) { return t === "fill" || t === "short"; }

function examN() {
  paperInit();
  return set.paper.mode === "types" ? paperOrder().length : Math.min(set.paper.total, paperAvail());
}
function examMin() { paperInit(); return set.paper.min; }
function paperTitle() {
  /* 删掉的题库不进卷名：组卷选择里若还挂着它的 id，卷名会变成一串原始 id */
  var ids = Object.keys(set.paper.subs).filter(function (id) { return subjectOf(id); });
  if (!ids.length) return "组合卷";
  if (ids.length === paperBanks().length) return "全部题库";
  return ids.map(function (i) { return subjName(i); }).join(" + ");
}

/* ================= 卡片 → 答题页 共享元素转场 =================
   一套 FLIP 走天下：First 量起点矩形 → 幽灵盒子直接摆成全屏、用 transform 反算回起点（Invert）
   → Play 把变换去掉。两类入口只是"起点卡片"和"哪个文字飞到哪"不同，机制共用。
   圆角要按 X/Y 两轴分别除以当时的缩放：卡片和全屏的宽高比差得远，非等比缩放会把圆角拉成椭圆。
   Chrome 80 的 element.animate() 永远不触发 onfinish，所以时序全部用 setTimeout 串，
   并且每个动画都留引用，中断时 cancel 掉——否则 fill:"forwards" 会把终值钉在元素上。 */
var SH_IN = 350, SH_FLY = 300, SH_LAND = 200, SH_OUT = 450, SH_OUT_FADE = 120;
/* 返回的尾段：幽灵缩到终点附近后，和真卡片交叉淡入淡出的起点。
   按 SH_EASE 算，走到一半时幽灵已经是目标尺寸的 98%，剩下的位移肉眼看不出来，
   从这里换层最稳；再早就得露出比卡片小一圈的幽灵边。 */
var SH_OUT_LAND = 225;
var SH_EASE = "cubic-bezier(0.16,1,0.3,1)";
var SH = null, SH_nodes = [], SH_back = [], SH_anim = [], SH_timer = [];

function shRM() { return !!(window.matchMedia && matchMedia("(prefers-reduced-motion: reduce)").matches); }
function shTok(n) { return getComputedStyle(document.documentElement).getPropertyValue(n).trim(); }
function shAt(ms, fn) { SH_timer.push(setTimeout(fn, ms)); }
function shAnim(el, frames, dur, delay) {
  /* fill 必须是 both：带 delay 的动画在等待期不套用起始帧，
     只写 forwards 的话元素会先按 CSS 原样亮出来、再突然跳到 opacity:0 起步，
     错峰越靠后闪得越明显——就是"卡片莫名抖一下"。 */
  var a = el.animate(frames, { duration: dur, easing: SH_EASE, fill: "both", delay: delay || 0 });
  SH_anim.push(a);
  return a;
}
function shTrack(node) { SH_nodes.push(node); return node; }
function shHold(fn) { SH_back.push(fn); }
/* 中断/收尾都走这里：还原被我们藏起来的卡片、撤掉动画、删掉临时层，一样都不留 */
function shAbort() {
  var i;
  for (i = 0; i < SH_timer.length; i++) clearTimeout(SH_timer[i]);
  for (i = 0; i < SH_back.length; i++) { try { SH_back[i](); } catch (e) {} }
  for (i = 0; i < SH_anim.length; i++) { try { SH_anim[i].cancel(); } catch (e) {} }
  for (i = 0; i < SH_nodes.length; i++) if (SH_nodes[i].parentNode) SH_nodes[i].parentNode.removeChild(SH_nodes[i]);
  SH_timer = []; SH_back = []; SH_anim = []; SH_nodes = [];
}

/* 起点卡片：入口 A 按 data-tf、入口 B 按 data-sid 找回用户真正点的那一张。
   退出时列表已被 renderAll 重建，所以每次都重查重量。
   用遍历而不是 [data-x="…"]：题库 id 来自用户导入的文件，不保证能当 CSS 标识符。 */
function shCard() {
  if (!SH) return null;
  var cat = !!SH.tf, want = cat ? SH.tf : SH.sid;
  var wraps = document.querySelectorAll(cat ? "#cats .cat-wrap" : "#bankList .swipe");
  for (var i = 0; i < wraps.length; i++) {
    if (wraps[i].getAttribute(cat ? "data-tf" : "data-sid") === want)
      return wraps[i].querySelector(cat ? ".cat" : ".card.pad");
  }
  return null;
}

function shRadius(el) { return parseFloat(getComputedStyle(el).borderTopLeftRadius) || 0; }

/* 幽灵：盒子固定为全屏，靠 transform 落在卡片矩形上；opening=true 则卡片→全屏。
   刻意不给它任何 box-shadow——真机量过：在近全屏的缩放层上挂模糊阴影（不管是动画还是静态），
   每次缩放都要重新光栅化，一次转场掉 4–9 帧、最差 54ms；去掉后 0 帧超 33ms、max 17.6ms。
   幽灵铺满时外阴影本来就在视口外，所以"淡出"这个观感不需要真的去画它。 */
function shGhost(r, rad, opening) {
  var W = window.innerWidth, H = window.innerHeight;
  var A = opening ? r : { left: 0, top: 0, width: W, height: H };
  var B = opening ? { left: 0, top: 0, width: W, height: H } : r;
  var bg0 = opening ? shTok("--raise") : shTok("--paper");
  var bg1 = opening ? shTok("--paper") : shTok("--raise");
  var kf = [], n = 8;
  for (var i = 0; i <= n; i++) {
    var p = i / n;
    var w = A.width + (B.width - A.width) * p, h = A.height + (B.height - A.height) * p;
    var sx = w / W, sy = h / H, rr = rad * (opening ? 1 - p : p);
    var f = {
      offset: p,
      transform: "translate(" + (A.left + (B.left - A.left) * p) + "px,"
                         + (A.top + (B.top - A.top) * p) + "px) scale(" + sx + "," + sy + ")",
      borderRadius: (rr / sx) + "px / " + (rr / sy) + "px"
    };
    if (i === 0) { f.backgroundColor = bg0; }
    if (i === n) { f.backgroundColor = bg1; }
    kf.push(f);
  }
  var g = document.createElement("div");
  g.className = "share-ghost";
  g.style.width = W + "px";
  g.style.height = H + "px";
  document.body.appendChild(shTrack(g));
  shAnim(g, kf, opening ? SH_IN : SH_OUT);
  return g;
}

/* 文字飞进 .q-head：克隆体按"终点"排版摆在终点矩形，位置用 transform 平移回去，
   字号则真的动画 font-size。
   不用 scale 模拟字号变化：缩放是把文字按一个尺寸光栅化后再放大/缩小，逐帧取整会让
   字形边界来回跳——矩形一动不动，看着却是"卡片在抖"。规格要的"字号渐变"本来也是这个意思。
   返回时把终点换成原卡片上的文字，方向和时长由调用方给（dur 缺省走进入的 300ms）；
   text 用来只飞题库名——#qSub 里还拼着"· 1 / 320"，整段飞回卡片会把进度也带进去。 */
function shFlyLabel(src, dst, dur, text) {
  if (!src || !dst) return;
  var a = src.getBoundingClientRect(), b = dst.getBoundingClientRect();
  var cs = getComputedStyle(dst), ss = getComputedStyle(src);
  var el = document.createElement("div");
  el.className = "share-fly";
  el.textContent = text == null ? src.textContent : text;
  el.style.left = b.left + "px";
  el.style.top = b.top + "px";
  el.style.width = b.width + "px";
  el.style.fontFamily = cs.fontFamily;
  el.style.fontWeight = cs.fontWeight;
  el.style.color = cs.color;
  el.style.textAlign = cs.textAlign;
  document.body.appendChild(shTrack(el));
  var dx = a.left + a.width / 2 - b.left - b.width / 2;
  var dy = a.top + a.height / 2 - b.top - b.height / 2;
  shAnim(el, [
    { transform: "translate(" + dx + "px," + dy + "px)", fontSize: ss.fontSize, lineHeight: ss.lineHeight },
    { transform: "translate(0,0)", fontSize: cs.fontSize, lineHeight: cs.lineHeight }
  ], dur || SH_FLY);
}

/* 次要元素"随容器放大淡出"：幽灵是盖在列表上的纯色矩形，原元素开场就被压住，
   所以克隆一份到飞行层上让它当着用户的面消失，而不是凭空没了。cloneNode 保住原有样式。
   只用于 HTML 元素：内联 <svg> 的 className 是只读对象，改它会写坏 class。 */
function shRider(el, dy, dur) {
  if (!el) return;
  var r = el.getBoundingClientRect();
  var c = el.cloneNode(true);
  c.setAttribute("class", (el.getAttribute("class") ? el.getAttribute("class") + " " : "") + "share-fly");
  c.style.position = "fixed";
  c.style.left = r.left + "px";
  c.style.top = r.top + "px";
  c.style.width = r.width + "px";
  c.style.height = r.height + "px";
  c.style.margin = "0";
  document.body.appendChild(shTrack(c));
  shAnim(c, [{ opacity: 1, transform: "translateY(0)" },
             { opacity: 0, transform: "translateY(" + (dy || 0) + "px)" }], dur || 220);
}

function shOpen() {
  var card = shCard();
  if (!card) { shPlain(); return; }
  var r = card.getBoundingClientRect(), rad = shRadius(card);
  /* 矩形塌成 0（祖先被 display:none 藏掉）时，圆角补偿会除零，
     Chrome 直接把那一帧判为非法整帧丢弃，转场会退化成硬切 —— 不如老老实实走淡入 */
  if (!r.width || !r.height) { SH = null; shPlain(); return; }
  card.style.opacity = "0";
  shHold(function () { card.style.opacity = ""; });
  shGhost(r, rad, true);
  if (SH.tf) {
    /* 入口 A：题型名飞进大标题；数量就地淡出，语义由进度条接替；
       图标不单独处理——它就在卡片矩形上，幽灵一盖住就是"直接淡出" */
    shFlyLabel(card.querySelector("b"), document.getElementById("qTitle"));
    shRider(card.querySelector("i"));
  } else {
    /* 入口 B：题库名飞进副标题，大标题由 render() 填好的题型名自然浮出，不飞 */
    shFlyLabel(card.querySelector(".bk-name"), document.getElementById("qSub"));
    shRider(card.querySelector(".bk-pct"));
    shRider(card.querySelector(".bk-sub"));
    shRider(card.querySelector(".bk-acts"), 8);   /* 三个按钮整体下滑 8px 淡出 */
  }
  shAt(SH_IN, shLand);
}

/* 落位：幽灵铺满那一帧 #quiz 上位。两者此刻底色相同，所以关掉过渡直接换层看不出来。
   大标题不淡入——飞行标签刚停在同一个位置，再淡一次就是闪。 */
function shLand() {
  var quiz = document.getElementById("quiz");
  quiz.classList.add("snap", "on");
  shAbort();
  shContent();
  shAt(SH_LAND + 300, function () { quiz.classList.remove("snap"); });
}

/* 没有起点卡片的入口（背题/错题本/收藏/交卷回看）：走 #quiz 自带的 180ms 淡入，同样不硬切 */
function shPlain() {
  document.getElementById("quiz").classList.add("on");
  if (!shRM()) shContent();
}

function shUp(el, delay) {
  if (!el) return null;
  return shAnim(el, [{ opacity: 0, transform: "translateY(10px)" },
                     { opacity: 1, transform: "translateY(0)" }], 180, delay);
}

function shContent() {
  var quiz = document.getElementById("quiz");
  shUp(quiz.querySelector(".track"), 40);
  var bar = document.getElementById("qBar");
  if (bar) {                                   /* 进度条从 0 长到当前进度 */
    var w = bar.style.width;
    bar.style.transition = "none";
    bar.style.width = "0";
    void bar.offsetWidth;
    bar.style.transition = "";
    bar.style.width = w;
  }
  shUp(quiz.querySelector(".stem-card"), 80);
  var opts = quiz.querySelectorAll("#qbody .opt");
  if (opts.length) {
    for (var i = 0; i < opts.length; i++) shUp(opts[i], 120 + i * 40);   /* ABCD 错峰 40ms */
  } else {
    shUp(quiz.querySelector(".q-input"), 120);
  }
  QFOOT_A = shUp(quiz.querySelector(".q-foot"), 160);
}

/* ---------- 输入框：全屏放大 + 键盘让位 ----------
   键盘这事原生早就告诉我们了：MainActivity 把键盘高度写进 --sab（导航栏 48 上下，
   键盘一上来就 300+），所以判断不用猜 innerHeight/visualViewport。
   输入期间只做两件事：把悬浮条收下去（body.kb），把正在写的框滚到键盘上方；
   悬浮条原来贴底 bottom: calc(var(--sb) + 14px)，--sb 一涨就整块被抬到键盘正上方，
   一屏输入视野被它吃掉大半（真机截图确认过）。 */
var QFOOT_A = null;   /* 底条那次入场动画：fill:both，会一直盖住 CSS 的 transform，得先撤 */
function qFootFree() {
  if (QFOOT_A) { try { QFOOT_A.cancel(); } catch (e) {} QFOOT_A = null; }
}
function qSab() {
  try { return parseFloat(getComputedStyle(document.documentElement).getPropertyValue("--sab")) || 0; }
  catch (e) { return 0; }
}
/* 键盘占掉的可视高度：WebView 不 resize（innerHeight 始终 800），只能从 --sab 里减 */
function qVisBottom() { return window.innerHeight - Math.max(0, qSab()); }

function qInReset() {
  var b = document.body;
  if (!b) return;
  b.classList.remove("kb", "qinBig");
  var ta = document.getElementById("qText");
  if (ta) ta.classList.remove("big");
  var w = document.getElementById("qInWrap");
  if (w) w.classList.remove("big");
  qKbOn = false;
}

function qInBigOpen() {
  var w = document.getElementById("qInWrap");
  return !!(w && w.classList && w.classList.contains("big"));
}

/* 系统返回在全屏书写时只缩回输入框，不该一路退到首页（见 window.onBack） */
function qInCollapse() {
  if (qInBigOpen()) { toggleInputBig(); return true; }
  return false;
}

function toggleInputBig(ev) {
  if (ev && ev.stopPropagation) ev.stopPropagation();
  var ta = document.getElementById("qText");
  var wrap = document.getElementById("qInWrap");
  if (!ta || !wrap || ta.readOnly) return;
  var big = !wrap.classList.contains("big");
  ta.classList.toggle("big", big);
  wrap.classList.toggle("big", big);
  document.body.classList.toggle("qinBig", big);
  /* 放大/缩回都留在输入态：重新聚焦、插入点放回末尾，别让键盘掉下去 */
  setTimeout(function () {
    try { ta.focus(); } catch (e) {}
    var n = ta.value.length;
    try { ta.setSelectionRange(n, n); } catch (e) {}
    qInPin(ta);
  }, 60);
}

/* 把一个输入框锁进可视区：.q-body 是唯一滚动容器，滚它就行。
   量的是整格 .q-inwrap（含底下那条脚注），不然放大按钮会落在键盘下面 */
function qInPin(ta) {
  if (!ta || !ta.classList) return;
  if (ta.classList.contains("big")) return;      /* 铺满整屏，没什么可滚的 */
  var box = document.getElementById("qbody");
  if (!box || !document.body.classList.contains("kb")) return;
  var frame = document.getElementById("qInWrap") || ta;
  var r = frame.getBoundingClientRect(), b = box.getBoundingClientRect();
  var top = b.top + 8, bot = Math.min(b.bottom, qVisBottom()) - 20;
  if (bot - top < 60) return;                    /* 可视区已经挤没了，别硬滚 */
  if (r.bottom > bot) {
    box.scrollTop += r.bottom - bot;
    /* 滚到底也塞不下（比如框比可视区还高）：让框顶对齐 */
    if (frame.getBoundingClientRect().top < top) box.scrollTop += frame.getBoundingClientRect().top - top;
  } else if (r.top < top) {
    box.scrollTop += r.top - top;
  }
}

/* 键盘开合 = --sab 变化（原生随 IME 一起 setProperty），用属性监听比定时轮询准 */
var qKbOn = false;
function qKbSync() {
  var on = qSab() > 140;
  if (on === qKbOn) return;
  qKbOn = on;
  if (on) qFootFree();
  document.body.classList.toggle("kb", on);
  if (on) {
    var ta = document.getElementById("qText");
    if (ta && document.activeElement === ta) setTimeout(function () { qInPin(ta); }, 60);
  }
}
if (window.MutationObserver) {
  new MutationObserver(qKbSync).observe(document.documentElement,
    { attributes: true, attributeFilter: ["style"] });
}

document.addEventListener("focusin", function (ev) {
  var ta = ev.target;
  if (!ta || ta.tagName !== "TEXTAREA" || !ta.classList || !ta.classList.contains("q-input")) return;
  qKbSync();      /* 已经开着的键盘（换框）不会再有 --sab 变化 */
  setTimeout(function () { qKbSync(); if (document.activeElement === ta) qInPin(ta); }, 320);
});
document.addEventListener("focusout", function (ev) {
  var ta = ev.target;
  if (!ta || !ta.classList || !ta.classList.contains("q-input")) return;
  setTimeout(qKbSync, 160);
});
/* 点题面空白就等于「收起键盘」：底条回来，用户不用去找返回键 */
document.addEventListener("click", function (ev) {
  if (!document.body.classList.contains("kb")) return;
  var t = ev.target;
  if (!t || !t.closest) return;
  if (t.closest(".q-inwrap") || t.closest(".q-inback") || t.closest(".q-foot")) return;
  if (!t.closest("#qbody") && !t.closest(".stem-card")) return;
  var a = document.activeElement;
  if (a && a.classList && a.classList.contains("q-input")) a.blur();
});


function shClose() {
  if (shRM() || !SH) return false;
  var quiz = document.getElementById("quiz");
  var card = shCard();
  if (!card) { SH = null; return false; }
  /* 还在飞就按了返回：这一趟压根没落地，撤干净停在列表就行 */
  if (!quiz.classList.contains("on")) { SH = null; shAbort(); return true; }
  var rad = shRadius(card), r = card.getBoundingClientRect();
  if (!r.width || !r.height) { SH = null; return false; }
  /* 幽灵在 t=0 就建好开始缩，内容淡出与它并行。原来先淡 150ms 再放手，
     那 150ms 屏上什么都不动 —— 就是"退出后约 0.1 秒才看到缩回"。
     幽灵夹在 #quiz 底下，淡出这一段正好把它盖住，不会提前露出缩小的矩形。 */
  card.style.opacity = "0";
  shHold(function () { card.style.opacity = ""; });
  var ghost = shGhost(r, rad, false);
  shAnim(quiz, [{ opacity: 1 }, { opacity: 0 }], SH_OUT_FADE);
  var labSel = SH.tf ? "b" : ".bk-name";
  var labSrc = document.getElementById(SH.tf ? "qTitle" : "qSub");
  var labTx = SH.tf ? null : (S ? (S.title || subjName(S.subject)) : null);
  var c2 = null, lab = null;
  /* 幽灵缩到终点附近（SH_OUT_LAND 时已到目标尺寸的 98%）再和真卡片交叉淡入。
     之前幽灵全程是不透明纯色板：卡片矩形从返回第一帧空到第 450ms，内容要等
     幽灵移除才出现——用户报的"卡片空白约 0.5 秒"就是这一段。同一点把真卡片
     淡进来、幽灵同步淡出，两者背景同色，收尾重合，移除幽灵那一帧看不出来。
     阴影跟着卡片一起淡入，正好接上"圆角/背景/阴影复原"这一步。
     计时按整段转场的绝对时间挂，不套在淡出回调里面：回调晚到一点，
     交叉淡入也得在 SH_OUT 之前收完，不然幽灵会在半透明时被硬删。 */
  shAt(SH_OUT_LAND, function () {
    if (!c2) return;
    shAnim(ghost, [{ opacity: 1 }, { opacity: 0 }], SH_OUT - SH_OUT_LAND);
    shAnim(c2, [{ opacity: 0 }, { opacity: 1 }], SH_OUT - SH_OUT_LAND);
  });
  shAt(SH_OUT_FADE, function () {
    quiz.classList.remove("on", "snap");
    renderAll();
    /* 题库页的堆叠样式原本是下一帧才补的。这里量完卡片位置、造好飞行标签之后，
       中途再被 stackCards 改一次 transform 就对不上了，所以先同步补一次
       （rAF 那一趟再跑一遍是幂等的）。 */
    if (curTab === "bank") stackCards();
    c2 = shCard();
    if (!c2) return;
    /* renderAll 会重建列表，新节点得再藏一次，否则它会隔着幽灵露出来 */
    c2.style.opacity = "0";
    shHold(function () { c2.style.opacity = ""; });
    /* 卡片底下压着左滑露出的「改名/删除」面板。卡片淡入的这 225ms 是半透明的，
       面板会整块透出来——题库页返回时右侧闪一下就是它。给卡片垫一层同色底、
       面板先藏掉，淡入的只剩卡片内容；收尾随 shAbort 一起还原。 */
    var host = c2.parentNode;
    if (host && host.classList && host.classList.contains("swipe")) {
      host.style.background = "var(--raise)";
      host.style.borderRadius = "var(--r-card)";
      shHold(function () { host.style.background = ""; host.style.borderRadius = ""; });
      var acts = host.querySelector(".swipe-acts");
      if (acts) {
        acts.style.opacity = "0";
        shHold(function () { acts.style.opacity = ""; });
      }
    }
    lab = c2.querySelector(labSel);
    if (lab) {
      /* 这枚文字由飞行标签去落位；卡片同时淡入的话会在落点看到两个一样的字 */
      lab.style.visibility = "hidden";
      shHold(function () { lab.style.visibility = ""; });
      shFlyLabel(labSrc, lab, SH_OUT - SH_OUT_FADE, labTx);
    }
  });
  shAt(SH_OUT, function () { SH = null; shAbort(); });
  return true;
}

function startSession(mode, sid, tf, from, unit) {
  /* 从错题本整页层开始刷题时先把它收起：否则练习层 #quiz(z850) 会被 #wrongPage(z1100) 盖住，
     用户看到的是错题本、以为没反应，得再按一次系统返回才露出题目。 */
  var _wp = document.getElementById("wrongPage");
  if (_wp && _wp.classList && _wp.classList.contains("on") && typeof closeWrongPage === "function") closeWrongPage();
  /* 顺序练习接着上次退出那一题继续：题库页「继续刷」、首页待刷、最近练习
     都走这里，和退出时自动保存的是同一份快照。
     按章刷时不吃这份快照——快照里的题可能根本不在这一章，接着上回的位置
     会从别的章跳进来，看起来像「点了没反应就换题了」。 */
  if (mode === "practice" && !unit) {
    var r0 = findResume(sid, tf);
    if (r0 && restorePractice(r0, from)) return;
  }
  var pool = subjQs(sid, tf === "exam" ? null : tf, mode === "exam" ? null : unit);
  if (mode === "wrong") {
    pool = pool.filter(inWrong);
    if (!pool.length) { toast("错题本是空的"); return; }
  }
  if (mode === "star") {
    pool = pool.filter(function (q) { return prog[q.id] && prog[q.id].b; });
    if (!pool.length) { toast("还没有收藏题目"); return; }
  }
  var order = mode === "exam" ? paperOrder() : pool.map(function (q) { return q.id; });
  if (mode === "random" || mode === "wrong") shuffle(order);
  if (!order.length) {
    toast(unit ? "这一章里没有可刷的题" : (tf && isSubjective(tf) ? "这个题库里没有" + typeName(tf) : "这个分类下没有题目"));
    return;
  }

  var idx = 0;
  if (mode === "practice") {                       // 顺序练习：停在第一道没刷过的题
    for (var i = 0; i < order.length; i++) {
      if (!(prog[order[i]] && prog[order[i]].n > 0)) { idx = i; break; }
      if (i === order.length - 1) idx = 0;
    }
  }
  S = { subject: sid, mode: mode, tf: tf || "", order: order, idx: idx,
        title: mode === "exam" ? paperTitle() : "",
        state: mode === "exam" ? "running" : "",
        picks: {}, graded: {}, text: {}, self: {}, sub: {},
        started: Date.now(), dur: mode === "exam" ? examMin() * 60 : 0 };
  save();
  render();
  /* 上面任何一条数据检查不通过都会先 toast + return，幽灵压根不会创建，所以不存在残留 */
  shAbort();
  SH = (from && !shRM()) ? (from === "cat" ? { tf: tf } : { sid: sid }) : null;
  if (SH && !shCard()) SH = null;
  if (SH) shOpen(); else shPlain();
}

function q() { return byId[S.order[S.idx]]; }
function isExam() { return S && S.mode === "exam"; }
/* 考试状态：running 答题中 → submitting 交卷中 → submitted 已交卷 / abandoned 已放弃。
   交卷和放弃都要停表，且只认第一次，重复调用直接返回，免得一次操作出两份成绩。 */
function examDone() { return S && S.mode === "exam" && (S.state === "submitted" || S.state === "abandoned"); }
function isRecite() { return S && S.mode === "recite"; }
function noAns(cur) { return !cur.answer || !cur.answer.length; }
/* 主观题没有「答案字母」，参考答案单独放 ref 字段 */
function isSubjQ(cur) { return !!cur && isSubjective(cur.type); }
function typeName(t) {
  return { single: "单选题", multi: "多选题", judge: "判断题", fill: "填空题", short: "解答题" }[t] || "题目";
}
/* 列表里展示的「答案」：客观题拼字母，主观题给参考答案首段，没有就留空 */
function answerText(x) {
  if (!x) return "";
  if (isSubjective(x.type)) {
    var r = String(x.ref || "").trim();
    return r ? r.slice(0, 40) + (r.length > 40 ? "…" : "") : "未提供";
  }
  return (x.answer || []).join("");
}

function exitQuiz() {
  /* 答题页左上角那个返回箭头也走这里，所以考试中必须同样拦一道，
     否则绕过返回键就能把计时丢在后台 */
  if (isExam() && !examDone()) { askExitExam(); return; }
  if (!isExam()) save();
  qInReset();
  if (shClose()) return;                       /* 有起点卡片：由它负责让位与 renderAll */
  document.getElementById("quiz").classList.remove("on", "snap");
  shAbort();
  renderAll();
}

/* ================= 答题页渲染 ================= */
function render() {
  if (!S || !S.order || !S.order.length || !S.order[S.idx]) return;
  var cur = q();
  document.getElementById("qTitle").textContent = isExam() ? "模拟考试" : typeName(cur.type);
  document.getElementById("qSub").textContent = (S.title || subjName(S.subject)) + " · " + (S.idx + 1) + " / " + S.order.length;
  document.getElementById("qBar").style.width = ((S.idx + 1) / S.order.length * 100) + "%";

  var subj = isSubjQ(cur);
  /* 无答案题：作答过之后仍不亮「对错」，但把上次选的标回去，并把解析放开 */
  var seenNA = !subj && noAns(cur) && !!(S.seen && S.seen[cur.id]);
  if (seenNA && !(S.picks[cur.id] || []).length) {
    var pk0 = P(cur.id).pk;
    if (pk0) { S.picks[cur.id] = pk0.split(""); }
  }
  var picks = S.picks[cur.id] || [];
  /* 主观题没有「判分」，只有「已核对 / 未核对」；作答内容单独存在 S.text 里 */
  var text = (S.text && S.text[cur.id]) || "";
  /* 主观题只分「作答过 / 没作答」：自评那套已撤掉，不判对错 */
  var submitted = subj && (isRecite() || !!(S.sub && S.sub[cur.id]));
  var done = subj ? submitted : ((isExam() || noAns(cur)) ? false : S.graded[cur.id] !== undefined);
  var reveal = subj ? (submitted && !isExam()) : (done || (isRecite() && !noAns(cur)) || seenNA);

  var tagText = subj
    ? (submitted && !isRecite() ? "已作答" : typeName(cur.type))
    : (reveal ? (S.graded[cur.id] === 1 ? "回答正确" : S.graded[cur.id] === 0 ? "回答错误" : typeName(cur.type)) : typeName(cur.type));
  var h = '<div class="stem-card"><div class="tagrow">' +
            '<span class="tag' + ((!subj && reveal && S.graded[cur.id] === 1) ? " solid" : "") + '">' +
              tagText + "</span>" +
            '<span class="tag">' + esc(subjName(cur.subject)) + "</span>" +
          '</div><div class="stem">' + esc(cur.stem) + "</div>" +
          (cur.note ? '<div class="note">' + esc(cur.note) + "</div>" : "") +
          (!subj && noAns(cur) ? '<div class="note">题源未标注本题答案 · 此题不判分</div>' : "") +
        "</div>";

  if (subj) {
    /* 主观题：先自己写，再对照参考答案。全程不显示对错——没有判分规则就
       不能给出一个假的「回答正确」，那会直接教错人。 */
    /* 只有解答题给「全屏书写」：填空的答案本来就是半行代码，放大反而更难写 */
    var zoom = cur.type === "short" && !isRecite();
    var cnt = String(text || "").length;
    h += '<div class="opts">' +
           '<div class="q-inwrap" id="qInWrap">' +
             '<textarea class="q-input' + (zoom ? "" : " sm") + '" id="qText" placeholder="' +
               (cur.type === "fill" ? "在这里填写答案" : "先自己写下要点，再展开参考答案对照") + '"' +
               (isRecite() ? " readonly" : "") + ">" + esc(text) + "</textarea>" +
             (zoom ? '<i class="q-infade"></i>' : "") +
             (zoom ?
               '<div class="q-inbar">' +
                 '<span class="q-incnt" id="qInCnt">' + cnt + ' 字</span>' +
                 /* mousedown 拦一下：按钮抢焦点会把键盘收掉，放大/缩回都不该打断输入 */
                 '<button class="q-infull" id="qInBtn" tabindex="-1"' +
                   ' onmousedown="event.preventDefault()" onclick="toggleInputBig(event)">' +
                   '<svg class="ico" viewBox="0 0 24 24"><path d="M9 4H4v5M15 20h5v-5"/></svg>全屏' +
                 "</button>" +
               "</div>" : "") +
           "</div>" +
           (zoom ?
             '<button class="q-inback" id="qInBack" tabindex="-1"' +
               ' onmousedown="event.preventDefault()" onclick="toggleInputBig(event)">' +
               '<svg class="ico" viewBox="0 0 24 24"><path d="M9 4H4v5M15 20h5v-5"/></svg>缩回' +
             "</button>" : "") +
         "</div>";
    /* 和选择题一样：没作答之前不亮参考答案；考试里交卷前也不亮 */
    if (reveal) {
      var ref = String(cur.ref || "").trim();
      var refShut = !!(S.refShut && S.refShut[cur.id]);
      h += '<button class="fold-head ref-head' + (refShut ? "" : " open") + '"' +
             ' onclick="toggleRef(event)">参考答案' +
             '<svg class="ico ar" viewBox="0 0 24 24" style="width:16px;height:16px">' +
               '<path d="M6 9l6 6 6-6"/></svg></button>' +
           '<div class="fold" id="refFold"><div class="explain">' +
             (ref ? esc(ref) : "（题库未提供参考答案，可对照解析自己判断）") + "</div></div>";
    }
    if (!isRecite() && !submitted) {
      h += '<div class="selfcheck"><button class="pri" onclick="submitSub()">提交，对照答案</button></div>';
    }
    h += '<div class="subj-tip">' +
      (isExam() ? "考试中不显示参考答案，交卷后不计分。"
                : cur.type === "fill"
                  ? "提交后自动对照参考答案；填错会进错题本（不计入正确率）。"
                  : "提交后对照参考答案；解答题没有唯一答案，答错可点「标记错题」。") + "</div>";
  } else {
    h += '<div class="opts">';
    cur.options.forEach(function (o) {
      var k = o[0], cls = "opt", m = "";
      if (reveal) {
        var isAns = cur.answer.indexOf(k) >= 0, picked = picks.indexOf(k) >= 0;
        if (noAns(cur)) {
          /* 没有答案就没有「对/错」可言：只把上次选的标出来，别的选项不压暗 */
          if (picked) { cls += " sel"; m = "✓"; }
        }
        else if (isAns && picked) { cls += " right"; m = "✓"; }
        else if (isAns) { cls += " miss"; m = "答案"; }
        else if (picked) { cls += " wrong"; m = "✕"; }
        else cls += " dim";
      } else if (picks.indexOf(k) >= 0) {
        cls += " sel"; m = "✓";
      }
      h += '<button class="' + cls + '" data-k="' + k + '" onclick="pick(&quot;' + k + '&quot;)">' +
             '<span class="k">' + k + '</span><span class="v">' + esc(o[1]) + '</span><span class="m">' + m + "</span></button>";
    });
    h += "</div>";
  }

  if (done && !subj) {
    var okk = S.graded[cur.id] === 1;
    h += '<div class="verdict"><span class="mk">' + (okk ? "✓" : "✕") + "</span>" +
         '<span class="tx"><b>' + (okk ? "回答正确" : "回答错误") + "</b><i>正确答案 " +
         cur.answer.join("") + (okk ? "" : " · 已放进错题本") + "</i></span></div>";
  }
  if (reveal) {
    var ex = (cur.explain || "").trim();
    /* 解析来源必须让他看得见：题源原文 vs 按知识点撰写，可信度不是一回事 */
    var src = ex ? (cur.ex_src === "题源" ? "题源" : "编写") : "";
    h += '<button class="fold-head' + (foldOpen ? " open" : "") + '" id="exHead" onclick="toggleFold(event)">' +
           (subj ? "解析" : (noAns(cur) ? "解析" : "答案 " + cur.answer.join("") + " · 解析")) +
           (src ? '<span class="tag src">' + src + "</span>" : "") +
           '<svg class="ico ar" viewBox="0 0 24 24" style="width:16px;height:16px"><path d="M6 9l6 6 6-6"/></svg>' +
         "</button>" +
         '<div class="fold" id="fold"><div class="explain">' +
           (ex ? esc(ex) : (subj ? "（题库未提供解析）" : "（题源未提供本题答案与解析）")) + "</div></div>";
  }

  h += '<div class="tools">' +
         '<button class="' + (P(cur.id).b ? "on" : "") + '" onclick="toggleStar()">' +
           '<svg class="ico" viewBox="0 0 24 24"><path d="M12 4l2.4 5 5.6.7-4.1 3.8 1.1 5.5-5-2.8-5 2.8 1.1-5.5L4 9.7 9.6 9z"/></svg>收藏</button>' +
         '<button class="' + (inWrong(cur) ? "on" : "") + '" onclick="toggleWrong()">' +
           '<svg class="ico" viewBox="0 0 24 24"><path d="M6 21V4h11l-1.6 4L17 12H6"/></svg>' +
           (inWrong(cur) ? "移出错题本" : "标记错题") + "</button>" +
       "</div>";

  /* 换题会整块重画 #qbody：全屏输入 / 键盘态要跟着退掉，不然底条一直藏着 */
  if (document.body.classList.contains("qinBig")) qInReset();
  document.getElementById("qbody").innerHTML = h;
  optBounce();          /* 题面刚被整块重画，按压回弹要补挂到新节点上 */
  var ta = document.getElementById("qText");
  if (ta) {
    /* 输入即存：切题、退到后台、被杀进程都不该丢掉刚敲的字 */
    ta.addEventListener("input", function () {
      if (!S) return;
      if (!S.text) S.text = {};
      S.text[cur.id] = ta.value;
      save();
      var c = document.getElementById("qInCnt");
      if (c) c.textContent = ta.value.length + " 字";
    });
  }
  document.getElementById("btnPrev").disabled = S.idx === 0;
  var ba = document.getElementById("btnAct");
  var baTxt =
    isExam() ? (S.idx === S.order.length - 1 ? "交卷" : "下一题")
    : subj ? "下一题"
    : (isRecite() || noAns(cur) || done) ? "下一题" : "确认";
  /* 「确认」判完变「下一题」是同一颗按钮换了职责，文字硬切会让人以为是两颗按钮 */
  if (ba.textContent !== baTxt) {
    ba.textContent = baTxt;
    if (ba.animate && !qReduceMotion()) {
      ba.animate([{ opacity: .3, transform: "translateY(3px)" }, { opacity: 1, transform: "translateY(0)" }],
                 { duration: 200, easing: EASE });
    }
  }
  var pill = document.getElementById("qPill");
  var pct = Math.round(doneCount() / S.order.length * 100);
  if (isExam()) { tick(); }
  else { pill.textContent = "本组完成度 " + pct + "%"; }
  syncFold();
  syncRefFold();
  /* 换题时由 go() 置位，这里统一触发进场；普通重画（选项、收藏、折叠）不走这一套 */
  if (qSwapDir) { var qd = qSwapDir; qSwapDir = 0; qEnter(qd); }
}

/* 解析折叠：容器高度与内容同步变化，箭头同步转 180° */
function syncFold() {
  var f = document.getElementById("fold");
  if (!f) return;
  f.style.transition = "none";
  f.style.height = foldOpen ? f.scrollHeight + "px" : "0px";
  void f.offsetHeight;
  f.style.transition = "";
}
/* 参考答案折叠：与解析同一套动画，但状态按题记（S.refShut），切回来还是收起 */
function syncRefFold() {
  var f = document.getElementById("refFold");
  if (!f) return;
  var cur = q();
  var shut = !!(cur && S.refShut && S.refShut[cur.id]);
  f.style.transition = "none";
  f.style.height = shut ? "0px" : ((f.scrollHeight || 0) + "px");
  void f.offsetHeight;
  f.style.transition = "";
}
function toggleRef(ev) {
  if (ev && ev.stopPropagation) ev.stopPropagation();
  var cur = q(), f = document.getElementById("refFold");
  if (!cur || !f) return;
  if (!S.refShut) S.refShut = {};
  var shut = !S.refShut[cur.id];
  S.refShut[cur.id] = shut ? 1 : 0;
  var head = document.querySelector("#qbody .ref-head");
  if (head) { if (shut) head.classList.remove("open"); else head.classList.add("open"); }
  f.style.height = shut ? "0px" : ((f.scrollHeight || 0) + "px");
  if (!shut) setTimeout(function () { f.style.height = "auto"; }, 320);
  save();
}
function toggleFold(ev) {
  if (ev && ev.stopPropagation) ev.stopPropagation();
  var f = document.getElementById("fold"), head = document.getElementById("exHead");
  if (!f) return;
  foldOpen = !foldOpen;
  if (head) { if (foldOpen) head.classList.add("open"); else head.classList.remove("open"); }
  f.style.height = f.scrollHeight + "px";
  void f.offsetHeight;
  if (foldOpen) {
    f.style.height = f.scrollHeight + "px";
    setTimeout(function () { if (foldOpen) f.style.height = "auto"; }, 320);
  } else {
    f.style.height = "0px";
  }
}

/* ================= 交互 ================= */
function pick(k) {
  if (!S) return;
  if (examDone()) return;
  var cur = q();
  if (isSubjQ(cur)) return;        /* 主观题没有选项，这个入口不该被触发 */
  if (isRecite()) { go(1); return; }
  if (noAns(cur)) {
    var p0 = S.picks[cur.id] || (S.picks[cur.id] = []);
    if (cur.type === "multi") { var i0 = p0.indexOf(k); if (i0 >= 0) p0.splice(i0, 1); else p0.push(k); }
    else S.picks[cur.id] = [k];
    save(); render(); return;
  }
  var picks = S.picks[cur.id] || (S.picks[cur.id] = []);
  if (cur.type === "multi") {
    var i = picks.indexOf(k);
    if (i >= 0) picks.splice(i, 1); else picks.push(k);
    render();
  } else if (isExam()) {
    S.picks[cur.id] = [k];
    render();
  } else {
    S.picks[cur.id] = [k];
    grade([k]);
  }
  save();
}

function act() {
  if (!S) return;
  if (examDone()) return;
  var cur = q();
  /* 主观题只有「下一题」一种动作，判分与自评都在页面上的按钮里 */
  if (isSubjQ(cur)) { go(1); return; }
  if (noAns(cur)) {
    markNoAns(cur);
    /* 考卷的最后一题正好没有答案：这里必须照常交卷，否则整场卡在最后一题出不去 */
    if (isExam() && S.idx === S.order.length - 1) submitExam(); else go(1);
    return;
  }
  if (isExam()) { if (S.idx === S.order.length - 1) submitExam(); else go(1); return; }
  if (isRecite()) { go(1); return; }
  if (S.graded[cur.id] !== undefined) { go(1); return; }
  grade(S.picks[cur.id] || []);
  save();
}

/* 题源没标答案的客观题：判不了对错，但「刷过」要算数——不然整本无答案的题库
   刷到底完成度还是 0%。记一次练习、记下选了哪些（下次进来能标出来），
   正确率和错题本一律不碰。 */
function markNoAns(cur) {
  var p = P(cur.id);
  p.n++; p.t = Date.now();
  var pk = (S.picks && S.picks[cur.id]) || [];
  if (pk.length) p.pk = pk.join("");
  if (!S.seen) S.seen = {};
  S.seen[cur.id] = 1;
  memDay(1);
  save();
}
function same(a, b) {  if (a.length !== b.length) return false;
  return a.slice().sort().join("") === b.slice().sort().join("");
}

function grade(picks) {
  var cur = q();
  if (isSubjQ(cur)) return;        /* 主观题走 submitSub，永远不进自动判分 */
  if (!picks.length && cur.type === "multi") { toast("请先选择选项"); return; }
  var ok = same(picks, cur.answer) ? 1 : 0;
  S.graded[cur.id] = ok;
  foldOpen = set.autoExp !== false;
  var p = P(cur.id);
  p.n++; p.last = ok; p.t = Date.now();
  if (!ok) { p.w++; p.in = 1; }
  memDay(ok);
  vibrate(ok ? [25, 30, 25] : [70, 60, 70, 60, 160]);
  render();
  toast(ok ? "✓ 回答正确" : "✕ 回答错误，正确答案 " + cur.answer.join(""));
  var body = document.getElementById("qbody"), quiz = document.getElementById("quiz");
  void body.offsetWidth;
  if (!ok) body.classList.add("shake");
  quiz.classList.add("q-flash");
  setTimeout(function () { body.classList.remove("shake"); quiz.classList.remove("q-flash"); }, 700);
}

/* 主观题：先作答，提交之后才展开参考答案（和选择题的先后顺序一致）。 */
/* 填空自动比对：只做「同一答案」的归一化比较，模糊语义不猜。
   解答题没有可判的唯一答案，保留「标记错题」手动加。 */
function normAns(s) {
  return String(s || "").toLowerCase()
    .replace(/[\s，。、；：！？“”‘’"'（）()【】\[\]<>《》,.;:!?\-_/\|]/g, "");
}
function submitSub() {
  var cur = q();
  if (!cur) return;
  if (!S.sub) S.sub = {};
  if (!S.sub[cur.id]) {
    var p = P(cur.id);
    p.n++;                 /* 作答过（算完成度） */
    p.t = Date.now();
    if (cur.type === "fill") {
      var ref = String(cur.ref || "").trim();
      var got = String((S.text && S.text[cur.id]) || "").trim();
      if (ref && got) {
        if (normAns(got) === normAns(ref)) {
          p.last = 1;
          memDay(1);
        } else {
          p.last = 0;
          p.w++;
          p.in = 1;          /* 填空答错自动进错题本 */
          memDay(0);
          toast("答错了，已加入错题本");
        }
      }
    }
  }
  S.sub[cur.id] = 1;
  render();
  save();
}

/* ---------- 换题：带方向感的两层交接 ----------
   原来 go() 是「整块 opacity:0 + 位移 → 等 130ms → 换 innerHTML → 淡回来」，
   中间那一下空档就是"生硬"的来源：眼睛先看到题没了，再看到题来了。
   现在把顺序倒过来——先把旧题面拍成一张静态快照（.q-ghost）盖在原位，
   新题面立刻渲染在下面，快照往"来路的反方向"滑走淡出，新题面从行进方向顶上来。
   方向由 d 决定：下一题(d=1) 旧页向左走、新页从右侧来；上一题正好反过来。
   为什么用快照而不是渲染两份 DOM：题面里的折叠块、文本框都带状态，复制一份会跑两套，
   而快照是一次性静态图，没有第二份状态可言。全程只动 transform / opacity，走合成层。 */
var qSwapDir = 0, qBodyAnim = null;
/* 整页推进的两个参数：旧页让位与新页进场必须用同一组，位移才能始终拼合成一张连续画面 */
var Q_SLIDE = 280, Q_EASE = "cubic-bezier(.25,.75,.2,1)";
function qReduceMotion() {
  /* 系统级「减弱动态效果」直接给静态切换，别跟无障碍设置对着干 */
  try { return !!(window.matchMedia && window.matchMedia("(prefers-reduced-motion: reduce)").matches); }
  catch (e) { return false; }
}
/* 快照对齐 .q-body 的位置与尺寸，内容按当前滚动位移摆好，所以拍下来的是"用户正在看的那一屏" */
function qGhostOut(d) {
  var el = document.getElementById("qbody"), quiz = document.getElementById("quiz");
  if (!el || !quiz || !el.innerHTML) return;
  /* 连点「下一题」时上一张快照可能还在飞：先清掉，免得两张半透明的快照叠在一起 */
  var olds = quiz.querySelectorAll(".q-ghost"), oi;
  for (oi = 0; oi < olds.length; oi++) olds[oi].parentNode.removeChild(olds[oi]);
  var r = el.getBoundingClientRect();
  var g = document.createElement("div"), inn = document.createElement("div");
  g.className = "q-ghost";
  g.style.left = r.left + "px";
  g.style.top = r.top + "px";
  g.style.width = r.width + "px";
  g.style.height = r.height + "px";
  inn.className = "q-ghost-in";
  inn.style.marginTop = (-el.scrollTop) + "px";
  inn.innerHTML = el.innerHTML;
  /* textarea 的 value 不在 innerHTML 里，单独搬一份，否则快照里会空一拍 */
  var a = el.querySelectorAll("textarea"), b = inn.querySelectorAll("textarea"), i;
  for (i = 0; i < a.length && i < b.length; i++) b[i].value = a[i].value;
  g.appendChild(inn);
  quiz.appendChild(g);
  var gone = false;
  function bite() {
    if (gone) return;
    gone = true;
    if (g.parentNode) g.parentNode.removeChild(g);
  }
  if (!g.animate || qReduceMotion()) { bite(); return; }
  /* 整页推进：旧页平移整整一屏宽度让出去，新页同时从对面推上来。
     两边的时长曲线必须完全一致，位移才始终拼在一起——所以这里不做任何缩放/淡出：
     一旦叠上淡出，中段就会变成"两页文字互相透出来"的重影，看着像残影不像翻页。 */
  var w = r.width;
  var anim = g.animate(
    [{ transform: "translateX(0px)" }, { transform: "translateX(" + (d > 0 ? -w : w) + "px)" }],
    { duration: Q_SLIDE, easing: Q_EASE, fill: "forwards" });
  anim.onfinish = bite;
  anim.oncancel = bite;
  setTimeout(bite, Q_SLIDE + 160); /* onfinish 丢了的兜底：绝不留一张快照挂在页面上 */
}
/* 新题面进场：跟着旧页一起"整页推进"，落位后选项再逐条落定。
   ⚠ 淡入的终点必须取元素自己 CSS 里的透明度：判分过的题里没选中的选项是 .opt.dim（.45）。
   写死 1 的话，跑完就整帧从 1 掉到 .45——那就是"做过的题和没做过的题互相切换时会闪一下"的真凶。 */
function qEnter(d) {
  var body = document.getElementById("qbody");
  if (!body || !body.animate || qReduceMotion()) return;
  var w = body.clientWidth || 360, sx = d > 0 ? 1 : -1, i, list;
  /* 起点是旧页刚让出来的那一屏，两个画面全程左右相邻、不重叠 */
  qBodyAnim = body.animate(
    [{ transform: "translateX(" + (sx * w) + "px)" }, { transform: "translateX(0px)" }],
    { duration: Q_SLIDE, easing: Q_EASE });
  /* 推进途中整块题面不吃点击：选项正在横移，手指落下去会命中隔壁那一行。
     底部「上一题/确认」在 q-foot 上，不受影响，连点照常能翻页 */
  body.style.pointerEvents = "none";
  var unlock = function () { body.style.pointerEvents = ""; };
  qBodyAnim.onfinish = unlock;
  qBodyAnim.oncancel = unlock;
  setTimeout(unlock, Q_SLIDE + 90);
  function to(el) {
    var v = parseFloat(getComputedStyle(el).opacity);
    return isNaN(v) ? 1 : v;
  }
  function lift(el, delay, dy, dur) {
    if (!el || !el.animate) return;
    el.animate([{ opacity: 0, transform: "translateY(" + dy + "px)" },
                { opacity: to(el), transform: "translateY(0px)" }],
               { duration: dur || 240, delay: delay, easing: EASE, fill: "backwards" });
  }
  /* 选项在页面快停稳时才开始落，像把一叠卡片按顺序放到桌上 */
  list = body.querySelectorAll(".opt");
  for (i = 0; i < list.length; i++) lift(list[i], 150 + i * 20, 14, 240);
  lift(body.querySelector(".q-input"), 140, 10, 240);
  /* 判分结果条不在这里动：它自带 CSS pop，两边同时写 transform 会互相打架 */
  lift(body.querySelector(".fold-head"), 220, 10, 220);
  lift(body.querySelector(".explain"), 230, 10, 220);
  lift(body.querySelector(".subj-tip"), 230, 10, 220);
  lift(body.querySelector(".tools"), 250, 10, 220);
  /* 顶部：题号往来的方向翻一下，进度条被"顶"一下——和页面一起给出"翻过去了"的反馈 */
  var sub = document.getElementById("qSub"), bar = document.querySelector("#quiz .track");
  if (sub && sub.animate) {
    sub.animate([{ opacity: 0, transform: "translateY(" + (d > 0 ? -9 : 9) + "px)" },
                 { opacity: 1, transform: "translateY(0)" }],
                { duration: 260, delay: 40, easing: EASE, fill: "backwards" });
  }
  if (bar && bar.animate) {
    bar.animate([{ transform: "scaleY(1)" }, { transform: "scaleY(2.2)", offset: .4 }, { transform: "scaleY(1)" }],
                { duration: 320, easing: EASE });
  }
  var pill = document.getElementById("qPill");
  if (pill && pill.animate) {
    pill.animate([{ opacity: 0 }, { opacity: to(pill) }],
                 { duration: 280, delay: 120, easing: EASE, fill: "backwards" });
  }
}
/* 到顶/到底的那一下：轻微回弹比干瞪眼好，但不许抖动幅度大到像报错 */
function qEdge(d) {
  var el = document.getElementById("qbody");
  if (!el || !el.animate || qReduceMotion()) return;
  var x = d > 0 ? -7 : 7;
  el.animate([{ transform: "translateX(0)" }, { transform: "translateX(" + x + "px)", offset: .35 },
              { transform: "translateX(0)" }], { duration: 240, easing: "ease-out" });
}

function go(d) {
  if (!S) return;
  if (examDone()) return;          /* 已经交卷/放弃了，不再碰会话，也不给第二次交卷机会 */
  var n = S.idx + d;
  if (n < 0) { qEdge(-1); return; }
  if (n >= S.order.length) {
    /* 最后一题再往后滑 = 交卷。这里必须 return，不能落进下面的换题动画：
       否则 S 已被 submitExam 清空，setTimeout 里的 render 会踩到 null。 */
    if (isExam()) submitExam();
    else { toast("已到本组最后一题"); qEdge(1); }
    return;
  }
  /* 顺序不能反：先拍旧题面的快照，再换 S.idx 与内容，否则拍到的就是新题 */
  if (qBodyAnim) {                       /* 上一页还在飞就又点了一下：先落位，快照才不会拍歪 */
    try { qBodyAnim.cancel(); } catch (e) {}
    qBodyAnim = null;
  }
  qGhostOut(d);
  S.idx = n;
  var el = document.getElementById("qbody");
  if (el) el.scrollTop = 0;        /* 新的一题从顶上开始看 */
  qSwapDir = d;                    /* 交给 render 末尾触发进场 */
  render();
  save();
}

function toggleStar() {
  var p = P(q().id);
  p.b = p.b ? 0 : 1;
  toast(p.b ? "已加入收藏" : "已取消收藏");
  render(); save();
}
function toggleWrong() {
  var cur = q(), p = P(cur.id);
  p.in = inWrong(cur) ? 0 : 1;
  toast(p.in ? "已放进错题本" : "已移出错题本");
  render(); save();
}

/* 已作答计数：客观题按判分、主观题按「提交过」 */
function doneCount() {
  var n = 0;
  if (!S || !S.order) return 0;
  S.order.forEach(function (id) {
    var c = byId[id];
    if (!c) return;
    if (isSubjective(c.type)) { if (S.sub && S.sub[id]) n++; }
    else if (S.graded[id] !== undefined) n++;
    else if (S.seen && S.seen[id]) n++;      /* 无答案题：作答过就算完成 */
  });
  return n;
}
function submitExam() {
  if (!S || !isExam()) return;
  if (S.state !== "running") return;      /* 倒计时、交卷按钮、最后一题滑动共用这一道闸 */
  S.state = "submitting";
  var right = 0, scored = 0;
  S.order.forEach(function (id) {
    var cur = byId[id];
    if (!cur || !isObjective(cur.type)) return;   /* 主观题不进卷，万一混进来也不能按对错算 */
    if (noAns(cur)) return;
    var ok = same(S.picks[id] || [], cur.answer) ? 1 : 0;
    S.graded[id] = ok; scored++;
    var p = P(id); p.n++; p.last = ok; p.t = Date.now();
    memDay(ok);
    if (ok) right++; else { p.w++; p.in = 1; }
  });
  var subjN = S.order.filter(function (id) {
    var c = byId[id];
    return c && isSubjective(c.type);
  }).length;
  /* 题源没标答案的题不进分数：说清楚少算了多少道，别让分数看着像算错 */
  var noAnsN = S.order.filter(function (id) {
    var c = byId[id];
    return c && isObjective(c.type) && noAns(c);
  }).length;
  var score = scored ? Math.round(right / scored * 100) : 0;
  var sid = S.subject;
  S.state = "submitted";
  S = null;
  localStorage.removeItem(LS.j);
  save();
  document.getElementById("quiz").classList.remove("on");
  renderAll();
  glass({
    icon: score >= 60 ? "✓" : "✕",
    big: score,
    title: score >= 60 ? "通过" : "未通过",
    desc: "答对 " + right + " / " + scored + " 题" +
           (noAnsN ? "；另有 " + noAnsN + " 道题题源未标注答案，未计分" : "") +
           (subjN ? "；另有 " + subjN + " 道主观题不计分" : "") + "，错题已进错题本",
    ok: ["回首页", function () { goTab("home"); }],
    no: ["看错题", function () { startSession("wrong", sid, ""); }]
  });
  try { if (window.GI && GI.scoreBurst) GI.scoreBurst(document.querySelector("#glass .big"), score >= 60); } catch (e) {}
}

/* ================= 计时 ================= */
function tick() {
  if (!S || !isExam() || !S.dur || S.state !== "running") return;   /* 交卷/放弃后表就停 */
  var left = S.dur - Math.floor((Date.now() - S.started) / 1000);
  var pill = document.getElementById("qPill");
  if (left <= 0) {
    if (pill) pill.setAttribute("data-t", "00:00");
    submitExam();
    return;
  }
  var m = Math.floor(left / 60), s = left % 60;
  var txt = (m < 10 ? "0" : "") + m + ":" + (s < 10 ? "0" : "") + s;
  pill.setAttribute("data-t", txt);
  pill.textContent = "剩余 " + txt + " · 完成度 " +
    Math.round(doneCount() / S.order.length * 100) + "%";
}
setInterval(tick, 1000);

/* ================= 首页 / 各 tab 渲染 ================= */
/* ================= 动效 =================
   四条约束：只用 transform / opacity；颜色一律走主题令牌（浅深两套自动成立）；
   曲线复用滑杆吸附那条 cubic-bezier(.34,1.56,.64,1)，全站手感一致；
   真机 WebView 是 Chrome 80，element.animate() 可用但**不派发 onfinish**，
   所以凡是要「动画结束后收尾」的一律靠 cancel() 或定时，不挂 onfinish。 */
var BOUNCE = "cubic-bezier(.34, 1.56, .64, 1)";
var EASE = "cubic-bezier(0.16, 1, 0.3, 1)";

/* ---- 1. 底部导航的流动胶囊 ---- */
var pillBox = null;                     /* 上一枚胶囊的 {x,y,w,h}，用来当动画起点 */
function moveTabPill(slide) {
  var bar = document.getElementById("tabs"), p = document.getElementById("tabPill");
  var b = bar && bar.querySelector(".tab.on");
  if (!b || !p) return;
  /* v3.1-fix：托底要盖住整格内容（图标 + 文字），高度按两者外接框算、水平居中于按钮 */
  var ico = b.querySelector(".ico"), lab = b.querySelector("span");
  var br = bar.getBoundingClientRect(), bt = bar.clientTop || 0;
  var w = 58, h = 30, x, y = 11;
  if (ico && lab) {
    var ir = ico.getBoundingClientRect(), lr = lab.getBoundingClientRect();
    var top = ir.top - br.top - bt, bottom = lr.bottom - br.top - bt;
    h = Math.round(bottom - top + 12);                 /* 上下各留 6px 余量 */
    y = Math.round(top - 6);
    var cw = Math.max(ir.width, lr.width);
    w = Math.round(Math.max(58, Math.min(b.offsetWidth - 4, cw + 30)));
    if (h > bar.clientHeight - 4) h = bar.clientHeight - 4;
    if (y < 2) y = 2;
    if (y + h > bar.clientHeight - 2) y = bar.clientHeight - 2 - h;
  }
  x = b.offsetLeft + (b.offsetWidth - w) / 2;
  p.style.left = x + "px"; p.style.top = y + "px";
  p.style.width = w + "px"; p.style.height = h + "px";
  if (slide && p.animate && pillBox && (pillBox.x !== x || pillBox.w !== w || pillBox.h !== h)) {
    /* 起点是关键帧、终点是元素自己的行内值：动画跑完自然停在终点，不需要 fill 也不需要收尾回调。
       回弹来自 BOUNCE 这条 >1 的曲线——left 与 width 同时过冲，胶囊会先被拉长再弹回。 */
    p.animate([{ left: pillBox.x + "px", top: pillBox.y + "px", width: pillBox.w + "px", height: pillBox.h + "px" },
               { left: x + "px", top: y + "px", width: w + "px", height: h + "px" }],
              { duration: 420, easing: BOUNCE });
  }
  pillBox = { x: x, y: y, w: w, h: h };
}

/* ---- 2. 选项按钮的按压弹性 ---- */
var optPress = null, optPressEl = null, bounceKey = null, bounceAt = 0;
function optOf(node) { return node && node.closest ? node.closest(".opt") : null; }
function optSpring(el) {
  if (el && el.animate) {
    el.animate([{ transform: "scale(0.96)" }, { transform: "scale(1.02)", offset: 0.55 },
                { transform: "scale(1)" }], { duration: 280, easing: BOUNCE });
  }
}
document.addEventListener("pointerdown", function (e) {
  var el = optOf(e.target);
  if (!el || !el.animate) return;
  if (optPress) optPress.cancel();
  optPress = el.animate([{ transform: "scale(1)" }, { transform: "scale(0.96)" }],
                        { duration: 90, easing: "ease-out", fill: "forwards" });
  optPressEl = el;
});
function releaseOpt() {
  var el = optPressEl;
  /* 按住的这一段是 fill:forwards，不 cancel 掉按钮会永久停在 0.96；
     手指滑出按钮时 pointerup 的 target 已不是它，所以收尾认的是「按住的那只」而不是事件目标。 */
  if (optPress) { optPress.cancel(); optPress = null; }
  optPressEl = null;
  if (!el) return;
  bounceKey = el.getAttribute("data-k");
  bounceAt = Date.now();
  optSpring(el);
}
document.addEventListener("pointerup", releaseOpt);
document.addEventListener("pointercancel", releaseOpt);
/* 选中/判分会立刻重画整块题面，旧节点连同它身上的动画一起被换掉，
   所以回弹要在新节点上补一次；超过一帧半就当作已经错过，别在下次无关重画时凭空弹一下。 */
function optBounce() {
  if (!bounceKey) return;
  var k = bounceKey, stale = Date.now() - bounceAt > 250;
  bounceKey = null;
  if (stale) return;
  var el = document.querySelector('.opt[data-k="' + k + '"]');
  optSpring(el);
}

/* ---- 3. 切页：旧页淡出 → 新页淡入 + 卡片交错入场 ----
   顺序按语义点名，不按 DOM 顺序：首页是「搜索框 → 题型卡片（6 张同时）→ 今日待刷题 → 最近练习」，
   题库页是「导入卡片 → 筛选标签 → 题库列表卡片」。每组占一个 40ms 槽位，
   列表类那一组内部再按 40ms 逐张排开；单段时长 300ms，曲线用弹簧。
   只用 transform / opacity，Chrome 80 上两者都能被 element.animate 插值。 */
var TAB_ORDER = ["home", "bank", "video", "me"];
var swapSeq = 0, swapTimer = null;

function pageKids(pg, cls) {
  var out = [], i;
  for (i = 0; i < pg.children.length; i++) {
    if (pg.children[i].className && pg.children[i].className.indexOf(cls) >= 0) out.push(pg.children[i]);
  }
  return out;
}
function pageKidById(pg, id) {
  var i;
  for (i = 0; i < pg.children.length; i++) if (pg.children[i].id === id) return pg.children[i];
  return null;
}
/* 一个「小节」= 它的标题行 + 紧跟其后的列表容器，两者同时进 */
function sectionOf(pg, listId) {
  var list = pageKidById(pg, listId), out = [];
  if (!list) return out;
  var p = list.previousElementSibling;
  if (p && p.className.indexOf("sec-title") >= 0) out.push(p);
  out.push(list);
  return out;
}
function enterGroups(which, pg) {
  if (which === "home") {
    var hero = pageKidById(pg, "planHero");
    return [
      { els: pageKids(pg, "search"), step: 0 },
      { els: hero ? [hero] : [], step: 0 },
      { els: sectionOf(pg, "recent"), step: 0 }
    ];
  }
  if (which === "bank") {
    var list = pageKidById(pg, "bankList");
    var cards = list ? [].slice.call(list.querySelectorAll(".swipe")) : [];
    var bankCats = pageKidById(pg, "cats");
    return [
      { els: bankCats ? [].slice.call(bankCats.children) : [], step: 20 },
      { els: list && list.firstElementChild ? [list.firstElementChild] : [], step: 0 },
      { els: list ? [].slice.call(list.querySelectorAll(".chips")) : [], step: 0 },
      { els: cards.slice(0, 8), step: 40 }
    ];
  }
  /* 错题本与「我的」没有指定的点名顺序：按页内出现次序逐块排开 */
  var items = [], i;
  for (i = 0; i < pg.children.length; i++) {
    var k = pg.children[i];
    if (!k.className && k.children.length) {
      for (var j = 0; j < k.children.length && j < 8; j++) items.push(k.children[j]);
    } else items.push(k);
  }
  return [{ els: items.slice(0, 10), step: 40 }];
}
function enterPage(which, pg) {
  if (!pg || !pg.animate) return;
  /* 视频页不做 transform 入场：biliHost 里是整条选集列表 / 播放器 + 一堆封面图，
     对这么重的子树做 translateY 动画会逼浏览器边动边重栅格化，切入时明显卡一下
     （真机实测入场帧间隔飙到 167ms）。这里直接交给 .page.on 的 fadeIn（纯 opacity，
     走合成器，几乎零成本），列表自己的 .animv 逐行入场照常。 */
  if (which === "video") return;
  pg.animate([{ opacity: 0, transform: "translateY(12px)" },
              { opacity: 1, transform: "translateY(0)" }],
             { duration: 300, easing: BOUNCE });
  var groups = enterGroups(which, pg), slot = 0, g, i;
  for (g = 0; g < groups.length; g++) {
    for (i = 0; i < groups[g].els.length; i++) {
      groups[g].els[i].animate([{ opacity: 0, transform: "translateY(16px)" },
                                { opacity: 1, transform: "translateY(0)" }],
                               /* fill: backwards 必须有：带 delay 的动画在等待期不生效，
                                  元素会先以完全不透明亮一帧再消失，看着就是闪一下 */
                               { duration: 300, delay: slot * 40 + i * groups[g].step, easing: BOUNCE,
                                 fill: "backwards" });
    }
    slot++;
  }
}

/* ---- 4. 启动页：呼吸 → 圆形揭幕 → 首页交错浮入 ----
   第一帧就是 #splash 的主题底色，全程没有白屏；揭幕期间首页节点被临时搬进
   被圆形裁剪的 #stage，跑完再按原兄弟位置插回 body。
   交错用 fill:forwards 收尾——因为入场前给元素压了行内 opacity:0，
   不 fill 的话动画一结束元素会退回透明，所以结束时要「先放行内终值、再 cancel」。 */
var BOOT_BREATH = 600, BOOT_REVEAL = 700, BOOT_STEP = 60, BOOT_WAIT = 1800;
var banksLoaded = false;

function bootGroups(home) {
  var hero = pageKidById(home, "planHero");
  return [
    { els: pageKids(home, "lt"), step: 0 },
    { els: hero ? [hero] : [], step: 0 },
    { els: sectionOf(home, "recent"), step: 0 },
    { els: [document.getElementById("tabs")], step: 0 }
  ];
}
function bootSplash() {
  var sp = document.getElementById("splash"), stage = document.getElementById("stage");
  var home = document.getElementById("tab-home"), tabs = document.getElementById("tabs");
  if (!sp) return;
  if (!stage || !sp.animate || !("clipPath" in document.documentElement.style)) {
    if (sp.parentNode) sp.parentNode.removeChild(sp);      /* 缺 clip-path 动画的内核：不做揭幕，直接进首页 */
    return;
  }
  var groups = bootGroups(home), items = [], bootAnims = [], g, i;
  for (g = 0; g < groups.length; g++) {
    for (i = 0; i < groups[g].els.length; i++) if (groups[g].els[i]) items.push(groups[g].els[i]);
  }
  for (i = 0; i < items.length; i++) { items[i].style.opacity = "0"; items[i].style.transform = "translateY(16px)"; }

  var restore = [[home, home.nextSibling], [tabs, tabs.nextSibling]];
  /* 搬进舞台 = 首页此刻的可见性完全由启动页负责。编排中途任何意外都必须还原，
     否则用户面对的会是一个永久透明的首页，而不是一个小 bug。 */
  function bail() {
    for (var k = 0; k < restore.length; k++) {
      if (restore[k][0].parentNode !== document.body) document.body.insertBefore(restore[k][0], restore[k][1]);
    }
    if (stage.parentNode) stage.parentNode.removeChild(stage);
    if (sp.parentNode) sp.parentNode.removeChild(sp);
    for (var m = 0; m < items.length; m++) { items[m].style.opacity = ""; items[m].style.transform = ""; }
  }
  try {
    stage.appendChild(home);
    stage.appendChild(tabs);
    run();
  } catch (e) {
    bail();
    return;
  }

  function run() {
  var logo = document.getElementById("spLogo"), word = document.getElementById("spWord"), sub = document.getElementById("spSub");
  function breathe() {
    logo.animate([{ transform: "scale(1)" }, { transform: "scale(1.06)", offset: 0.5 }, { transform: "scale(1)" }],
                 { duration: BOOT_BREATH, easing: EASE });
  }
  breathe();
  word.animate([{ opacity: 0 }, { opacity: 1 }], { duration: 420, delay: 120, easing: EASE, fill: "forwards" });
  sub.animate([{ opacity: 0 }, { opacity: 1 }], { duration: 420, delay: 260, easing: EASE, fill: "forwards" });

  var t0 = Date.now();
  /* 数据没读完就再呼吸一轮，不转圈不进度条。上限是必要的：读失败和读得慢
     在这里长得一模一样，无限等会把用户挡在「导入题库」入口之外，而那正是唯一的出路 */
  function waitData() {
    if (banksLoaded || Date.now() - t0 > BOOT_WAIT) { reveal(); return; }
    breathe();
    setTimeout(waitData, BOOT_BREATH);
  }
  setTimeout(waitData, BOOT_BREATH);

  function reveal() {
    stage.style.clipPath = "circle(150% at 50% 50%)";
    stage.animate([{ clipPath: "circle(0px at 50% 50%)" }, { clipPath: "circle(150% at 50% 50%)" }],
                  { duration: BOOT_REVEAL, easing: "cubic-bezier(.55, 0, .85, .35)" });
    var art = [logo, word, sub];
    for (var k = 0; k < art.length; k++) {
      art[k].animate([{ opacity: 1 }, { opacity: 0 }],
                     { duration: BOOT_REVEAL * 0.55, easing: "ease-in", fill: "forwards" });
    }
    setTimeout(finish, BOOT_REVEAL);
  }
  function finish() {
    for (var k = 0; k < restore.length; k++) document.body.insertBefore(restore[k][0], restore[k][1]);
    if (stage.parentNode) stage.parentNode.removeChild(stage);
    if (sp.parentNode) sp.parentNode.removeChild(sp);
    /* 交错一次性按 delay 排好，而不是逐组 setTimeout：定时器更少，
       而且每条动画的延迟是可读到、可核对的数字 */
    var last = 0;
    for (var s = 0; s < groups.length; s++) {
      var els = groups[s].els, step = groups[s].step;
      for (var m = 0; m < els.length; m++) {
        if (!els[m] || !els[m].animate) continue;
        var d = s * BOOT_STEP + m * step;
        if (d > last) last = d;
        bootAnims.push(els[m].animate([{ opacity: 0, transform: "translateY(16px)" },
                                       { opacity: 1, transform: "translateY(0)" }],
                                      /* both 不是笔误：这些元素 CSS 里本来就是可见的，
                                         只写 forwards 的话 delay 期间会先亮出来再消失 */
                                      { duration: 300, delay: d, easing: BOUNCE, fill: "both" }));
      }
    }
    setTimeout(function () {
      for (var m2 = 0; m2 < items.length; m2++) { items[m2].style.opacity = "1"; items[m2].style.transform = ""; }
      for (var a = 0; a < bootAnims.length; a++) { try { bootAnims[a].cancel(); } catch (e) {} }
    }, last + 360);
  }
  }   /* run() —— 上面整段编排都在 try 的保护里 */
}

/* ================= 退出后台再回来：回到上次那一页 =================
   这台 ROM 省电策略很凶，退到后台一会儿进程就被杀，用户再点开是**冷启动**，
   index.html 重新加载、JS 状态全丢——以前一律从首页开始，正在看的东西全没了。
   这里把「页面级」状态落盘：底部 tab、方案页、大肥鱼对话。弹窗/选择面板这种
   临时层不还原（回来时它们基本已经没有意义，还容易挡住入口）。 */
var LS_VIEW = "stk.view.v1";
function saveView() {
  try {
    var ch = document.getElementById("chat");
    var pv = (typeof planView === "object" && planView) ? planView : null;
    var mode = pv ? (pv.mode || "") : "";
    /* 方案页是「首页下的子页面」：只有它真的盖在首页上时才算当前页面。
       否则用户已经切到别的 tab，planView 还留着上一次的 mode，
       会把「银行/错题/我的」也存成「正在看方案详情」，冷启动就回错页。 */
    var pg = typeof planPageEl === "function" ? planPageEl() : null;
    var pgOn = !!(pg && pg.classList && pg.classList.contains("on")) && (curTab || "home") === "home";
    if (!pgOn) { mode = ""; }
    store.write(LS_VIEW, {
      tab: curTab || "home",
      chat: ch && ch.classList.contains("on") ? 1 : 0,
      plan: mode,
      planId: mode === "detail" ? (pv.id || "") : ""
    });
  } catch (e) { }
}
/* 返回 true 表示已经恢复到别的页面：调用方不要再播首页启动页。 */
function restoreView() {
  /* 考试还在进行：由启动流程末尾的会话恢复接管，别在这里抢页面 */
  var qz = document.getElementById("quiz");
  if (qz && qz.classList.contains("on")) return false;
  var v = store.read(LS_VIEW, null);
  if (!v || typeof v !== "object") return false;
  var tab = v.tab || "home";
  var chatOn = !!v.chat;
  var planMode = v.plan || "";
  /* 地址栏已经带着方案路由（#/plans、#/plan/<id>）时交给 planDeepLink 落地：
     这里再 open 一次不仅会重画丢滚动位置，还会把详情覆盖成列表——
     用户在方案详情里被系统杀掉，回来却看到列表，就是这么来的。 */
  var hashPlan = false;
  try { hashPlan = /^#?\/?(?:plan\/|plans\b)/.test(String((window.location && window.location.hash) || "")); } catch (e) { hashPlan = false; }
  if (tab === "home" && !chatOn && !planMode) return false;   /* 本来就在首页：正常播启动页 */
  var did = false;   /* 真的换了页面才算「还原成功」，否则别把启动页摘掉 */
  try {
    if (tab !== "home" && document.getElementById("tab-" + tab)) { goTab(tab); did = true; }
    if (planMode === "detail" && v.planId) {
      if (!hashPlan) openPlan(v.planId);
      did = true;          /* 地址栏带着方案路由时 planDeepLink 已经落地，这里只记「已还原」 */
    } else if (planMode === "list") {
      if (!hashPlan) openPlans();
      did = true;
    }
    if (chatOn && typeof openChatTab === "function") { openChatTab(); did = true; }
  } catch (e) { return did; }
  return did;
}

function goTab(which) {
  var from = document.querySelector(".page.on");
  var to = document.getElementById("tab-" + which);
  curTab = which;
  /* 概览卡的入场动画只在"真的切进这一页"时才播，不在每次重渲染时播 */
  if (which === "me") ovIntroPending = true;
  /* 实时识别已退出播放链路（字幕改由预生成轨道提供），这里不再预热识别器：
     153MB 的模型只在后台生成任务里加载，前台播放不再占用这份内存。 */
  /* 离开视频页就把 <video> 的 src 拔掉：回到列表再进来重新取票，
     不然回环连接和原生票会一直占着 */
  if (which !== "video" && typeof biliPauseForLeave === "function") biliPauseForLeave();
  /* 按 data-tab 认按钮，不按序号：中间插了一颗大肥鱼，序号已经对不上 TAB_ORDER 了。
     大肥鱼那颗没有 data-tab，所以永远不会被标成选中态。 */
  var tabs = document.querySelectorAll("#tabs .tab");
  for (var i = 0; i < tabs.length; i++) {
    var k = tabs[i].getAttribute("data-tab");
    tabs[i].className = "tab" + (k === which ? " on" : "") +
                        (k ? "" : " ask-tab");
  }
  moveTabPill(true);          /* 胶囊当场就走，切页的 200ms 淡出期间它就是反馈 */
  /* 方案页只属于首页：用户点了别的 tab 就先把它关掉（同时清掉地址栏路由），
     否则它会盖在新页面上、还会让冷启动记成「上次在看方案」。 */
  if (which !== "home" && typeof planView === "object" && planView && planView.mode) {
    try {
      var pg = (typeof planPageEl === "function") ? planPageEl() : null;
      if (pg && typeof closeLayer === "function") closeLayer(pg);
      else if (typeof planPageClosed === "function") planPageClosed();
    } catch (e) { }
  }
  swapPage(from, to, which);
  saveView();                 /* 记下这一页，进程被杀后再点开能回到这里 */
}

function swapPage(from, to, which) {
  var my = ++swapSeq;
  if (swapTimer) { clearTimeout(swapTimer); swapTimer = null; }
  function show() {
    if (my !== swapSeq) return;
    if (from && from !== to) from.className = "page";
    to.className = "page on";
    /* 淡出留下的行内 opacity=0 必须在这里清掉，否则下次进这一页是全透明的 */
    to.style.opacity = "";
    to.style.transform = "";
    renderAll();
    enterPage(which, to);
    /* v3.1：切页后按当前滚动位置同步大标题收起态（className 刚被重置过） */
    if (typeof syncLtFold === "function") syncLtFold();
  }
  if (!from || from === to || !from.animate) { show(); return; }
  /* 先把行内值压成 0 再跑 1→0 的动画：动画结束后不 fill，靠这个行内值保持隐藏。
     少了这一步，动画收尾的那一帧会闪回旧页。 */
  from.style.opacity = "0";
  from.animate([{ opacity: 1 }, { opacity: 0 }], { duration: 200, easing: "ease-out" });
  swapTimer = setTimeout(show, 200);
}
/* 底部四个 tab 的点击入口。和 goTab 分开：程序内部跳转（结算页的「回首页」等）
   不该顺带联网查版本，只有用户真点了「我的」才触发静默检查 */
function tabTap(which) {
  goTab(which);
  if (which === "me") checkUpdateSilently();
}

/* 分类区整体展开/收起。和单个题型无关，所以只存一个布尔值；
   不落盘——重启后展开是最不容易让人迷路的状态 */
var catsClosed = false;

function renderHome() {
  /* 今日待刷 + 进行中方案合成一张 Hero；方案域还没加载时留空，不挡首页 */
  var hero = document.getElementById("planHero");
  if (hero) hero.innerHTML = typeof planHeroHtml === "function" ? planHeroHtml() : "";

  var all = stats("all");
  var noQ = !all.total;
  /* 大标题只放"人话"，不放命令。原来无题库时这行会被写成「先导入一个题库」——
     一句操作指令占着 32px 的大标题位，整页第一眼像系统提示而不像首页。
     现在标题恒定是时间问候，状态一律走上面那行小字。 */
  var hh = new Date().getHours();
  var hi = hh < 5 ? "夜深了" : hh < 11 ? "早上好" : hh < 14 ? "中午好"
         : hh < 18 ? "下午好" : hh < 23 ? "晚上好" : "夜深了";
  document.getElementById("hiName").textContent = hi;
  var sub = document.getElementById("hiSub");
  sub.textContent = noQ ? "还没有导入题库" : "共 " + all.total + " 题 · 已刷 " + all.seen + " 题";
  sub.hidden = false;

  renderRecent();
}

/* 六张题型卡片：题库分类已经从首页搬到题库页，DOM 还是同一个 #cats，
   只由 renderBank 画；这里单独抽出来，省得两处各写一遍 */
function catsHtml() {
  /* 第 42 轮：0 题的时候六宫格是「图标 + 名称 + 0 题」×6 —— 一排没有信息的装饰，
     还把首屏挤到看不见「导入题库」。空态收成一行提示，有题才铺格子。 */
  if (!subjQs("all", "").length) {
    return '<div class="cats-line">导入后，这里按题型分开统计。</div>';
  }
  var h = "";
  TYPES.forEach(function (t) {
    var n, sub2;
    if (t.tf === "exam") { n = examN(); sub2 = n + " 题 / 卷"; }
    else { n = stats("all", t.tf).total; sub2 = n + " 题"; }
    h += '<div class="cat-wrap" data-tf="' + t.tf + '">' +
              '<button class="cat" onclick="catGo(&quot;' + t.tf + '&quot;)">' +
                '<svg class="ico" viewBox="0 0 24 24">' + t.ico + "</svg>" +
                "<b>" + t.name + "</b><i>" + sub2 + "</i></button>" +
            "</div>";
  });
  return h;
}

/* 折叠：只改一个容器的类，六张卡片一起动，不会逐张错位。
   高度必须由 JS 量：这台机器的 WebView 是 Chrome 80，
   grid-template-rows 的 0fr→1fr 过渡（Chrome 107+）会被忽略成瞬跳。
   量完把终点写死成像素，过渡结束后再放开成 auto——
   否则字号调大或换行变多时，写死的高度会把内容裁掉。 */
var catsFoldState = null;      /* null = 还没同步过；true/false = 上一次的展开状态 */

function syncCatsFold() {
  var fold = document.getElementById("catsFold");
  var btn = document.getElementById("catsToggle");
  var tx = document.getElementById("catsToggleTx");
  if (!fold) return;
  var closed = catsClosed;
  var changed = catsFoldState !== closed;
  catsFoldState = closed;

  if (btn) btn.setAttribute("aria-expanded", closed ? "false" : "true");
  if (tx) tx.textContent = closed ? "展开" : "收起";

  if (!changed) {
    /* 状态没变（renderHome 重画卡片时会走到这里）：高度保持现状，
       重画不该再触发一次动画，否则每次点别的按钮分类区都抖一下 */
    if (!closed) fold.style.height = "auto";
    return;
  }

  if (closed) {
    /* 收起：先固定当前像素高度，再收到 0，过渡才有起点 */
    fold.style.height = fold.scrollHeight + "px";
    void fold.offsetHeight;
    fold.classList.add("closed");
    fold.style.height = "0px";
    return;
  }

  /* 展开：容器此刻是 0 高，scrollHeight 量到的就是内容自然高度 */
  fold.classList.remove("closed");
  fold.style.height = "auto";
  var target = fold.scrollHeight;
  fold.style.height = "0px";
  void fold.offsetHeight;
  fold.style.height = target + "px";
  setTimeout(function () {
    if (!catsClosed) fold.style.height = "auto";
  }, 320);
}
function toggleCats() {
  catsClosed = !catsClosed;
  syncCatsFold();
  vibrate(10);
}
function catGo(tf) {
  if (tf === "exam") { openExam("all"); return; }   /* 模拟卷是另一套页面，不接本转场 */
  startSession("practice", "all", tf, "cat");
}

/* 首页只留「最近练习」：题库分类和今日待刷已经搬到题库页。
   空题库时这张卡显示「还没有练习记录」，入口在题库页的导入卡 */
function renderRecent() {
  var rec = BANK.subjects.map(function (s) {
    var t = stats(s.id);
    t.id = s.id; t.name = s.name;
    t.r = findResume(s.id, "");
    t.at = Math.max(t.lastT || 0, t.r ? (t.r.at || 0) : 0);
    return t;
  })
    .filter(function (t) { return t.seen > 0 || !!t.r; })
    .sort(function (a, b) { return b.at - a.at; }).slice(0, 4);
  document.getElementById("recent").innerHTML = rec.length ? rec.map(function (t) {
    var sub = "完成 " + t.seen + " / " + t.total + " 题";
    if (t.r && validResume(t.r)) sub += " · 上次到第 " + (t.r.idx + 1) + " 题";
    return '<button class="rec" onclick="resumeRecent(&quot;' + t.id + '&quot;)">' +
             '<span class="n">' + esc(t.name) + "<i>" + sub + "</i></span>" +
             '<span class="p"><b>' + t.done + "%</b><small>完成率</small></span></button>";
  }).join("") : emptyRow("book", "还没有练习记录",
                         BANK.subjects.length ? "选个题型做一组，进度就记在这儿" : "导入题库后开始第一组",
                         BANK.subjects.length ? "去刷题" : "导入题库",
                         BANK.subjects.length ? "tabTap('bank')" : "openImport()");
  renderVideoRecent();
}

/* 空态不做成一行灰字（那样只是一个占位符，也最容易显得"AI 拼出来的"）：
   给图标 + 一句话说清"这里会出现什么" + 一个能立刻做的下一步。
   无数据时整张卡仍保有内容感，而不是一个空胶囊。 */
function emptyRow(ic, title, note, act, fn) {
  var p = ic === "play"
    ? '<circle cx="12" cy="12" r="7.5"/><path d="M10.3 9.1l4.2 2.9-4.2 2.9z"/>'
    : '<path d="M5 4h9a3 3 0 0 1 3 3v13H8a3 3 0 0 1-3-3z"/><path d="M17 7h2v13H8"/>';
  return '<button class="empty-row" type="button" onclick="' + fn + '">' +
           '<i class="er-ic"><svg class="ico" viewBox="0 0 24 24">' + p + "</svg></i>" +
           '<span class="er-tx"><b>' + title + "</b><em>" + note + "</em></span>" +
           '<span class="er-go">' + act + "</span>" +
         "</button>";
}
/* 兼容旧调用点：以前渲染「今日待刷 + 最近练习」，现在只剩最近练习 */
function renderTasks() { renderRecent(); }

/* 最近观看：播放历史由 app-bili.js 写入 localStorage，这里只读一次渲染首页那张卡。
   存储不可用、元素不存在、数据坏了都静默留空，不让首页渲染失败。 */
function renderVideoRecent() {
  var box = document.getElementById("videoRecent");
  if (!box) return;
  var list = [];
  try {
    var raw = localStorage.getItem("gime.video.history");
    var arr = raw ? JSON.parse(raw) : [];
    if (Object.prototype.toString.call(arr) === "[object Array]") list = arr.slice(0, 2);
  } catch (e) { list = []; }
  if (!list.length) {
    box.innerHTML = emptyRow("play", "还没有观看记录",
                             "在视频页看过一集就会出现在这里", "去视频页", "tabTap('video')");
    return;
  }
  box.innerHTML = list.map(function (v) {
    var pages = parseInt(v.pages, 10) || 1;
    var page = parseInt(v.page, 10) || 1;
    var pct = pages > 1 ? Math.round(page / pages * 100) : 100;
    /* 抖音单页作品：进度按看到的时间 / 总时长算，而不是 P 数。 */
    if (v.dy) {
      var dur0 = parseFloat(v.dur) || 0;
      var seen0 = parseFloat(v.time) || 0;
      pct = dur0 > 0 ? Math.round(seen0 / dur0 * 100) : (seen0 > 0 ? 100 : 0);
    }
    if (pct < 0) pct = 0; else if (pct > 100) pct = 100;
    /* 占位播放图标用内联 path，不依赖 <use href>（老 WebView 兼容）；
       真封面盖在它上面，外链加载失败时 onerror 隐藏 <img>，露出下面这枚占位。 */
    var cov = '<svg class="ico" viewBox="0 0 24 24" aria-hidden="true"><path d="M8 5.5v13l11-6.5z"/></svg>' +
      (v.cover ? '<img referrerpolicy="no-referrer" src="' + esc(v.cover) + '" alt="" loading="lazy" onerror="this.style.display=\'none\'">' : "");
    var seen = parseFloat(v.time) || 0;
    var sub = (v.lv ? "本地" : v.dy ? "抖音" : "P" + page + " / " + pages) +
      (seen > 0 ? " · 看到 " + (typeof biliDur === "function" ? biliDur(Math.floor(seen)) : Math.floor(seen) + "s")
                : " · 最近观看");
    /* bvid 是 B 站 BV 号（字母数字），过滤引号/尖括号后再拼进 onclick */
    var bv = String(v.bvid || "").replace(/[^A-Za-z0-9_-]/g, "");
    return '<button class="vh" onclick="biliResume(\'' + bv + '\',' + page + ')">' +
             '<span class="vh-thumb">' + cov + "</span>" +
             '<span class="vh-main"><b>' + esc(v.title || "视频") + "</b>" +
             "<small>" + esc(sub) + "</small>" +
             '<span class="vh-bar"><i style="width:' + pct + '%"></i></span></span>' +
           "</button>";
  }).join("");
}

function wrongList() {
  return BANK.questions.filter(inWrong);
}

var bankTf = "";
/* 章节筛选是按题库记的：每本库的章节都不一样，全局一个「当前章节」跨库没有意义。
   空串＝整本。只影响这一张卡片上的题数、继续刷和背题，不动题型筛选。 */
var bankUnit = {};
function setBankUnit(sid, unit) { bankUnit[sid] = unit || ""; renderBank(); }
var BANK_TAGS = [["", "全部"], ["single", "单选题"], ["multi", "多选题"], ["judge", "判断题"],
                 ["fill", "填空题"], ["short", "解答题"]];
var tfU = null, tfSlide = false;

/* 用户点筛选才该有东西在爬；程序内部改 bankTf 不该，所以「要不要滑」在这里置位，
   由下一次渲染消费掉 */
function setBankTf(tf) { tfSlide = (tf !== bankTf); bankTf = tf; renderBank(); }

/* 下划线元素跟着每次重建的 tbar 一起新建，所以「上一枚在哪」只能记在 tfU 里。
   中间那一帧把条拉到同时盖住新旧两枚的跨度：前端先到、后端才收，就是虫在爬。 */
function drawTfUnderline() {
  var bar = document.querySelector("#bankList .tbar");
  var u = bar && bar.querySelector(".tbar-u");
  var b = bar && bar.querySelector("button.on");
  if (!u || !b) return;
  var x = b.offsetLeft + b.offsetWidth * 0.29, w = b.offsetWidth * 0.42;
  var from = tfU;
  u.style.left = x + "px"; u.style.width = w + "px";
  if (tfSlide && u.animate && from && (from.x !== x || from.w !== w)) {
    var lo = Math.min(from.x, x), hi = Math.max(from.x + from.w, x + w);
    u.animate([{ left: from.x + "px", width: from.w + "px" },
               { left: lo + "px", width: (hi - lo) + "px", offset: 0.5 },
               { left: x + "px", width: w + "px" }], { duration: 380, easing: EASE });
  }
  tfSlide = false;
  tfU = { x: x, w: w };
}

function renderBank() {
  var catsEl = document.getElementById("cats");
  if (catsEl) {
    catsEl.innerHTML = catsHtml();
    syncCatsFold();
    /* 空态只剩一行提示，没有可折叠的格子：那颗圆形箭头一起收掉 */
    var orb = document.getElementById("catsToggle");
    if (orb) orb.style.display = subjQs("all", "").length ? "" : "none";
  }

  /* 错题本从导航栏搬进题库：一张入口卡，点开整页层 */
  var we = document.getElementById("wrongEntry");
  if (we) {
    var wl = wrongList();
    /* v3.1：错题本入口改用原型 .wrong 卡（黑底勾 + 标题/说明 + 题数） */
    we.innerHTML = '<button class="card wrong" onclick="openWrongPage()">' +
        '<span class="bx"><svg class="ico" viewBox="0 0 24 24"><path d="M5 12.5l4.5 4.5L19 6.5"/></svg></span>' +
        '<span class="tx"><b>错题本</b><em>' +
        (wl.length ? "答错过的题，答对不会自动移出；重做对后到「管理」里勾选移出" : "已经清空了") +
        "</em></span>" +
        '<span class="n num">' + wl.length + " 题</span></button>";
  }

  /* v3.1：筛选从下划线 tbar 换成原型 chips 胶囊（setBankTf 逻辑不变；
     drawTfUnderline 找不到 .tbar 会自行早退） */
  var bar = '<div class="chips">' + BANK_TAGS.map(function (t) {
    return '<button class="chip' + (bankTf === t[0] ? " on" : "") + '" onclick="setBankTf(&quot;' + t[0] + '&quot;)">' +
           t[1] + "</button>";
  }).join("") + "</div>";
  var total = subjQs("all", bankTf).length;
  document.getElementById("bankTotal").textContent = total + " 题";  /* v3.1：大标题副行「N 个题库 · M 题」 */
  var bs = document.getElementById("bankSub");
  if (bs) bs.textContent = BANK.subjects.length + " 个题库 · " + subjQs("all", "").length + " 题";

  var h = bar + '<div class="bdeck" id="bdeck">';

  var shown = 0;
  BANK.subjects.forEach(function (s) {
    /* 章节筛选是这张卡片自己的：选了某章之后题数、进度都按这一章算；
       但「整本是不是空的」要看没有章节的那份统计——否则一个空章节会把整本库藏掉 */
    var unit = bankUnit[s.id] || "";
    var tAll = stats(s.id, bankTf);
    if (!tAll.total) return;
    var t = unit ? stats(s.id, bankTf, unit) : tAll;
    shown++;
    var openCard = (bankOpenId === s.id);
    h += '<div class="bcard' + (openCard ? " open" : "") + '" data-sid="' + s.id + '" style="z-index:' + (10 + shown) + '">' +
           '<div class="bc-acts">' +
             '<button class="bc-act rename" onclick="askRenameBank(&quot;' + s.id + '&quot;)">改名</button>' +
             '<button class="bc-act" onclick="askDeleteBank(&quot;' + s.id + '&quot;)">删除</button>' +
           "</div>" +
           '<div class="bc-inner">' +
             '<button class="bc-head">' +
               '<span class="bc-main"><b>' + esc(s.name) + "</b>" +
                 "<em>" + (unit ? esc(unitShort(unit)) + " · " : "") + t.total + " 题 · 已刷 " + t.seen + " · 错题 " + t.wrong + "</em></span>" +
               '<span class="bc-pct">' + t.done + "%</span>" +
               '<svg class="bc-chev" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round"><path d="M6 9l6 6 6-6"/></svg>' +
             "</button>" +
             '<div class="bc-detail">' +
               '<div class="pl-bar"><i style="width:' + t.done + '%"></i></div>' +
               unitChipsHtml(s.id, unit) +
               '<div class="bk-acts" style="display:flex">' +
                 '<button class="btn primary" ' +
                   'onclick="startSession(&quot;practice&quot;,&quot;' + s.id + '&quot;,&quot;' + bankTf + '&quot;,&quot;bank&quot;,&quot;' + esc(unit) + '&quot;)">继续刷</button>' +
                 '<button class="btn tonal" ' +
                   'onclick="startSession(&quot;recite&quot;,&quot;' + s.id + '&quot;, &quot;' + bankTf + '&quot;, null, &quot;' + esc(unit) + '&quot;)">背题</button>' +
                 '<button class="btn tonal" ' +
                   'onclick="openExam(&quot;' + s.id + '&quot;)">模拟</button>' +
               "</div>" +
               '<div class="bc-swipe-hint">左滑可改名 / 删除</div>' +
             "</div>" +
           "</div>" +
         "</div>";
  });
  h += "</div>"; /* /bdeck */
  if (shown) {
    h += '<button class="bcard-import" onclick="openImport()">＋ 从文件导入题库（PDF / Word / txt / md）</button>';
  }
  if (!shown) {
    /* 题库为空是正常状态，不是错误：这里必须给出下一步能做什么。
       第 42 轮：原来是大「0」+ 居中说明 + 通栏按钮的三段模板，首屏被底栏整块压住
       （大 0 也被压掉一半）。改成一行横排：左边一句状态、右边一个导入按钮。 */
    h += !BANK.subjects.length
      ? '<div class="qb-empty">' +
          '<span class="tx"><b>还没有任何题库</b><em>导入后随时可以删除</em></span>' +
          '<button class="btn primary qb-imp" onclick="openImport()">导入题库</button>' +
        "</div>"
      : '<div class="card pad" style="text-align:center;color:var(--ink-3)">这个题型下暂时没题</div>';
  }
  /* 空态下这块「点题库卡片展开操作…」的脚注没有任何可指的对象，直接不写；
     页头那颗「+导入题库」也跟着收掉 —— 空态卡里已经有一个导入按钮，
     两颗一模一样的黑按钮隔 80px 并排，是最典型的模板动作。 */
  if (shown) {
    h += '<div class="sl-hint" style="margin:14px 0 0">点题库卡片展开操作，可继续刷 / 背题 / 模拟；导入的题库随时可以再导入</div>';
  }
  var impBtn = document.querySelector("#tab-bank .imp-btn");
  if (impBtn) impBtn.style.display = shown ? "" : "none";
  document.getElementById("bankList").innerHTML = h;
  drawTfUnderline();
  bindBankSwipe();
}

/* 题库 deck：默认整叠收起，点卡片展开一个，再点收起 */
/* 章节 chips：只有这本库真有 ≥2 个章节才出现。导入时没写章节标题的库不会多出一行空筛选。 */
function unitChipsHtml(sid, cur) {
  var units = (typeof bankUnitsOf === "function") ? bankUnitsOf(sid) : [];
  if (units.length < 2) return "";
  var h = '<div class="chips unit-chips">';
  h += '<button class="chip' + (!cur ? " on" : "") + '" onclick="setBankUnit(&quot;' + sid + '&quot;,&quot;&quot;)">整本</button>';
  units.forEach(function (u) {
    h += '<button class="chip' + (cur === u ? " on" : "") + '" title="' + esc(u) + '" ' +
      'onclick="setBankUnit(&quot;' + sid + '&quot;,&quot;' + esc(u).replace(/"/g, "&quot;") + '&quot;)">' +
      esc(u.length > 12 ? u.slice(0, 12) + "…" : u) + "</button>";
  });
  return h + "</div>";
}
/* 卡片副行放不下整段章节名：「第一章 数据库基础」压到「第一章」，
   没有「第 N 章」这种前缀的（比如「索引与优化」）留前 6 字 */
function unitShort(u) {
  var m = /^第\s*[一二三四五六七八九十百零〇\d]+\s*[章节讲部篇]/.exec(String(u || ""));
  if (m) return m[0].replace(/\s+/g, "");
  var s = String(u || "");
  return s.length > 6 ? s.slice(0, 6) + "…" : s;
}
var bankOpenId = null;
function bankToggle(sid) {
  var deck = document.getElementById("bdeck");
  if (!deck) return;
  bankOpenId = (bankOpenId === sid) ? null : sid;
  var cards = deck.querySelectorAll(".bcard");
  for (var i = 0; i < cards.length; i++) {
    var on = cards[i].getAttribute("data-sid") === bankOpenId;
    cards[i].classList.toggle("open", on);
    if (!on) {
      cards[i].classList.remove("swiped");
      var inn = cards[i].querySelector(".bc-inner");
      if (inn) inn.style.transform = "";
    }
  }
}

/* 改名/删除改回左滑出现：仅对「已展开」的卡片生效（未展开时左滑无效） */
function bindBankSwipe() {
  var cards = document.querySelectorAll("#bdeck .bcard");
  for (var i = 0; i < cards.length; i++) {
    (function (card) {
      if (card.dataset.swBound === "1") return;
      card.dataset.swBound = "1";
      var inner = card.querySelector(".bc-inner");
      var head = card.querySelector(".bc-head");
      if (!inner || !head) return;
      var ACTW = 100, startX = 0, startY = 0, base = 0, moved = false, active = false;
      head.addEventListener("pointerdown", function (e) {
        if (!card.classList.contains("open")) return;
        active = true; moved = false;
        startX = e.clientX; startY = e.clientY;
        base = card.classList.contains("swiped") ? -ACTW : 0;
        inner.style.transition = "none";
        try { head.setPointerCapture(e.pointerId); } catch (x) {}
      });
      head.addEventListener("pointermove", function (e) {
        if (!active) return;
        var dx = e.clientX - startX, dy = e.clientY - startY;
        if (!moved && Math.abs(dx) > 8 && Math.abs(dx) > Math.abs(dy)) moved = true;
        if (!moved) return;
        var x = base + dx; if (x > 0) x = 0; if (x < -ACTW) x = -ACTW;
        inner.style.transform = "translateX(" + x + "px)";
        try { e.preventDefault(); } catch (z) {}
      });
      function endSwipe(e) {
        if (!active) return; active = false;
        inner.style.transition = "";
        if (moved) {
          var x = base + (e.clientX - startX);
          if (x < -ACTW / 2) { inner.style.transform = "translateX(-" + ACTW + "px)"; card.classList.add("swiped"); }
          else { inner.style.transform = ""; card.classList.remove("swiped"); }
          card._justSwiped = true;
          setTimeout(function () { card._justSwiped = false; }, 60);
        }
      }
      head.addEventListener("pointerup", endSwipe);
      head.addEventListener("pointercancel", endSwipe);
      head.addEventListener("click", function (e) {
        if (card._justSwiped) { e.stopPropagation(); e.preventDefault(); return; }
        if (card.classList.contains("swiped")) {
          inner.style.transform = ""; card.classList.remove("swiped");
          e.stopPropagation(); e.preventDefault(); return;
        }
        bankToggle(card.getAttribute("data-sid"));
      }, true);
    })(cards[i]);
  }
}

var batchOn = false, batchSel = {};

function renderWrong() {
  var w = wrongList();
  document.getElementById("wrongCount").textContent = w.length + " 题在错题本";
  if (!w.length) {
    batchOn = false; batchSel = {};
    document.getElementById("wrongList").innerHTML =
      '<div class="card pad" style="text-align:center"><div class="bignum" style="font-size:3rem">0</div>' +
      '<div class="cap" style="margin-bottom:0">错题本是空的，继续保持</div></div>';
    return;
  }
  var n = 0;
  for (var k in batchSel) n++;
  var h = "";
  if (batchOn) {
    h += '<div class="bbar">' +
           '<button onclick="selectAllWrong()">全选</button>' +
           '<button class="solid" id="batchGo" onclick="batchRemove()">移出 ' + n + "</button>" +
           '<button onclick="exitBatch()">取消</button></div>' +
           '<div class="sl-hint" style="margin:-4px 0 10px">点题库名可以展开，再勾选要移出的题</div>';
  } else {
    h += '<div class="bbar">' +
           '<button class="solid" style="flex:2" onclick="startSession(&quot;wrong&quot;,&quot;all&quot;, &quot;&quot;)">开始重刷全部 ' +
             w.length + " 题</button>" +
           '<button onclick="enterBatch()">管理</button></div>' +
           '<div class="sl-hint" style="margin:-4px 0 14px">答对不会自动移出错题本，重做对后到「管理」里勾选移出</div>';
  }
  function wrongRow(x) {
    var sel = batchSel[x.id] ? " sel" : "";
    return '<button class="res' + sel + '" data-id="' + x.id + '" onclick="' +
      (batchOn ? "tapSel(&quot;" + x.id + "&quot;)" : "openQuestion(&quot;" + x.id + "&quot;)") + '">' +
      (batchOn ? '<span class="cbx"></span>' : "") +
      "<b>" + esc(x.stem) + "</b>" +
      "<small>" + typeName(x.type) + " · " +
      (isSubjective(x.type) ? "参考答案" : "答案") + " " + esc(answerText(x)) +
      " · " + (prog[x.id].n > 0 ? "错 " + prog[x.id].w + " 次" : "手动标记") + "</small></button>";
  }
  /* 按题库分组：每个库给自己一小块，不再把几个库的错题混成一锅 */
  var groups = [];
  BANK.subjects.forEach(function (s2) {
    var list = w.filter(function (x) { return x.subject === s2.id; });
    if (list.length) groups.push({ id: s2.id, name: s2.name, list: list });
  });
  var orphan = w.filter(function (x) { return !subjectOf(x.subject); });
  if (orphan.length) groups.push({ id: "", name: "已删除的题库", list: orphan });
  h += groups.map(function (g) {
    /* 默认收起：错题一多，全展开会把页面拖得很长。
       批量管理也不强行展开——展开哪一组由用户自己点。 */
    var open = !!wrongOpen[g.id];
    return '<div class="wgroup" data-sid="' + g.id + '"><button class="wg-head" onclick="toggleWrongGroup(&quot;' + g.id + '&quot;)">' +
             '<span class="wg-t">' + esc(g.name) + "</span>" +
             '<span class="wg-n">' + g.list.length + " 题</span>" +
             '<span class="wg-chev">' + (open ? "▴" : "▾") + "</span>" +
           "</button>" +
           (g.id ? '<button class="wg-go" onclick="startWrongBank(&quot;' + g.id + '&quot;)">刷 ' +
                   g.list.length + " 题</button>" : "") +
           "</div>" +
           (open ? g.list.slice(0, 60).map(wrongRow).join("") : "");
  }).join("");
  if (batchOn) {
    h += '<div class="trash" id="trash"><svg class="ico" viewBox="0 0 24 24" style="width:20px;height:20px">' +
         '<path d="M4 7h16M9 7V4h6v3M6 7l1 13h10l1-13"/></svg></div>';
  }
  document.getElementById("wrongList").innerHTML = h;
}
var wrongOpen = {};   /* 每个库的错题块是否展开；默认收起 */

/* 错题本现在从题库页的入口卡打开，是整页层；返回键由 openLayers 统一处理 */
function openWrongPage() {
  var el = document.getElementById("wrongPage");
  if (!el) return;
  renderWrong();
  if (typeof openLayer === "function") openLayer(el);
  else { el.classList.add("on"); if (openLayers.indexOf(el) < 0) openLayers.push(el); syncLayerScrim(); }
}
function closeWrongPage() {
  var el = document.getElementById("wrongPage");
  if (!el) return;
  if (typeof closeLayer === "function") closeLayer(el);
  else { el.classList.remove("on"); var i = openLayers.indexOf(el); if (i >= 0) openLayers.splice(i, 1); syncLayerScrim(); }
}
function toggleWrongGroup(sid) { wrongOpen[sid] = !wrongOpen[sid]; renderWrong(); }
function startWrongBank(sid) { startSession("wrong", sid, ""); }
function enterBatch() { batchOn = true; batchSel = {}; renderWrong(); }
function exitBatch() { batchOn = false; batchSel = {}; renderWrong(); }
function tapSel(id) {
  batchSel[id] = batchSel[id] ? 0 : 1;
  if (!batchSel[id]) delete batchSel[id];
  var el = document.querySelector('.res[data-id="' + id + '"]');
  if (el) {
    if (batchSel[id]) el.classList.add("sel"); else el.classList.remove("sel");
    el.classList.remove("pop"); void el.offsetWidth; el.classList.add("pop");
  }
  var go = document.getElementById("batchGo");
  var n = 0; for (var k in batchSel) n++;
  if (go) go.textContent = "移出 " + n;
}
/* 全选：从上到下错峰打勾，每项 5% 弹性放大，不一次性全亮 */
function selectAllWrong() {
  var rows = [].slice.call(document.querySelectorAll("#wrongList .res"));
  rows.forEach(function (r, i) {
    setTimeout(function () {
      var id = r.getAttribute("data-id");
      batchSel[id] = 1;
      r.classList.add("sel");
      r.classList.remove("pop"); void r.offsetWidth; r.classList.add("pop");
      var go = document.getElementById("batchGo");
      if (go) go.textContent = "移出 " + (i + 1);
    }, i * 45);
  });
}
function batchRemove() {
  var ids = Object.keys(batchSel);
  if (!ids.length) { toast("先勾选要移出的题目"); return; }
  var trash = document.getElementById("trash");
  ids.forEach(function (id, i) {
    var el = document.querySelector('.res[data-id="' + id + '"]');
    setTimeout(function () { flyTo(el, trash); }, i * 70);
  });
  setTimeout(function () {
    ids.forEach(function (id) { P(id).in = 0; });
    batchOn = false; batchSel = {};
    renderWrong(); save();
    toast("已移出错题本 " + ids.length + " 题");
  }, ids.length * 70 + 520);
}
/* 删除卡片沿曲线飞向角落图标：中途抬起、逐渐缩小旋转并淡出 */
function flyTo(el, target) {
  if (!el) return;
  var a = el.getBoundingClientRect();
  var b = (target || document.getElementById("trash")).getBoundingClientRect();
  var dx = (b.left + b.width / 2) - (a.left + a.width / 2);
  var dy = (b.top + b.height / 2) - (a.top + a.height / 2);
  if (!el.animate) { el.style.opacity = "0"; return; }
  el.animate([
    { transform: "translate(0,0) scale(1) rotate(0deg)", opacity: 1 },
    { transform: "translate(" + (dx * 0.3) + "px," + (dy * 0.12 - 46) + "px) scale(.8) rotate(-5deg)",
      opacity: 0.9, offset: 0.42 },
    { transform: "translate(" + dx + "px," + dy + "px) scale(.1) rotate(16deg)", opacity: 0 }
  ], { duration: 520, easing: "cubic-bezier(.5,.05,.45,.95)", fill: "forwards" });
}

/* 提醒的系统门槛：通知权限与省电豁免。桌面回归没有原生桥，
   这时返回 null，界面显示「当前环境不支持」而不是让测试去点系统设置。 */
var remindInfo = null;
function remindInfoGet() {
  try {
    if (window.Android && Android.planRemindState) return JSON.parse(Android.planRemindState());
  } catch (e) { }
  return null;
}
function askRemindPerm() {
  try { if (window.Android && Android.planRemindAsk) Android.planRemindAsk(); } catch (e) { }
}
function askBatteryOpt() {
  try { if (window.Android && Android.planBatteryAsk) Android.planBatteryAsk(); } catch (e) { }
}
/* T4：把最近 20 次 Agent 运行的三级 trace（脱敏）写到系统下载目录 */
function exportTrace() {
  try {
    if (window.Android && Android.exportTrace) {
      var r = Android.exportTrace();
      toast(r ? "诊断包已保存：" + r : "导出失败");
    } else toast("当前环境不能导出诊断包");
  } catch (e) { toast("导出失败"); }
}
window.onRemindPerm = function () {
  remindInfo = remindInfoGet();
  if (curTab === "me") renderAll();
};

/* ===== 概览卡的数字动效 =====
   三个数字都从"上一次看到的值"滚到新值：首次从 0 滚上来，刷完题再进这页能看见
   0 → 5 的过程，比直接换一个静态数字更有"涨了"的反馈；值没变就跳过，不做无意义抖动。
   Chromium 80 没有 @property，所以不用 CSS 计数，走 requestAnimationFrame。 */
var meLastStat = null;      /* 上一次概览卡的数字，用作 count-up 的起点 */
var ovIntroPending = true;  /* 切到「我的」时置 true，只在那一次播入场动画 */
var meStatSig = "";         /* 上次真正画出来的概览数据签名：没变就不重建整卡 */

function statCountUp() {
  var els = document.querySelectorAll("#meStat .stat-n");
  for (var i = 0; i < els.length; i++) (function (el) {
    var from = parseInt(el.getAttribute("data-from"), 10) || 0;
    var to = parseInt(el.getAttribute("data-to"), 10) || 0;
    el.textContent = String(from);
    if (from === to) return;
    var t0 = null;
    function step(ts) {
      if (t0 === null) t0 = ts;
      var p = Math.min(1, (ts - t0) / 520);
      var e = 1 - Math.pow(1 - p, 3);            /* easeOutCubic */
      el.textContent = String(Math.round(from + (to - from) * e));
      if (p < 1) requestAnimationFrame(step);
      else el.textContent = String(to);
    }
    requestAnimationFrame(step);
    el.classList.remove("bump");
    void el.offsetWidth;     /* 强制回流，否则同一个类连续加两次不会重播 */
    el.classList.add("bump");
  })(els[i]);
}

/* 完成率条从 0 长到目标。必须先把宽落成 0、下一帧再给目标值：
   同一帧写两次 width 会被合并成一次，transition 等于失效（直接跳到结果）。

   2026-12-04：这段 0 → 目标 的动画只在「值真的变了」或「卡片刚重建」时播一次。
   以前每次 renderMe 都把宽度打回 0 再长回去——模型下载进度、检查更新回包、
   提醒权限回包都会顺手重建整卡，于是进度条一遍遍从 0 重长，看起来就是反复跳动。 */
var ovRateLast = -1, ovRateRaf = 0, ovRateT = 0;
function statRateGrow(done) {
  var bar = document.getElementById("ovBar");
  if (!bar) return;
  /* 上一次的两步还没跑完就先撤掉，别和新的一次叠着跑（叠了会来回抖） */
  if (ovRateRaf) { cancelAnimationFrame(ovRateRaf); ovRateRaf = 0; }
  if (ovRateT) { clearTimeout(ovRateT); ovRateT = 0; }
  if (done === ovRateLast && bar.style.width) { bar.style.width = done + "%"; return; }
  ovRateLast = done;
  bar.style.width = "0%";
  ovRateRaf = requestAnimationFrame(function () {
    ovRateRaf = 0;
    ovRateT = setTimeout(function () { ovRateT = 0; bar.style.width = done + "%"; }, 60);
  });
}

/* 入场：每次切到「我的」整卡淡入上浮一次。渲染会被点开关之类触发很多次，
   所以用 ovIntroPending 标记，只在真的切页后第一次渲染时播 */
function statIntro() {
  var ov = document.getElementById("meStat");
  if (!ov || !ovIntroPending) return;
  ovIntroPending = false;
  ov.classList.remove("ov-in");
  void ov.offsetWidth;
  ov.classList.add("ov-in");
}

function renderMe() {
  var a = stats("all");
  remindInfo = remindInfoGet();
  /* 第 38 轮：这张卡原来是最典型的"数据看板模板"——三个 30px 的 0 等分并排、
     中间两条竖线、下面再拉一条独立一行的大数字完成率。三格等权没有主次，
     竖线是表格感，全 0 时三个零并排尤其刺眼。
     改成：累计刷题独占左侧大数字，错题/收藏降级成右侧两个小指标（不画竖线），
     完成率收成「标签 · 进度条 · 百分比」一行。 */
  var pv = meLastStat || { seen: 0, wrong: 0, mark: 0 };
  /* 数据没变、又不是刚切进这一页，就不重建这张卡：重建等于换掉 #ovBar，
     它必然从 0 再长一遍。切页（ovIntroPending）仍照常播入场和长条。 */
  var sig = a.seen + "/" + a.wrong + "/" + a.mark + "/" + a.done;
  var statSame = !ovIntroPending && sig === meStatSig && !!document.getElementById("ovBar");
  if (!statSame) {
    document.getElementById("meStat").innerHTML =
      '<div class="stat-head"><b>学习概览</b><span onclick="openFS(&quot;stat&quot;)">查看全部 ›</span></div>' +
      '<div class="ov-row">' +
        '<div class="ov-num"><b class="stat-n" data-from="' + pv.seen + '" data-to="' + a.seen + '">' + pv.seen + "</b><em>题</em>" +
          "<span>累计刷题</span></div>" +
        '<div class="ov-mini">' +
          '<button class="ov-m" onclick="openWrongPage()"><b class="stat-n" data-from="' + pv.wrong +
            '" data-to="' + a.wrong + '">' + pv.wrong + "</b><span>错题</span></button>" +
          '<button class="ov-m" onclick="startSession(&quot;star&quot;,&quot;all&quot;,&quot;&quot;)"><b class="stat-n" data-from="' + pv.mark +
            '" data-to="' + a.mark + '">' + pv.mark + "</b><span>收藏</span></button>" +
        "</div>" +
      "</div>" +
      '<div class="ov-rate"><span>整体完成率</span>' +
        '<div class="pl-bar"><i id="ovBar"></i></div>' +
        "<b>" + a.done + "%</b></div>";
    meLastStat = { seen: a.seen, wrong: a.wrong, mark: a.mark };
    meStatSig = sig;
    statIntro();
    statCountUp();
    statRateGrow(a.done);
  }

  document.getElementById("meSet").innerHTML = (function () {
    /* 15 行平铺在一张卡里，标题/说明/开关三种节奏完全一样，看着就是一堆堆在一起。
       按用途切成 5 组，每组一张卡：组标题在外、行内一列图标 —— 分组本身就是信息。
       第 36 轮：原来每行「灰底图标块 + 粗标题 + 解释性副标 + 控件」四行同构，是最典型的
       模板感。改成 —— 图标收成裸线稿、副标压成右侧可扫读的值、开关行只留标题，
       右列带着真实状态（110% / 1280 题 / DeepSeek / 已就绪），一眼能读。 */
    var grp = [
      ["外观与手感", row("dark", set.theme === "dark" ? "深色模式" : "浅色模式", "", true, set.theme === "dark") +
                     row("haptics", "震动反馈", "", true, set.haptics) +
                     row("autoExp", "答完展开解析", "", true, set.autoExp) +
                     row("font", "字号", "", false, false, false, set.fscale + "%"),
       (set.theme === "dark" ? 1 : 0) + (set.haptics ? 1 : 0) + (set.autoExp ? 1 : 0) + " 项已开"],
      /* 哔哩哔哩收藏、记忆两项按用户要求从设置里撤掉：前者视频页本身就能进，
         后者不再对外暴露入口（openMemory/biliOpen 函数保留，方便以后再加回来） */
      ["内容与服务", row("import", "导入题库", "", false, false, false, importVal()) +
                     row("agent", "大肥鱼", "", false, false, false, agentVal()) +
                     row("asrmodel", "字幕设置", "", false, false, false, asrVal()),
       ""],
      ["提醒与权限", row("remind", "每日提醒", "", false, false, false, "8:30 · 21:00") +
                     row("notify", "通知权限", "", false, false, false, remindInfo
                       ? (remindInfo.granted ? "已允许" : "未允许")
                       : "不支持") +
                     row("battery", "省电豁免", "", false, false, false, remindInfo
                       ? (remindInfo.battery ? "已豁免" : "未设置")
                       : "不支持"),
       "", 1],
      ["数据与调试", row("mcp", "MCP 连接", "", false, false, false, "8765") +
                     row("trace", "导出诊断包", "", false, false, false, "最近 20 次"),
       "", 1],
      /* 清空进度是唯一的危险行，保留一行说明（这里不能只给个值） */
      ["关于与清理", row("update", "检查更新", "", false, false, upd.hasNew, "v" + APP_VER) +
                     row("clear", "清空进度", "做题记录、错题、收藏全部删除", false),
       ""]
    ];
    return grp.map(function (g) {
      /* 第 42 轮：第 4 位为 1 的组走「无框分组」（见 .grp.bare）——
         整页不再是一张模板卡复制五遍，卡留给有实体的内容块。 */
      return '<div class="set-grp"><div class="set-lab"><b>' + g[0] + "</b>" +
             (g[2] ? "<small>" + g[2] + "</small>" : "") + "</div>" +
             '<div class="grp' + (g[3] ? " bare" : "") + '">' + g[1] + "</div></div>";
    }).join("");
  })();
}
/* 设置行图标：24 viewBox 线稿，跟 .ico 一样走 stroke:currentColor / fill:none */
var ROW_ICO = {
  sun: '<circle cx="12" cy="12" r="4.2"/><path d="M12 2.6v2.4M12 19v2.4M4.2 4.2l1.7 1.7M18.1 18.1l1.7 1.7M2.6 12h2.4M19 12h2.4M4.2 19.8l1.7-1.7M18.1 5.9l1.7-1.7"/>',
  moon: '<path d="M20.4 14.2A8.6 8.6 0 1 1 9.9 3.6a6.7 6.7 0 0 0 10.5 10.6z"/>',
  haptics: '<rect x="8.4" y="2.6" width="7.2" height="18.8" rx="2.4"/><path d="M4.4 9.2v5.6M19.6 9.2v5.6"/>',
  autoExp: '<path d="M4 5.6h16M4 12h10M4 18.4h7"/><path d="M16.4 15.2l2.4 2.4 2.4-2.4"/>',
  import: '<path d="M12 3.6v9.2"/><path d="M8.3 9.5L12 13.2l3.7-3.7"/><path d="M4.4 18.6h15.2"/>',
  agent: '<path d="M4.6 5.6a2.6 2.6 0 0 1 2.6-2.6h9.6a2.6 2.6 0 0 1 2.6 2.6v7.4a2.6 2.6 0 0 1-2.6 2.6H9.6L4.6 19z"/>',
  mcp: '<path d="M9 3.6v5.6M15 3.6v5.6"/><path d="M5.6 9.2h12.8v3.4a6.4 6.4 0 0 1-12.8 0z"/><path d="M12 19.4v1.8"/>',
  bili: '<rect x="2.8" y="5" width="18.4" height="14" rx="4"/><path d="M10 9.6l5 2.4-5 2.4z"/>',
  asrmodel: '<rect x="3" y="6.4" width="18" height="11.2" rx="2.6"/><path d="M6.6 13.4h5.6M14.4 13.4h3"/>',
  remind: '<path d="M12 3.4a5.2 5.2 0 0 1 5.2 5.2v3.6l2 3.6H4.8l2-3.6V8.6A5.2 5.2 0 0 1 12 3.4z"/><path d="M9.9 19.8a2.2 2.2 0 0 0 4.2 0"/>',
  notify: '<path d="M12 3.4l7 2.6v5.4c0 4.2-3 7.4-7 9.2-4-1.8-7-5-7-9.2V6z"/><path d="M9.1 11.8l2.2 2.2 4-4"/>',
  battery: '<rect x="2.6" y="7.4" width="15.2" height="9.2" rx="2.8"/><path d="M20.4 10.4v3.4"/><path d="M9.4 9.7l-2.1 3.4h3.2l-1.4 3 3.4-3.9"/>',
  font: '<path d="M4.6 19.4L10.8 4.4l6.2 15"/><path d="M7.2 14.2h7.2"/><path d="M17.6 19.4h2.8"/>',
  memory: '<rect x="3.4" y="4.6" width="17.2" height="14.8" rx="3.2"/><path d="M7.8 9.4h5.4M7.8 13.6h8.4"/>',
  trace: '<path d="M3.6 8.6l4-4h8.8l4 4v10.6a2.2 2.2 0 0 1-2.2 2.2H5.8a2.2 2.2 0 0 1-2.2-2.2z"/><path d="M3.6 8.6h16.8M12 4.6v14"/>',
  update: '<path d="M4.2 12a7.8 7.8 0 0 1 13.2-5.6"/><path d="M17.6 3.6v3.6h-3.6"/><path d="M19.8 12a7.8 7.8 0 0 1-13.2 5.6"/><path d="M6.4 20.4v-3.6h3.6"/>',
  clear: '<path d="M4.6 7h14.8"/><path d="M9.4 7V4.8h5.2V7"/><path d="M6.6 7l.9 12.4h9l.9-12.4"/>'
};
/* mark=true 时在标题后挂一个小红点。做成参数而不是直接改 DOM，
   这样 renderMe 每次重画列表，标记都会跟着 upd 状态重新出现。
   val = 右侧的可扫读状态（原来一长串解释性副标压成这个）。 */
function row(k, title, sub, sw, on, mark, val) {
  var fn = k === "dark" ? "toggleSet('dark', event)"
         : k === "haptics" ? "toggleSet('haptics', event)"
         : k === "autoExp" ? "toggleSet('autoExp', event)"
         : k === "font" ? "openFontDial()"
         : k === "import" ? "openImport()"
         : k === "agent" ? "openAgentCfg()"
         : k === "mcp" ? "openMcpCfg()"
         : k === "bili" ? "biliOpen()"
         : k === "asrmodel" ? "openAsrModels()"
         : k === "remind" ? "openPlans()"
         : k === "notify" ? "askRemindPerm()"
         : k === "battery" ? "askBatteryOpt()"
         : k === "memory" ? "openMemory()"
         : k === "trace" ? "exportTrace()"
         : k === "update" ? "checkUpdate(true)" : "askClear()";
  var ic = k === "dark"
    ? (set.theme === "dark" ? ROW_ICO.moon : ROW_ICO.sun)
    : (ROW_ICO[k] || ROW_ICO.memory);
  return '<div class="row" data-k="' + k + '" onclick="' + fn + '">' +
         '<i class="ri"><svg class="ico" viewBox="0 0 24 24">' + ic + "</svg></i>" +
         '<div class="rc"><b>' + title + (mark ? '<i class="dot"></i>' : "") + "</b>" +
         (sub ? "<em>" + sub + "</em>" : "") + "</div>" +
         '<div class="re">' +
           (val ? '<span class="rv">' + val + "</span>" : "") +
           (sw ? '<span class="sw' + (on ? " on" : "") + '"></span>'
               : '<span class="chev">›</span>') +
         "</div></div>";
}

/* 设置页右侧那列值：把原来那段"解释功能原理"的副标压成一个能扫一眼的短状态 */
function importVal() {
  try {
    var n = subjQs("all").length;
    return n ? (n + " 题") : "未导入";
  } catch (e) { return "未导入"; }
}
function agentVal() {
  try {
    if (agentMode() === "login") {
      var st = dsStatus();
      return st && st.loggedIn ? "已登录" : "未登录";
    }
    var a = set.agent || {};
    return String(a.model || "").trim() || "未配置";
  } catch (e) { return "未配置"; }
}
function asrVal() {
  try {
    var s = asrModelSub();
    if (s.indexOf("已就绪") >= 0) return "已就绪";
    return "未下载";
  } catch (e) { return "未下载"; }
}
function renderAll() {
  if (curTab === "home") renderHome();
  else if (curTab === "bank") { renderBank(); requestAnimationFrame(stackCards); }
  else if (curTab === "video") { if (typeof biliTabRender === "function") biliTabRender(); }
  else renderMe();
}

/* 题库页卡片堆叠：顶部卡片先粘住，被后续卡片覆盖时逐层压缩、变淡 */
function stackCards() {
  var cards = [].slice.call(document.querySelectorAll("#bankList .swipe"));
  var i;
  for (i = 0; i < cards.length; i++) {
    cards[i].style.position = "sticky";
    cards[i].style.top = (72 + i * 10) + "px";
    cards[i].style.zIndex = String(10 + i);
  }
  for (i = 0; i < cards.length; i++) {
    var nx = cards[i + 1];
    if (!nx) { cards[i].style.transform = ""; cards[i].style.opacity = ""; continue; }
    var cr = cards[i].getBoundingClientRect(), nr = nx.getBoundingClientRect();
    var ov = Math.max(0, Math.min(1, (cr.bottom - nr.top) / (cr.height || 1)));
    cards[i].style.transform = "scale(" + (1 - 0.05 * ov) + ") translateY(" + (-8 * ov) + "px)";
    cards[i].style.opacity = String(1 - 0.22 * ov);
  }
}
/* v3.1：大标题滚动收起（原型 .scrolled）。页面滚动发生在 document 上，
   只对当前显示的 tab 页打标记；切页时由 swapPage 收尾再同步一次。 */
function syncLtFold() {
  var pg = document.querySelector(".page.on");
  if (pg) pg.classList.toggle("scrolled", (window.scrollY || document.documentElement.scrollTop || 0) > 8);
}
window.addEventListener("scroll", function () { if (curTab === "bank") stackCards(); syncLtFold(); }, { passive: true });

function pickMode(mode, sid) { startSession(mode, sid, ""); }
function toggleSet(k, ev) {
  var p = pointOf(ev);
  if (k === "dark") { setTheme(set.theme === "dark" ? "light" : "dark", p.x, p.y); jiggleSiblings(k); return; }
  if (k === "haptics") set.haptics = set.haptics !== true;
  if (k === "autoExp") set.autoExp = set.autoExp !== true;
  renderAll(); save(); jiggleSiblings(k);
}
function cycleFont() {
  set.fscale = set.fscale >= 120 ? 90 : set.fscale + 10;
  applyTheme(); renderAll(); save();
  moveTabPill(false);        /* 字号一变按钮就变宽，胶囊得跟上，不然会盖不住图标 */
}
var THEME_ICO_MOON = '<svg class="ico" viewBox="0 0 24 24" style="width:19px;height:19px"><path d="M20.5 14.2A8.5 8.5 0 1 1 9.8 3.5a6.6 6.6 0 0 0 10.7 10.7z"/></svg>';
var THEME_ICO_SUN = '<svg class="ico" viewBox="0 0 24 24" style="width:19px;height:19px"><circle cx="12" cy="12" r="4.2"/><path d="M12 2.5v2.6M12 18.9v2.6M4.2 4.2l1.8 1.8M18 18l1.8 1.8M2.5 12h2.6M18.9 12h2.6M4.2 19.8l1.8-1.8M18 6l1.8-1.8"/></svg>';
function applyTheme() {
  document.documentElement.setAttribute("data-theme", set.theme === "dark" ? "dark" : "light");
  document.documentElement.style.fontSize = (16 * set.fscale / 100) + "px";
  applyChatFs();
  /* 主题按钮图标反映当前主题：深色显示月亮、浅色显示太阳，点一下就知道会切到哪 */
  var _tb = document.getElementById("themeBtn");
  if (_tb) _tb.innerHTML = set.theme === "dark" ? THEME_ICO_MOON : THEME_ICO_SUN;
  /* 状态栏/导航栏的图标深浅和窗口底色在原生层，换肤时要一起告诉它。
     位图波期间先压住：系统栏图标如果当场翻色，会跟盖板上的旧帧对不上（顶部那一条
     会变成"深底配浅图标"），等波扫完再一次性换。 */
  if (!waveDeferHint && window.Android && Android.themeHint) { try { Android.themeHint(set.theme !== "dark"); } catch (e) {} }
}
/* 原生量到的系统栏高度（物理像素），换算成 CSS px 塞给 --sat/--sab */
window.__insets = function (top, bottom) {
  var d = devicePixelRatio || 1, s = document.documentElement.style;
  s.setProperty("--sat", (top / d) + "px");
  s.setProperty("--sab", (bottom / d) + "px");
};

/* 圆形扩散换肤：新内核走 View Transitions，只裁切整页快照，题干/选项/卡片本身不缩放不变形；
   老 Android WebView 没有该 API，退化成「一帧换色 + 一圈扩散描边」。
   为什么不再搬第二份界面：2026-11-29 在真机（Chrome 80 / 软件光栅）逐帧量过，
   旧方案（克隆整页 DOM 当快照 + 每帧动 clip-path）单帧最长 217ms，420ms 的波只出 11 帧，
   而且换色前还要先克隆(10ms)+强制布局(85ms)+首帧光栅，点下去先卡 200ms 才起步。
   拆开试过：去掉阴影、铺合成层、外层裁切内层合成，单帧仍是 83~200ms —— 瓶颈是
   「整屏第二份文字和投影每帧重画」，不是裁切方式，CSS 层面救不回来。
   换成一帧换色后，只剩下一次 90ms 左右的整页重画（不可避免），圆环跑合成层不掉帧。
   代价是丢掉「新界面从圆里涌出来」的观感，接受与否由用户裁定。 */
function pointOf(ev) {
  if (ev && ev.touches && ev.touches[0]) return { x: ev.touches[0].clientX, y: ev.touches[0].clientY };
  if (ev && ev.clientX) return { x: ev.clientX, y: ev.clientY };
  return { x: innerWidth / 2, y: 60 };
}
var ringEl = null, waveSeq = 0;
/* 扩散描边：尺寸一次定死（到最远角），只动 transform/opacity */
function themeRing(x, y) {
  if (ringEl && ringEl.parentNode) ringEl.parentNode.removeChild(ringEl);
  var r = Math.ceil(Math.hypot(Math.max(x, innerWidth - x), Math.max(y, innerHeight - y)));
  var d = document.createElement("div");
  d.className = "theme-ring";
  d.style.width = d.style.height = (r * 2) + "px";
  d.style.left = (x - r) + "px";
  d.style.top = (y - r) + "px";
  d.style.opacity = "0";
  document.body.appendChild(d);
  ringEl = d;
  /* 老到连 Web Animations 都没有就干脆不放环：换色本身已经发生了 */
  if (!d.animate) { d.parentNode.removeChild(d); ringEl = null; return; }
  /* 调试用慢放：window.__ringScale = 10 时整段拉长 10 倍，方便逐帧看这个环的形状 */
  var dur = Math.round(440 * (window.__ringScale > 0 ? window.__ringScale : 1));
  d.animate([
    { transform: "scale(.03)", opacity: .55 },
    { transform: "scale(.62)", opacity: .26, offset: .55 },
    { transform: "scale(1)", opacity: 0 }
  ], { duration: dur, easing: "cubic-bezier(.3,0,.2,1)" });
  setTimeout(function () {
    if (ringEl === d) ringEl = null;
    if (d.parentNode) d.parentNode.removeChild(d);
  }, dur + 60);
}
/* 换色这一帧要掐掉元素自己的过渡，让真界面一次到位（.cat 上挂着 background/color .2s，
   不掐的话换完还要在 200ms 里慢慢爬色）。摘除放在两帧之后：rAF 回调跑在本帧样式计算之前，
   只等一帧等于什么都没掐住。 */
function paintNow() {
  var root = document.documentElement;
  root.classList.add("swap");
  applyTheme();
  requestAnimationFrame(function () {
    requestAnimationFrame(function () { root.classList.remove("swap"); });
  });
}
function setTheme(next, x, y) {
  /* 抓帧已完成、颜色还没落（原生的盖板已经贴在屏幕上）：这时 pending 里的目标才是
     "即将生效"的那个状态。再点一次就是把那个目标反过来，等 go 一起落色——
     要是按 set.theme 去算，两次点击会算出同一个目标，多出来的那一下就被吃掉了
     （连点 31 次只翻 30 次，就是这一下丢的）。 */
  if (wavePending) {
    wavePending.next = wavePending.next === "dark" ? "light" : "dark";
    ++waveSeq;
    return;
  }
  if (next === set.theme) return;
  ++waveSeq;
  var my = waveSeq;
  /* 新内核：让 View Transitions 对整页快照做圆形裁切，页面本身不缩放 */
  if (document.startViewTransition) {
    set.theme = next;
    if (curTab === "me") patchThemeRow();
    save();
    var st = document.documentElement.style;
    var r = Math.ceil(Math.hypot(Math.max(x, innerWidth - x), Math.max(y, innerHeight - y)));
    st.setProperty("--vx", x + "px");
    st.setProperty("--vy", y + "px");
    st.setProperty("--vr", r + "px");
    var painted = false;
    document.startViewTransition(function () {
      if (my !== waveSeq || painted) return;
      painted = true;
      paintNow();
    });
    setTimeout(function () { if (my === waveSeq && !painted) { painted = true; paintNow(); } }, 900);
    return;
  }
  /* 老内核：让原生抓一帧旧界面盖住屏幕，页面在盖板下换色，再由原生挖洞放出新界面。
     页面自己克隆 DOM 当快照那条路已经废弃——真机单帧 83~217ms（见 MainActivity.themeWave 注释）。 */
  /* 全屏播放时不走位图波：视频是 Chromium 自己的合成层，PixelCopy 抓到的那块
     常常是黑的，洞外会露出一片黑边。这里退回"一帧换色 + 描边"。 */
  var inVideo = document.querySelector("#tab-video.bili-full");
  if (nativeWave() && !inVideo) {
    /* 波的寿命（含抓帧那几十毫秒）。频繁点按是这里的关键分叉：
       波还在走时再抓帧，抓到的是"上一轮圆已经扫到一半"的画面，那张图当盖板用，
       洞外就是两套主题拼在一起的半圆——用户看到的"UI 显示错乱"就是这个。
       所以波期间不再抓帧，只在盖板下面直接换色：颜色照样跟着手指走，
       正在扩散的圆继续往前走，画面不会出现贴错的旧帧。 */
    var dur = window.__waveDur > 0 ? window.__waveDur : 420;
    if (performance.now() < waveLiveTill) {
      /* 已经落色、波还在走：不再抓帧，直接换色 */
      set.theme = next;
      if (curTab === "me") patchThemeRow();
      save();
      paintNow();
      return;
    }
    wavePending = { next: next, x: x, y: y, my: my };
    waveLiveTill = performance.now() + dur + 60;
    waveDeferHint = true;
    try {
      /* 调试用慢放：window.__waveDur = 3000 时整段拉长，方便逐帧看洞口边缘 */
      Android.themeWave(x, y, dur);
    } catch (e) {
      wavePending = null;
      waveLiveTill = 0;
      plainSwap(next, x, y);
      return;
    }
    /* 抓帧/桥异常时原生会回调 __themeWaveFail；这里再加一道时限，绝不让开关停在旧状态 */
    setTimeout(function () {
      if (!wavePending || wavePending.my !== my) return;
      if (wavePending.stale) { wavePending = null; waveLiveTill = 0; return; }
      wavePending = null;
      plainSwap(next, x, y);
    }, 700);
    return;
  }
  plainSwap(next, x, y);
}
var wavePending = null;
/* 上一轮波结束的时间点（见 setTheme 里那段"波期间不抓帧"） */
var waveLiveTill = 0;
/* 位图波期间压住系统栏配色（见 applyTheme 里那条注释），波扫完再放出来 */
var waveDeferHint = false;
function nativeWave() {
  return !!(window.Android && Android.themeWave && Android.themeWaveRun);
}
/* 兜底（新内核不需要、原生抓不到帧时用）：一帧换色 + 一圈扩散描边 */
function plainSwap(next, x, y) {
  waveDeferHint = false;
  waveLiveTill = 0;
  set.theme = next;
  if (curTab === "me") patchThemeRow();
  save();
  paintNow();
  themeRing(x, y);
}
/* 原生盖板已就位：现在换色（用户看不见），落定后再让原生开洞 */
window.__themeWaveGo = function () {
  var p = wavePending;
  if (!p) return;
  wavePending = null;
  /* 换完色要等两帧让新配色真的画出来，否则洞刚开那一瞬可能还是旧色 */
  if (!p.stale) {
    set.theme = p.next;
    if (curTab === "me") patchThemeRow();
    save();
    paintNow();
  }
  requestAnimationFrame(function () {
    requestAnimationFrame(function () {
      try { if (window.Android && Android.themeWaveRun) Android.themeWaveRun(); } catch (e) { }
      /* 波扫完再放开系统栏配色：盖板撤掉的那一刻，状态栏底色和图标一起换 */
      var durMs = window.__waveDur > 0 ? window.__waveDur : 420;
      setTimeout(function () {
        waveDeferHint = false;
        if (window.Android && Android.themeHint) { try { Android.themeHint(set.theme !== "dark"); } catch (e) { } }
      }, durMs + 40);
    });
  });
};
/* 原生把盖板撤了：从这一刻起再点就该抓新的一帧，别再拿"波期间"那条路兜着。
   留 80ms 余量——盖板刚移除的那一帧画面里可能还带着它，抓出来的图会是脏的。 */
window.__themeWaveDone = function () {
  waveLiveTill = performance.now() + 80;
};
/* 原生抓帧失败：撤掉盖板，走兜底 */
window.__themeWaveFail = function () {
  var p = wavePending;
  if (!p) return;
  wavePending = null;
  /* 已被后续点击作废：颜色早就换过了，别拿旧目标再翻一次 */
  if (p.stale) { waveLiveTill = 0; return; }
  plainSwap(p.next, p.x, p.y);
};
/* 只重画「外观与手感」那一行 + 它的小结，供换肤时用（见 setTheme） */
function patchThemeRow() {
  var r = document.querySelector('#meSet .row[data-k="dark"]');
  if (!r) return;
  var b = r.querySelector(".rc b");
  if (b) b.textContent = set.theme === "dark" ? "深色模式" : "浅色模式";
  var sv = r.querySelector(".ri svg");
  if (sv) sv.innerHTML = set.theme === "dark" ? ROW_ICO.moon : ROW_ICO.sun;
  var sw = r.querySelector(".sw");
  if (sw) { if (set.theme === "dark") sw.classList.add("on"); else sw.classList.remove("on"); }
  var sum = document.querySelector("#meSet .set-grp .set-lab small");
  if (sum) {
    var n = (set.theme === "dark" ? 1 : 0) + (set.haptics ? 1 : 0) + (set.autoExp ? 1 : 0);
    sum.textContent = n + " 项已开";
  }
}
function onThemeTap(ev) {
  var p = pointOf(ev);
  setTheme(set.theme === "dark" ? "light" : "dark", p.x, p.y);
}
/* 开关组联动：同组其他开关按距离错峰轻震，只动不改变状态 */
function jiggleSiblings(k) {
  var rows = [].slice.call(document.querySelectorAll("#meSet .row"));
  var at = -1;
  rows.forEach(function (r, i) { if (r.getAttribute("data-k") === k) at = i; });
  if (at < 0) return;
  rows.forEach(function (r, i) {
    if (i === at) return;
    setTimeout(function () {
      r.classList.add("jig");
      setTimeout(function () { r.classList.remove("jig"); }, 320);
    }, Math.abs(i - at) * 70);
  });
}
/* 清空「这一个题库」的进度：只抹做题记录与续刷快照，
   错题本标记和收藏保留——那是复习材料，不该被“重刷”顺手清掉。 */
function askClearBank() {
  var sid = S && S.subject;
  var s = subjectOf(sid);
  if (!sid || !s) { toast("现在没有打开的题库"); return; }
  var t = stats(sid);
  var __desc = t.seen
      ? "这个题库已刷 " + t.seen + " / " + t.total + " 题，清空后会回到未刷状态，方便重刷；错题本和收藏保留"
      : "这个题库还没有做题记录，清空不会有变化；错题本和收藏保留";
  var __do = function () { clearBankProgress(sid); };
  if (window.GI && GI.swipeConfirm) {
    GI.swipeConfirm({ title: "清空「" + s.name + "」的进度？", desc: __desc, okText: "已清空", action: __do });
  } else {
    glass({ title: "清空「" + s.name + "」的进度？", desc: __desc, ok: ["确认清空", __do] });
  }
}
function clearBankProgress(sid) {
  var s = subjectOf(sid);
  if (!sid || !s) return;
  BANK.questions.forEach(function (q) {
    if (q.subject !== sid) return;
    var p = prog[q.id];
    if (!p) return;
    /* 错题/收藏留成空进度：inWrong 与收藏都读 prog，直接删会把它们一起抹掉 */
    var keepIn = inWrong(q) ? 1 : 0, keepB = p.b ? 1 : 0;
    if (keepIn || keepB) prog[q.id] = { n: 0, w: 0, last: 0, t: 0, b: keepB, in: keepIn };
    else delete prog[q.id];
  });
  if (S && S.subject === sid) {
    S.idx = 0;
    S.picks = {}; S.graded = {}; S.text = {}; S.self = {}; S.sub = {}; S.refShut = {};
    S.state = ""; S.doneAt = 0;
  }
  progMayEmpty = (progCount(prog) === 0);
  save();
  /* save() 会按当前会话再写一份快照，这里在它之后把这个库的快照删掉 */
  delete resume[sid];
  store.write(LS.r, resume);
  if (S && S.subject === sid) render();
  renderAll();
  toast("已清空「" + s.name + "」的进度");
}
function askClear() {
  var __do = function () { progMayEmpty = true; prog = {}; localStorage.removeItem(LS.p); renderAll(); toast("已清空"); };
  if (window.GI && GI.swipeConfirm) {
    GI.swipeConfirm({ title: "清空全部进度？", desc: "做题记录、错题本、收藏都会被删除，无法恢复", okText: "已清空", action: __do });
  } else {
    glass({ title: "清空全部进度？", desc: "做题记录、错题本、收藏都会被删除，无法恢复", ok: ["确认清空", __do] });
  }
}

/* ===== 字幕设置（只有本地 X-ASR 一条路） ===== */
function asrModelSub() {
  try {
    if (!window.Android || !Android.asrModels) return "本地字幕 · 需下载模型";
    var a = JSON.parse(Android.asrModels());
    var ready = false, sel = "";
    for (var i = 0; i < a.length; i++) {
      if (a[i].installed) ready = true;
      if (a[i].selected) sel = a[i].label;
    }
    return ready ? ("本地字幕 · 已就绪" + (sel ? " · " + sel : ""))
                 : "本地字幕 · 未下载模型，点这里下载";
  } catch (e) { return "本地字幕 · 需下载模型"; }
}
function asrMb(n) { return (n / 1048576).toFixed(0) + " MB"; }
function openAsrModels() {
  var sh = document.getElementById("sheet3");
  if (!sh) return;
  /* 不要标题栏和关闭键：下滑面板或点面板外的遮罩即可关闭（openLayer 已带遮罩） */
  sh.innerHTML = '<div class="handle"></div>'
    + '<div class="subs-note" id="subsNote">'
    + '由自研的加速推理框架 + X-ASR（升级量化版）在本机离线生成字幕，需要先下载模型，才能提前生成字幕。'
    + '</div>'
    + '<div id="asrModelList"></div>';
  openLayer(sh);
  asrModelRender();
}
function closeAsrModels() {
  var sh = document.getElementById("sheet3");
  if (sh) closeLayer(sh);
}
var __dl = {};   /* id -> {state, pct, msg}：下载态只存在 JS 里，用来切按钮和文案 */

function asrModelRender() {
  var box = document.getElementById("asrModelList");
  if (!box) return;
  var a;
  try { a = JSON.parse(Android.asrModels()); }
  catch (e) { box.innerHTML = '<div class="subs-note">读取模型状态失败</div>'; return; }
  if (!a.length) { box.innerHTML = '<div class="subs-note">没有可用的本地模型</div>'; return; }
  var h = '';
  for (var i = 0; i < a.length; i++) {
    var m = a[i];
    var d = __dl[m.id];
    /* 原生侧正在后台下载（APP 重启后这次会话里没有 __dl 记录）：按 running 补一份，
       否则按钮会变回「下载模型」，用户一停 APP 再进来就像从没下过。 */
    if (m.running && !(d && (d.state === "downloading" || d.state === "unzipping"))) {
      d = __dl[m.id] = { state: "downloading", pct: m.progress || 0, msg: "" };
    }
    var busy = !!(d && (d.state === "downloading" || d.state === "unzipping"));
    var pct = m.installed ? 100
            : busy ? (typeof d.pct === "number" ? d.pct : 0)
            : (m.progress || 0);
    var tagTx = m.installed ? (m.stale ? '有新版本' : '已就绪')
             : busy ? (d.state === "unzipping" ? '校验中' : '下载中 ' + pct + '%')
             : (pct > 0 ? '已下载 ' + pct + '%' : '未下载');
    h += '<div class="mdl">'
      + '<div class="mdl-top">'
        + '<div class="mdl-name">' + m.label + '</div>'
        + '<span class="mdl-tag' + (m.installed ? (m.stale ? " warn" : " ok") : "") + '" id="asrState-' + m.id + '">'
        + tagTx + '</span>'
      + '</div>'
      + '<div class="mdl-sub">' + m.desc + '</div>'
      + '<div class="mdl-spec">'
        + '<div class="mdl-kv"><span>语言</span><b>中文 / 英文（带标点）</b></div>'
        + '<div class="mdl-kv"><span>体积</span><b>' + asrMb(m.size) + '</b></div>'
      + '</div>'
      + '<div class="mdl-bar"><i id="asrBar-' + m.id + '" style="width:' + pct + '%"></i></div>'
      + (d && d.state === "error" && d.msg ? '<div class="mdl-hint" id="asrHint-' + m.id + '">' + d.msg + '</div>' : '')
      + '<div class="mdl-acts" id="asrActs-' + m.id + '">' + asrModelActs(m) + '</div>'
      + (m.installed && m.stale ? asrUpdLogHtml() : '')
      + '</div>';
  }
  box.innerHTML = h;
}
function asrModelActs(m) {
  var d = __dl[m.id];
  if (d && (d.state === "downloading" || d.state === "unzipping")) {
    /* 下载/校验期间按钮锁住，连点也不会再开一个任务。 */
    return '<button class="mdl-btn" disabled>'
         + (d.state === "unzipping" ? '校验中…' : '下载中…') + '</button>';
  }
  var out = '';
  if (m.installed) {
    out += (m.selected ? '<span class="mdl-using">当前使用中</span>'
                       : '<button class="mdl-btn" onclick="asrModelSelect(&#39;' + m.id + '&#39;)">启用</button>');
    /* 上游换了新包：发布侧已经把旧包删掉，续传无从谈起，只能删干净整包重下 */
    if (m.stale) {
      out += '<button class="mdl-btn warn" onclick="asrModelUpgrade(&#39;' + m.id + '&#39;)">上游更新</button>';
    }
    out += '<button class="mdl-btn ghost" onclick="asrModelDelete(&#39;' + m.id + '&#39;)">删除</button>';
  } else {
    /* 中断过就接着上次的进度续传，按钮文案仍是「下载模型」。 */
    out += '<button class="mdl-btn" onclick="asrModelDownload(&#39;' + m.id + '&#39;)">下载模型</button>';
  }
  return out;
}

/** 上游更新：先删本地模型包，再按当前清单整包重下（前台服务里做，退后台也能跑完）。 */
function asrModelUpgrade(id) {
  __dl[id] = { state: "downloading", pct: 0, msg: "" };
  asrModelRender();
  try { Android.asrModelUpgrade(id); }
  catch (e) { delete __dl[id]; asrModelRender(); toast("启动模型更新失败"); }
}
/** 上游声明（模型版本 / 框架版本 / 两条日志），拉不到就是空对象。 */
function asrUpstream() {
  try { return JSON.parse(Android.asrUpstream ? Android.asrUpstream() : "{}"); }
  catch (e) { return {}; }
}
/** 本地模型卡片下方的更新日志：和更新弹窗里那段同源，改一处两边都变。 */
function asrUpdLogHtml() {
  var u = asrUpstream();
  var list = (u && u.notes && u.notes.length) ? u.notes : [];
  if (!list.length) list = ["X-ASR 快模型重新量化，整轨识别比上一版更快更稳", "推理框架同步升级，长视频生成字幕更省电不掉帧"];
  return '<div class="mdl-log"><h4>模型更新日志</h4><ul>' +
    list.map(function (x) { return "<li>" + esc(x) + "</li>"; }).join("") +
    "</ul></div>";
}
/* 只重画动作区与状态标签，不整卡重建，下载中刷新不闪。 */
function asrActsPaint(id) {
  var box = document.getElementById("asrActs-" + id);
  if (!box) return;
  var m = null;
  try {
    var a = JSON.parse(Android.asrModels());
    for (var i = 0; i < a.length; i++) if (a[i].id === id) m = a[i];
  } catch (e) { }
  if (!m) return;
  box.innerHTML = asrModelActs(m);
  var st = document.getElementById("asrState-" + id);
  var d = __dl[id];
  if (st && d && (d.state === "downloading" || d.state === "unzipping")) {
    st.textContent = d.state === "unzipping" ? '校验中' : ('下载中 ' + (d.pct || 0) + '%');
  }
}
function asrModelDownload(id) {
  var pct = 0;
  try {
    var a = JSON.parse(Android.asrModels());
    for (var i = 0; i < a.length; i++) if (a[i].id === id) pct = a[i].progress || 0;
  } catch (e) { }
  /* 先本地置成下载中，按钮立刻变灰锁住，再交给原生。 */
  __dl[id] = { state: "downloading", pct: pct, msg: "" };
  asrActsPaint(id);
  Android.asrModelDownload(id);
}
function asrModelSelect(id) { Android.asrModelSelect(id); }
function asrModelDelete(id) { delete __dl[id]; Android.asrModelDelete(id); }
window.giModelStatus = function (o) {
  var bar = document.getElementById('asrBar-' + o.id);
  var st = document.getElementById('asrState-' + o.id);
  var pct = typeof o.pct === 'number' ? Math.max(0, Math.min(100, o.pct)) : 0;
  __dl[o.id] = { state: o.state, pct: pct, msg: o.msg || "" };
  if (bar) bar.style.width = pct + '%';
  if (st) {
    st.textContent = o.state === 'installed' ? '已就绪'
                   : o.state === 'unzipping' ? '校验中'
                   : o.state === 'downloading' ? ('下载中 ' + pct + '%')
                   : o.state === 'error' ? (pct > 0 ? '已下载 ' + pct + '%' : '未下载')
                   : o.msg || st.textContent;
  }
  asrActsPaint(o.id);
  /* 更新弹窗里的「全面更新」也听这条回调：模型装好后由它接着下 APP */
  try { if (window.updModelHook) window.updModelHook(o); } catch (e) {}
  if (o.refresh || o.state === 'error' || o.state === 'installed') {
    asrModelRender();
    if (typeof renderMe === 'function') renderMe();
  }
};
