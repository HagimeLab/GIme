# JS 桥方法表

`Android` 对象是 WebView 里页面与原生之间唯一的通道（`addJavascriptInterface(new Bridge(), "Android")`，见 `MainActivity.java:135`）。页面代码可以调其中任何一个方法，参数完全由页面决定。

这张表是 **P0 的导出面**：把现在暴露出去的东西一次列清楚，标明每个方法的入参形状与信任级别，供 P2 设计 AgentLoop 的工具注册时对照，也供后续安全收口时判断「哪些口子必须先收紧」。

- 生成依据：`app/src/main/java/com/fan/shuatiku/MainActivity.java` 里全部 `@JavascriptInterface` 注解方法（当前 **116 个**；2026-12-04 删掉上游字幕 `biliOfficialSubs` 后是 116 → 115，2026-12-10 为长期事实加回 `factsCall` → 116）。
- P0 已加闸的方法在「P0 校验」一列写明；标 `—` 的表示本次未改动（见文末「P0 没做什么」）。
- 校验规则集中在 `BridgeGuard.java`（纯逻辑、零 Android 依赖），回归用例在 `tools/BridgeTest.java`，由 `tools/check.cmd` 的 `js bridge guard` 段执行。

## 信任级别定义

| 级别 | 含义 | 处理原则 |
| --- | --- | --- |
| **L0 只读** | 只返回数据，不改任何状态 | 可自由调用 |
| **L1 本地写** | 只影响 App 自己的数据（题库、偏好） | 入参需可预期；已有 `BankStore.safe()` 之类兜底 |
| **L2 对外发起** | 会发网络请求或拉起系统界面 | **入参必须过闸**，P0 已覆盖主要几项 |
| **L3 敏感** | 携带凭据、可替换安装包、可执行外部动作 | 最严：来源白名单 + 长度上限；P2 起应改为「一次性令牌」而非直接暴露 |

## 全量方法表

### 生命周期与状态

| # | 方法 | 入参 | 返回 | 级别 | P0 校验 | 说明 |
| --- | --- | --- | --- | --- | --- | --- |
| 1 | `pageReady()` | — | `void` | L0 | — | 页面脚本与事件函数挂好后调用一次；之后才放行排队的导入、启动 MCP 服务 |
| 2 | `mcpStatus()` | — | `String`(JSON) | L0 | — | MCP 服务状态：`{enabled,running,port,token,error}` |
| 3 | `dsStatus()` | — | `String`(JSON) | L0 | — | 内置通道（DeepSeek 登录态）状态 |
| 4 | `appVersion()` | — | `String` | L0 | — | 当前 `versionName`，页面用它和 Release tag 比对 |
| 5 | `themeHint(light)` | `boolean` | `void` | L1 | — | 同步系统栏图标深浅 + 记住冷启动纸色（写 SharedPreferences） |

### 网络与更新

| # | 方法 | 入参 | 返回 | 级别 | P0 校验 | 说明 |
| --- | --- | --- | --- | --- | --- | --- |
| 6 | `chatApi(id, url, body, key)` | `id`、`url`、`body`、`key` | `void`（异步回 `window.onChatApi` / `window.onChatStream`） | **L3** | **id 形状 + url 协议 + body 长度** | 桥里权限最大的口子：`body` 原样发出，`key` 可能随之走。拒时回 `onChatApi(id, 400, …)` |
| 7 | `fpProbe(url)` | `url` | `void`（回 `window.__fp`） | L2 | **协议白名单 + 长度** | 仅 debug 生效（发布包直接 return）；按给定地址带 App UA 发一次 GET |
| 8 | `checkUpdate()` | — | `void` | L2 | — | 打 GitHub Releases API 取最新版 |
| 9 | `downloadUpdate(url)` | `url` | `void` | **L3** | **https + 主机白名单 + 路径/后缀** | 交给系统下载器，下完拉安装页 |
| 10 | `downloadUpdateFrom(urlsJson)` | `String`(JSON 数组) | `void` | **L3** | **逐条过滤，全被拒则整体拒** | 多源逐个试；被跳过的写日志 |
| 11 | `openUrl(url)` | `url` | `void` | L2 | **只允许 http(s)** | `Intent.ACTION_VIEW` 打开系统浏览器 |
| 12 | `openInstallPermission()` | — | `void` | L2 | — | 跳「安装未知应用」授权页 |

### 大肥鱼对话（内置通道）

| # | 方法 | 入参 | 返回 | 级别 | P0 校验 | 说明 |
| --- | --- | --- | --- | --- | --- | --- |
| 13 | `dsLogin()` | — | `void` | L2 | — | 打开 DeepSeek 登录页 |
| 14 | `dsNewChat(convKey)` | `convKey` | `void` | L2 | — | 让上游也新开会话，保证两边一一对应 |
| 15 | `dsDeleteChat(convKey)` | `convKey` | `void` | L2 | — | 删除网页侧对应会话 |
| 16 | `dsLogout()` | — | `void` | L2 | — | 清登录态 |
| 17 | `dsCancel(id)` | `id` | `void` | L2 | **id 形状** | 真正停止一次回答：先 `chatEmit.mute(id)` 静音并丢缓冲，再 `abortChat(id)` 中止 API Key 通道的流读取，内置通道走 `dsBridge.cancel`。迟到的 `onChatApi` / 增量一律不再回抛。安卓上流读取是 180s 长读 + 独立线程 `disconnect` 取消（真机实测 0.4s 断开，且不再被 1.5s 读超时误杀）；桌面单测仍走 1.5s 轮询，因为桌面 JDK 打不断阻塞读 |

### 方案库（P1）

| # | 方法 | 入参 | 返回 | 级别 | P0 校验 | 说明 |
| --- | --- | --- | --- | --- | --- | --- |
| 18 | `planSnapshot()` | — | `String`(JSON) | L0 | — | 读全部方案：`{rev, plans:[...]}`；`plans` 只带派生字段与当天排期，不带整份 `days` |
| 19 | `planCreate(goal, days, title, daysJson, clientRev)` | `goal`、`days`、`title`、`daysJson`、`clientRev` | `String`(JSON) | L1 | — | 新建方案，回 `{rev, plan}` 或 `{error}`；`daysJson` 为空时用内置模板拆解 |
| 20 | `planUpdate(id, action, argsJson, clientRev)` | `id`、`action`、`argsJson`、`clientRev` | `String`(JSON) | L1 | — | 改方案；`action` 只认 `PlanStore.ACTIONS` 那九个，其余抛错 |
| 21 | `planDelete(id, clientRev)` | `id`、`clientRev` | `String`(JSON) | L1 | — | 删方案 |

四个方法都由 `PlanStore` 兜底：**rev 对不上就返回 `rev: -1` 且不落盘**，不抛异常也不回 `null`——页面侧拿到的一定是能 `JSON.parse` 的串，错误也包成 `{"error":"…"}`。方案库落在 `filesDir/plans/plans.json`，与 `banks/` 平级。
### MCP 服务

| # | 方法 | 入参 | 返回 | 级别 | P0 校验 | 说明 |
| --- | --- | --- | --- | --- | --- | --- |
| 22 | `mcpReply(id, json)` | `id`、`json` | `void` | L2 | **id 形状 + 回包长度 + 未知 id 打日志** | 页面把工具执行结果交回 HTTP 线程；`id` 形如 `mcp3` |
| 23 | `mcpResetToken()` | — | `String` | L1 | — | 换一把新口令并立即使旧口令失效；返回新口令（明文）供设置页复制。口令落盘经 SecurePrefs 加密，**不进 logcat** |
| 23b | `mcpAlive(id)` | `id` | `boolean` | L0 | **id 形状** | 页面执行 MCP 操作前问「还有人等吗」。20s 超时的请求已被原生撤回，返回 `false` 时页面直接丢弃、不再落盘——这是「超时后重试重复写」的第一道闸 |
| 23c | `mcpSkip(id)` | `id` | `void` | L1 | **id 形状** | 页面确认「这次不执行」时回调：原生清掉操作账本并唤醒同操作的别名请求，客户端下一次重试才能正常执行一次（否则一直挂在一个不会再回包的 wait 上） |

### 文件与题库

| # | 方法 | 入参 | 返回 | 级别 | P0 校验 | 说明 |
| --- | --- | --- | --- | --- | --- | --- |
| 24 | `pickFile()` | — | `void`（回调带结果） | L2 | — | 拉起系统文件选择器（导入题库） |
| 25 | `pickChatFile()` | — | `void` | L2 | — | 拉起文件选择器（大肥鱼附件） |
| 26 | `loadBanks()` | — | `String`(JSON 数组) | L0 | — | 启动时一次性读回全部已导入题库 |
| 27 | `saveBank(id, json)` | `id`、`json` | `boolean` | L1 | — | 写题库文件；落盘前经 `BankStore.save` |
| 28 | `deleteBank(id)` | `id` | `boolean` | L1 | — | 删题库文件；`BankStore.safe(id)` 兜底路径 |
| 29 | `importSample()` | — | `String` | L0 | — | 读内置示例题库原文 |
| 30 | `saveImportSample()` | — | `String` | L1 | — | 把示例题库写到外部下载目录（Q+ 走 MediaStore） |

### 界面与剪贴板

| # | 方法 | 入参 | 返回 | 级别 | P0 校验 | 说明 |
| --- | --- | --- | --- | --- | --- | --- |
| 31 | `copyText(text)` | `text` | `boolean` | L1 | — | 写系统剪贴板（设置页复制地址/口令） |
| 32 | `ouiAction(action, payloadJson)` | `action`、`payloadJson` | `void` | L1 | — | OpenUI 卡片按钮点击；原生侧只打一行 `GImeOui` 日志留痕，不猜业务语义。动作路由在页面侧 `chatOuiRoute`（send/value/submit/nav/approve/adjust/toggle/insight/hitl/bank/wrong/drill/redrill） |

### 提醒与系统权限（P1）

| # | 方法 | 入参 | 返回 | 级别 | P0 校验 | 说明 |
| --- | --- | --- | --- | --- | --- | --- |
| 33 | `planRemindState()` | — | `String`(JSON) | L0 | — | `{granted, battery, sdk}`：通知是否放行、是否已豁免省电、系统版本 |
| 34 | `planRemindAsk()` | — | `void` | L1 | — | Android 13+ 申请 `POST_NOTIFICATIONS`；已拒绝/系统关闭则跳应用通知设置 |
| 35 | `planBatteryAsk()` | — | `void` | L1 | — | 跳系统省电豁免列表；找不到该页时退到应用详情 |
| 36 | `planRemindTest(slot)` | `slot` | `void` | L1 | **仅 debug** | 进程内投递一次提醒：1/2 早/晚提醒、0 模拟开机广播、-1 只取消闹钟；发布包直接 return |

### 方案详情（P1 / S3）

| # | 方法 | 入参 | 返回 | 级别 | P0 校验 | 说明 |
| --- | --- | --- | --- | --- | --- | --- |
| 37 | `planGet(id)` | `id` | `String`(JSON) | L0 | — | 读一份完整方案：`{plan:{days,adjustments,…}}`；详情页逐日渲染用，摘要列表故意不带 `days` |
| 38 | `notifyPhone(title, body)` | `title`、`body` | `boolean` | L1 | — | 立即弹一条方案通知（渠道 `gime-plan`）；body 为空或系统没放行时返回 false |
| 39 | `toolSchemas()` | — | `String`(JSON) | L0 | — | 13 个工具的 schema 唯一真源（Java ToolRegistry）；MCP `tools/list` 与 AgentLoop 的 tools 参数都读这一份 |
| 40 | `agentCall(op, json)` | `op`、`json` | `String`(JSON) | L1 | — | Agent 护栏：begin / tick / check / toolResult / approve / deny / audit / recover / remember / recall / note / finish / uncounted / trace / reset；预算、重复调用、审批来源与恢复计数都在 Java 侧 |
| 41 | `exportTrace()` | — | `String` | L1 | — | 把最近 20 次 Agent 运行的三级 trace + 指标（脱敏）写成 JSON 到系统「下载」目录 |
| 42 | `memoryCall(op, json)` | `op`、`json` | `String`(JSON) | L1 | — | 记忆库：snapshot / save / clear；长期画像与会话摘要落在 filesDir/memory/memory.json |
| 43 | `pickChatImages()` | — | `void`（回调带缩略图清单） | L2 | — | 拉起相册多选（大肥鱼图片附件）：回每张图的缩略图、序号和 `content://` 原图地址，并申请持久读授权 |
| 44 | `uploadChatImage(idx)` | `idx` | `void`（回 `window.onChatImageUp`） | L2 | **idx 越界即拒** | 把相册选的第 idx 张图传到 DeepSeek 网页版换 file id（一张一回调，页面据此显示上传进度） |
| 45 | `viewChatImage(uri, req)` | `uri`、`req` | `void`（回 `window.onChatImageView`） | L2 | **只认 content:// 前缀** | 点聊天里发出去的图片看大图：按原图地址缩到最长边 1280 回 data URL；`req` 是页面这次展示的编号，回来的原图只对得上同一次，收条或换一张就丢弃 |
| 46 | `dsUploadProbe(path)` | `path` | `void`（回 `window.onDsUploadProbe`） | L2 | **只认 /sdcard/ 与 /data/local/tmp/** | 仅 debug 生效；把指定图片按图片附件上传一次，回报 file id（验网页版上传链路用） |
| 47 | `biliStatus()` | — | `String`(JSON) | L0 | — | 绑定状态 `{ok,bound,mid,uname,face,loginAt}`；「我的」那一行和收藏页都读它 |
| 48 | `biliLogin()` | — | `void`（回 `window.onBiliLogin`） | L2 | — | 拉起 B 站网页登录页；回来只回「成功 / 取消」，真判据（`mid>0`）在原生侧 |
| 49 | `biliLogout()` | — | `void`（回 `window.onBiliLogout`） | L1 | — | 清本地会话 + 立即回收全部播放编号 |
| 50 | `biliFolders()` | — | `String`(JSON) | L0 | — | 收藏夹清单（只读）`{ok,folders:[{mediaId,title,count}]}` |
| 51 | `biliItems(fid, pn)` | `fid`、`pn` | `String`(JSON) | L0 | **`biliFid` / `biliPn`** | 某个收藏夹的分页（每页 20 条）`{ok,list,hasMore}` |
| 52 | `biliPrepare(bvid, page)` | `bvid`、`page` | `String`(JSON) | L2 | **`biliBvid` / `biliPage`** | 取 cid → playurl → 立刻换回环编号；回包里的 `src` 只可能是 `127.0.0.1:8766`，不带上游直链也不带 cookie |
| 53 | `biliFullscreen(on)` | `on` | `void` | L2 | — | 进/退全屏：`true` 把 Activity 锁成横屏（`SENSOR_LANDSCAPE`），`false` 恢复跟随系统；只动方向，不碰页面状态 |

### 字幕识别（v1.1.6 起：整段入队走服务，不再由页面驱动引擎）

| # | 方法 | 入参 | 返回 | 级别 | P0 校验 | 说明 |
| --- | --- | --- | --- | --- | --- | --- |
| 54 | `subsStart(bvid, pageStr, title)` | `bvid`、`pageStr`、`title` | `void` | L2 | — | 入队识别某一集；服务会顺带补下一集。页码非法时静默忽略 |
| 55 | `subsStartV(bvid, pageStr, title, vtitle)` | 同上 + `vtitle` | `void` | L2 | — | 带视频标题的入队：缓存目录按视频分组，缺 `vtitle` 会落到 `unknown` 分组 |
| 56 | `subsQueueAll(bvid, pagesCsv, titlesJson, vtitle)` | 逗号分隔页码、与页码同序的标题 JSON 数组 | `String`（入队条数） | L2 | — | 一次把「缓存全集」缺的集写进队列；失败回 `-1`，页面据此退回逐集入队 |
| 57 | `subsCancel(bvid, pageStr)` | `bvid`、`pageStr` | `void` | L2 | — | 取消某一集（排队中直接出队，跑着的在段边界收尾） |
| 58 | `subsPause()` | — | `void` | L1 | — | 暂停：跑到段边界停，队列与断点都保留 |
| 59 | `subsResume()` | — | `void` | L1 | — | 从断点继续 |
| 60 | `subsPaused()` | — | `String`（`"1"` / `"0"`） | L0 | — | 当前是否处于暂停态 |
| 61 | `subsJump(bvid, pageStr)` | `bvid`、`pageStr` | `void` | L2 | — | 插队：当前这集段边界收尾让位，立刻改跑指定集 |
| 62 | `subsPending()` | — | `String`(JSON) | L0 | — | 全库正在跑 + 排队中的前两条 `[{b,p,t,vt,s,c}]`，给收藏页顶部状态条用 |
| 63 | `subsCatalog()` | — | `String`(JSON) | L0 | — | 缓存目录全量：`items` + `running/queued/ready` 计数，分组由页面做（逐条 / 整部取消都读它） |
| 64 | `subsQueue(bvid)` | `bvid` | `String`(JSON) | L0 | — | 某部视频所有分P的进度 `[{p,s,c}]`；队列里没有但轨文件已在的集直接算 `ready`/100 |
| 65 | `subsState(bvid, pageStr)` | `bvid`、`pageStr` | `String`(JSON) | L0 | — | 单集状态：`{ok,state,done,total,pct,title,pending}`，`state` ∈ none/queued/running/ready/failed |
| 66 | `subsRepost(bvid, pageStr)` | `bvid`、`pageStr` | `String`(JSON) | L1 | — | 调试/迁移：把已有轨按整句重新编排（碎片合并 + 按宽度分行）后覆写，回 `{ok,segs}` |
| 67 | `subsTrack(bvid, pageStr)` | `bvid`、`pageStr` | `String`(JSON) / `null` | L0 | — | 整条字幕轨；没有轨时回空 |

### 语音识别引擎与会话级探针（多为 debug 专用）

| # | 方法 | 入参 | 返回 | 级别 | P0 校验 | 说明 |
| --- | --- | --- | --- | --- | --- | --- |
| 68 | `asrStart()` | — | `void` | L2 | — | 开始实时识别会话（配合 `asrPcm` 逐段喂 PCM） |
| 69 | `asrPcm(b64)` | base64 的 16k 单声道 PCM | `void` | L2 | — | 喂一段音频；引擎按帧切，回包走 `asrHost` |
| 70 | `asrStop()` | — | `void` | L2 | — | 收尾出结果并释放会话 |
| 71 | `asrSelfTest(engine)` | `engine`（`rust` / `sherpa`，可空） | `void`（回 `asrHost`） | L1 | **仅 debug** | 内置音频自检，发布包直接 return |
| 72 | `asrSelfTestTrack()` | — | `void` | L1 | **仅 debug** | 用整轨流程跑一遍自检，结果进 `XASR_SELFTEST` 日志 |
| 73 | `asrBenchTrack(pcmName)` | `pcmName`（可空，默认 `test600.pcm`） | `void` | L1 | **仅 debug** | 基准跑一段测试 PCM，量实时率 |
| 74 | `asrProbe()` | — | `String` | L0 | **仅 debug 出细节** | 自检探针：模型文件在位情况、测试音频、版本号；发布包只回 `release` |
| 75 | `audioProbe(url)` | `url` | `void`（回 `window.onAudioProbe`） | L2 | — | 调试用：拉一次 MP4 解成 16k PCM，回时长/峰值/RMS/耗时；文件用完即删 |

### 模型、网络与播放器

| # | 方法 | 入参 | 返回 | 级别 | P0 校验 | 说明 |
| --- | --- | --- | --- | --- | --- | --- |
| 76 | `asrModels()` | — | `String`(JSON) | L0 | — | 字幕模型清单：`{models:[{id,type,size,desc,state,dir}],active}`，字典在 `AsrModels` |
| 77 | `asrModelDownload(id)` | `id` | `void`（进度走通知栏 + `subsState` 式轮询） | L2 | — | 交给前台服务下载：退后台/熄屏继续、进程被杀也能续；源在 `AsrModels`（Gitee 分卷 → GitHub 直链 → 分块 API） |
| 78 | `asrModelSelect(id)` | `id` | `void` | L1 | — | 切换当前模型（识别会话随之重建） |
| 79 | `asrModelDelete(id)` | `id` | `void` | L1 | — | 删除模型目录，回到「未就绪」 |
| 80 | `netKind()` | — | `String` | L0 | — | `wifi` / `mobile` / `none` / `unknown`；WiFi 才让 `<video preload="auto">` 提前囤 |
| 81 | `biliPrefetch(bvid, pageStr)` | `bvid`、`pageStr` | `void` | L2 | **`biliBvid` / `biliPage`** | 页面进播放器后显式预取；入参不过闸就静默丢弃，失败也不弹提示 |
| 82 | `biliVolume()` | — | `String`(JSON) | L0 | — | 设备媒体音量 `{ok,max,cur}` |
| 83 | `biliSetVolume(cur)` | `cur` | `void` | L1 | **夹到 0..max** | 设 STREAM_MUSIC；`flag=0` 不弹系统音量条，条由页面自绘 |
| 84 | `biliBrightness()` | — | `String`(JSON) | L0 | — | 本窗口亮度 `{ok,cur:0-100}`；未单独覆盖时按系统亮度折算 |
| 85 | `biliSetBrightness(pct)` | `pct` | `void` | L1 | **夹到 1..100** | 只改本窗口亮度（免权限、不写系统设置），退出 App 自动回到系统值 |
| 86 | `markMigrated()` | — | `void` | L1 | — | 存档搬完后打标记：置 `ls_migrated` 并清掉中转的那份，下次启动不再重复搬运 |
| 87 | `haptic(ms)` | `ms` | `void` | L1 | **夹到 8..40ms** | 显式触感反馈（面板吸附到某一档时震一下）；框架自带触摸震动已关 |
| 88 | `legacyStorage(json)` | `String`(JSON) | `void` | L1 | — | 首次升级把旧 `file://` 域的 localStorage 存进 SharedPreferences 中转 |
| 89 | `takeLegacyStorage()` | — | `String` | L0 | — | 取回中转的存档（新域启动时读一次） |
| 90 | `installPendingUpdate()` | — | `void` | **L3** | **只认本 App 已下好的包** | 装上次下完的更新包（`REQUEST_INSTALL_PACKAGES` + 系统授权页）；地址来自清单，页面无法指定 |

### B站收藏异步与抖音收藏（视频 tab 第二来源）

| # | 方法 | 入参 | 返回 | 级别 | P0 校验 | 说明 |
| --- | --- | --- | --- | --- | --- | --- |
| 91 | `biliItemsAsync(fid, pn, token)` | `fid`、`pn`、`token` | `void`（回 `window.biliItemsCb(token,json)`） | L0 | **`biliFid` / `biliPn` / `okId`** | `biliItems` 的异步版：网络挪到后台线程，页面不冻；token 对不上就丢弃 |
| 92 | `dyStatus()` | — | `String`(JSON) | L0 | — | 抖音绑定状态 `{ok,bound,uid,nick,avatar,loginAt}`；cookie 只存原生侧，页面拿不到 |
| 93 | `dyLogin()` | — | `void`（回 `window.onDyLogin`） | L2 | — | 拉起抖音网页登录页（真实 WebView，passport `/login_page` 手机号表单）；回来只回「成功 / 取消」，真判据（`sessionid` 相对进来时变化）在原生侧 |
| 94 | `dyLogout()` | — | `void`（回 `window.onDyLogout`） | L1 | — | 清本地会话 + 销毁页内 fetch 传输层 + 只回收抖音来源的播放编号（不动 B 站） |
| 95 | `dyCollectsAsync(cursorStr, token)` | `cursorStr`、`token` | `void`（回 `window.dyCollectsCb(token,json)`） | L0 | **`dyCursor` / `okId`** | 我创建的收藏夹列表 `{ok,folders:[{id,title,count}],hasMore,cursor}`；请求由常驻 WebView 页内 fetch 发出（抖音 JS 自动补签） |
| 96 | `dyItemsAsync(folderId, cursorStr, token)` | `folderId`、`cursorStr`、`token` | `void`（回 `window.dyItemsCb(token,json)`） | L0 | **`dyId` / `dyCursor` / `okId`** | 收藏条目分页：`folderId="all"` 走全部收藏（POST listcollection），否则走指定收藏夹；`{ok,list,hasMore,cursor}` |
| 97 | `dyPrepareAsync(awemeId, token)` | `awemeId`、`token` | `void`（回 `window.dyPrepareCb(token,json)`） | L2 | **`dyId` / `okId`** | 详情 → play_addr（playwm→play 去水印）→ 立刻换回环编号；回包 `src` 只可能是 `127.0.0.1:8766/dy/…`，不带上游直链也不带 cookie |
| 98 | `biliFoldersAsync(token)` | `token` | `void`（回 `window.biliFoldersCb(token,json)`） | L0 | token 非空 ≤40 | `biliFolders` 的异步版：网络挪到后台线程，页面不冻；token 对不上就丢弃 |
| 99 | `biliPrepareAsync(bvid, pageStr, token)` | `bvid`、`pageStr`、`token` | `void`（回 `window.biliPrepareCb(token,json)`） | L2 | **`biliBvid` / `biliPage`** | `biliPrepare` 的异步版：取分 P cid → playurl → 回环编号，骨架先上屏不冻页 |
| 100 | `dyPrewarm()` | — | `void` | L1 | — | 页面按上次来源（`gime.video.src==="dy"`）主动要预热才预热常驻页内 fetch 传输层 |
| 101 | `lvList()` | — | `String`(JSON) | L0 | — | 本地视频库列表 `{ok,list:[{id,title,size,duration,width,height,addedAt,thumb}]}`；私有目录小 JSON + 缩略图 data URL，读盘即回 |
| 102 | `lvPick()` | — | `void`（结果经 `window.onLvImported` / `onLvImportError`） | L1 | — | 拉起系统文件选择器多选 `video/*`；选中后逐条复制进私有库（`LocalVideoStore`），不申请持久授权 |
| 103 | `lvDelete(id)` | `id` | `String`(JSON) | L1 | **`lvId`** | 删媒体 + 缩略图 + 索引，并撤掉指向该文件的播放票（`BiliStream.revokeLocalPath`） |
| 104 | `lvPrepareAsync(id, token)` | `id`、`token` | `void`（回 `window.lvPrepareCb(token,json)`） | L2 | **`lvId` / `okId`** | 私有文件 → 回环编号；回包 `src` 只可能是 `127.0.0.1:8766/local/…`（本地文件 Range 服务，不走 HttpNet 上游） |
| 105 | `dyMixesAsync(cursorStr, token)` | `cursorStr`、`token` | `void`（回 `window.dyMixesCb(token,json)`） | L0 | **`dyCursor` / `okId`** | 我收藏的合集 `{ok,mixes:[{id,title,count,cover,upper}],hasMore,cursor}`；上游为 `mix/listcollection` |
| 106 | `dyMixItemsAsync(mixId, cursorStr, token)` | `mixId`、`cursorStr`、`token` | `void`（回 `window.dyMixItemsCb(token,json)`） | L0 | **`mixId` / `dyCursor` / `okId`** | 合集内作品，形状与收藏条目一致（`{ok,list,hasMore,cursor}`）；顺带把 `aweme_list` 里的 `play_addr` 入短缓存 |
| 107 | `asrModelUpgrade(id)` | `id` | `void`（进度走通知栏 + 字幕设置轮询） | L2 | — | 上游模型换代：先删本地模型包再整包重下。旧包已被上游删掉，本地这份既不能续传也没法回滚 |
| 108 | `asrUpstream()` | — | `String`(JSON) | L0 | — | 上游模型 / 框架版本状态，给更新页与字幕设置判断「要不要换模型」 |
| 109 | `subsQueueSnap()` | — | `String`(JSON) | L0 | — | 全库队列快照 `[{b,p,s,c}]`；语义与 `subsQueue` 对齐，有轨文件但队列没记录的集也算 `ready` |
| 110 | `dyCancelMix()` | — | `void` | L1 | — | 页面离开合集 / 换来源时，取消 Worker 里还没回来的取页请求（一页 1.4 MB，走了就别再下） |
| 111 | `dyPrepareAsyncForce(awemeId, token)` | `awemeId`、`token` | `void`（回 `window.dyPrepareCb(token,json)`） | L2 | **`dyId` / `okId`** | 与 `dyPrepareAsync` 同形，但跳过短缓存：只给「直链过期 403 后重试」用，避免一直拿到同一个失效地址 |
| 112 | `themeWave(cssX, cssY, durCss)` | 三个数（CSS 像素 / 毫秒） | `void`（抓帧失败回调页面走兜底） | L1 | — | 主题切换：PixelCopy 抓一帧**旧**界面盖在 WebView 上，画面不变，再由页面挖洞 |
| 113 | `themeWaveRun()` | — | `void` | L1 | — | 页面换完色了，可以开始挖洞 |
| 114 | `factsCall(op)` | `op` | `String`(JSON) | L1 | — | 长期事实（`filesDir/agent/facts.jsonl`）：`snapshot` 看记了什么、`clear` 忘掉全部。写入仍走 `agentCall("remember")`，这两个口子只给「看/清」用 |

## P0 加的闸门（`BridgeGuard`）

四条规则，全部纯字符串判断，不依赖 Android，可在桌面直接跑单测。

| 闸门 | 方法 | 规则 |
| --- | --- | --- |
| `okId(id)` | `mcpReply` / `chatApi` / `dsCancel` | 非空、≤ 64 字符、只含 `[A-Za-z0-9_-]`。页面实际生成的是 `c12`（`app-chat.js:1847`）与 `mcp3`（`MainActivity.java:532`）这种形状 |
| `navUrl(url)` / `probeUrl(url)` | `openUrl` / `fpProbe` | 只允许 `http(s)://`；必须有主机；不允许 `@` 用户信息；≤ 2048 字符。`probeUrl` 额外放行空串（表示用内置默认页） |
| `chatUrl(url)` | `chatApi` | `builtin://deepseek` 或 http(s)，同上长度与主机约束 |
| `downloadUrl(url)` | `downloadUpdate` / `downloadUpdateFrom` | **必须 https**；主机必须是六个发布源之一；路径必须含 `/HagimeLab/GIme` 与 `/release/`；必须以 `.apk` 结尾；不允许用户信息 |
| `body(s)` | `chatApi` | ≤ 512 KB。页面单次上行按 18000 字切段（`CHAT_SEG_MAX`），实际远低于此 |
| `reply(json)` | `mcpReply` | ≤ 4 MB（整库题目回包可能较大）；`null` 仍按空串处理，与原有语义一致 |
| `biliFid(fid)` | `biliItems` | 纯数字、≤ 20 位（挡住 `1 OR 1=1` 这类拼接，也不误伤真实 id） |
| `biliBvid(bvid)` | `biliPrepare` | `BV` + 10 位字母数字，或 `av` + 数字；≤ 20 字符 |
| `biliPn(pn)` | `biliItems` | 1..100 |
| `biliPage(page)` | `biliPrepare` | 1..1000 |
| `dyId(id)` | `dyItemsAsync` / `dyPrepareAsync` | 纯数字（aweme_id / collects_id）、≤ 20 位；`"all"` 由桥方法自己放行，不进闸门 |
| `dyCursor(cursor)` | `dyCollectsAsync` / `dyItemsAsync` / `dyMixesAsync` / `dyMixItemsAsync` | ≥ 0 的 long（抖音游标是毫秒时间戳量级，不设小上限） |
| `mixId(id)` | `dyMixItemsAsync` | 纯数字、≤ 30 位（mix_id 是雪花号量级，不设小上限以免换号段误伤） |
| `lvId(id)` | `lvDelete` / `lvPrepareAsync` | `lv` + 16 位小写 hex（`LocalVideoStore` 发号形状），钉死形状免得被污染字符串拼进文件路径 |

下载源白名单与 `DownloadSources.forFile()` 生成的六个入口一一对应：

```
cdn.jsdelivr.net / fastly.jsdelivr.net / testingcf.jsdelivr.net
gcore.jsdelivr.net / github.com / raw.githubusercontent.com
```

`BridgeTest` 里有一条专门的断言：直接调 `DownloadSources.forVersion("HagimeLab/GIme", "1.1.2")` 生成真实地址，逐个过闸。这样白名单和生成规则任何一边改动，测试都会先红——避免「白名单写着 A，页面实际请求 B」这类静默脱节。

## 被拒时的行为

| 方法 | 拒绝后的表现 |
| --- | --- |
| `openUrl` | 弹 `window.toast("这个链接不是网页地址，已拦下")`，不拉起任何界面 |
| `chatApi` | 回 `window.onChatApi(id, 400, {error:{message:…}})`，页面按普通失败处理 |
| `downloadUpdate` / `downloadUpdateFrom` | 回 `window.onUpdateError("更新包地址不可信，已拒绝。可以点「打开发布页」手动下载")` |
| `mcpReply` / `dsCancel` / `fpProbe` | 静默丢弃 + 一行 `android.util.Log.w("GImeBridge", …)` |

日志统一用 tag `GImeBridge`。页面自己的 `console` 进不了 logcat（App 没装 `WebChromeClient`），所以被拒一律在原生侧留痕，现场排查时 `adb logcat -s GImeBridge` 即可。

## P0 没做什么

按方案（`P0地基具体执行方案.md:82`）明确留到后续：

- **origin 校验**：现在任何加载到 WebView 里的源都能调桥。P3 再做「按页面分组注入 + 只对 `file://` 主文档暴露桥对象」。
- **一次性令牌**：`chatApi` 的 `key` 参数仍由页面直接给。P2 起应改为原生侧持有凭据、页面只传会话 id。
- **`ReleaseManifest` 深度校验**：当前下载闸门只保证「地址形状可信」，不校验「这个 apk 是不是清单里声明的那一个」。真正的防篡改要等签名校验，属 P2。
- 其余 L1/L2 方法（`saveBank`、`pickFile`、`copyText` 等）本次**未改动**，保持原行为。

## 维护约定

新增 `@JavascriptInterface` 方法时必须同步更新本表，并在 `BridgeTest` 里补一条非法入参用例。`tools/check.cmd` 的 `js bridge guard` 段是硬门禁，不过就整体失败。

