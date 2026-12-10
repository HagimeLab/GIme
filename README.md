# GIme

> 当知识没有壁垒

GIme 是一款面向 Android 的本地化刷题与辅助学习应用，采用 **Android 原生容器 + WebView 前端**的混合架构，集成题库练习、多格式导入、AI 答疑助手（大肥鱼）、学习计划与提醒、视频字幕识别以及本地 MCP 服务，题库与学习记录均保存在设备端。

---

## 核心功能

### 多种刷题与模拟考试模式
- **顺序练习**：按题库顺序逐题作答，自动保存退出位置，支持从「最近练习」或「继续刷」无缝续刷。
- **随机刷题**：从指定题库中随机抽题，强化薄弱知识点。
- **背题模式**：直接浏览题目、选项、答案与解析，适合快速过题复习。
- **错题本与收藏夹**：自动汇总错题并支持手动标记与批量管理；重点题目可加入收藏单独练习。
- **灵活组卷与模拟考**：支持多题库组合出题，可按总题数或分题型（单选、多选、判断）设定题量与考试时长，配合答题卡实时查看作答进度并在交卷后统一判分。
- **交互与外观**：支持左右滑动切题、折叠/自动展开解析、深色/浅色双主题切换、字号调节及震动/动画反馈。

### 题库管理与多格式导入
- 支持导入 **PDF（需含文字层，扫描件会提示）、DOCX、TXT、Markdown（MD）** 文件。
- 支持通过 Android 系统文件选择器导入，或从其他应用直接分享/打开文件到 GIme。
- 自动识别常见题干、选项、答案与解析格式（排版规范与示例见 `docs/导入指南.md`，也可在 App 内「导入题库」面板查看下载样例）。
- 支持左滑题库卡片重命名或删除，首页「今日待刷」同样支持左滑移除。

### 大肥鱼 AI 答疑助手
在答题页可随时唤出「大肥鱼」进行上下文对话，它会自动读取当前题目与所属题库作答，并支持将生成的解析或参考答案直接写回本地题库。

- **两种接入方式**（在「我的 → 大肥鱼」顶部切换，配置与会话彼此隔离）：
  - **手机号直连（推荐）**：通过手机号登录一次 DeepSeek 网页版后即可在 App 内直连使用，无需配置 API Key 或电脑中转（详见 `docs/大肥鱼直连DeepSeek.md`）。
  - **外部 API**：支持填入任意 OpenAI 兼容协议的接口地址与 Key。
- **会话与展示**：回答正文支持 Markdown 渲染（标题、列表、代码块、引用、链接），思考过程以纯文本展示；直连模式下会话创建、切换与删除与网页版保持同步。
- **图文讲解**：需要横向对比、趋势、流程或点选时，回答会在正文原位内嵌 OpenUI 组件；纯文字讲得清的不开组件。

### 学习计划与 Agent 能力
- 内置学习计划管理与定时提醒机制（`PlanStore`、`Reminder`），结合本地记忆存储（`MemoryStore`）与任务执行循环（`AgentLoop`），辅助规划与跟踪日常复习节奏。
- Agent 护栏（v2）：轮次 / token / 工具次数 / 耗时四维预算，重放熔断，写操作先预览再执行；终止原因是一张封闭清单（`AgentStop`），每次运行在诊断包里能查到「为什么停、谁放行的、哪些恢复被触发」。
- 长期事实（`FactStore` + `remember` 工具）：用户说过的长期口径跨会话生效；上下文超预算时按「剥载荷 → 去重 → 折叠」做投影，只改发给模型的那一份，不动历史原件。设计与取舍见 `docs/大肥鱼Agent-v2-设计说明.md`。

### 视频学习与离线字幕（ASR）
- 支持本地视频、Bilibili 与抖音视频流接入及登录态管理。
- **实时字幕**由 `sherpa-onnx` 流式识别负责，边播边出字。
- **离线整轨转写与字幕任务**走自研 `X-ASR` 推理框架（`HagimeLab/xasr-onnx-rs`，JNI `libxasr_jni.so`）：模型按 `release/latest.json` 清单分卷下载、校验 SHA256 后自动安装，全部在设备端后台完成，不依赖云端转写。

### 本地 MCP 接口
应用内置仅监听 `127.0.0.1:8765/mcp` 的 MCP 服务（Streamable HTTP，JSON-RPC 2.0），随应用启动并受口令保护（口令可在启动日志 `adb logcat -s GImeMCP` 中查看）。外部 Agent 可通过该接口直接读写本机题库：
- 列出题库、导入题库、提取单题/多题与选项
- 写入或修改题目解析、修正客观题正确答案
- 接口与 App 内部共用同一套解析与写入逻辑（不提供删除题库工具），详细协议见 `docs/MCP接口.md`。

---

## 技术栈与架构

- **原生容器**：Android（Java 17 / Kotlin），`minSdk 24`，`targetSdk 36`，Android Gradle Plugin `9.4.1`
- **前端界面**：HTML / CSS / 原生 JavaScript（WebView 承载 + JS Bridge 通信）
- **网络与协议**：Chromium Cronet（`cronet-bundled`）用于 TLS/HTTP2 指纹与直连请求；内置 OpenAI 流式协议适配与 DeepSeek 私有协议/PoW 实现
- **文档与媒体处理**：`pdfbox-android`（PDF 文本提取）
- **本地语音识别**：`sherpa-onnx`（实时流式）+ `X-ASR`（离线整轨，`libxasr_jni.so`）

### 源码结构概览

```text
GIme/
├── app/
│   ├── libs/                           # 本地 AAR 依赖（含 sherpa-onnx-2.0.1.aar）
│   ├── src/main/
│   │   ├── assets/                     # WebView 前端页面、样式、模块化 JS 与内置题库
│   │   │   ├── index.html / style.css
│   │   │   ├── app-core.js             # 核心应用与状态管理
│   │   │   ├── app-interactions.js     # 刷题与页面交互逻辑
│   │   │   ├── app-chat.js             # 大肥鱼对话界面逻辑
│   │   │   ├── app-plan.js             # 学习计划前端逻辑
│   │   │   ├── app-local.js / app-bili.js / app-douyin.js  # 本地/B站/抖音视频模块
│   │   │   ├── asr-worklet.js          # 音频处理与 ASR 前端协作
│   │   │   └── bank.js / bank-parse.js # 内置题库与题库解析器
│   │   ├── java/com/fan/shuatiku/
│   │   │   ├── MainActivity.java       # 主容器、文件选择/接收与 JS Bridge
│   │   │   ├── BankStore.java / SecurePrefs.java  # 本地题库与安全存储
│   │   │   ├── TextExtract.java / PdfText.java / PdfTidy.java  # 文本与 PDF 提取整理
│   │   │   ├── DeepSeek*.java / OpenAiStream.java # 大肥鱼直连与 OpenAI 协议层
│   │   │   ├── CronetNet.java / HttpNet.java      # 网络栈与风控防护
│   │   │   ├── McpServer.java / McpIdem.java      # 本地 MCP 服务
│   │   │   ├── Bili*.java / Douyin*.java / LocalVideoStore.java  # 视频源管理
│   │   │   ├── AsrEngine.java / XasrNative.java / SubsJobService.java  # 离线 ASR 与字幕任务
│   │   │   ├── Updater.java / ReleaseManifest.java / Ver.java    # 版本检查与更新
│   │   │   └── agent/                  # AgentLoop、PlanStore、MemoryStore、Reminder 等
│   │   └── jniLibs/arm64-v8a/          # 原生 SO 库（含 libxasr_jni.so）
│   └── build.gradle.kts
├── docs/                               # 导入指南、直连文档、MCP 接口说明及版本发布记录
├── tools/                              # 回归检查、源码打包与发布校验脚本
├── build.cmd                           # Windows 一键编译 Debug / Release APK
└── settings.gradle.kts
```

---

## 构建与检查

- `build.cmd`：编译 Debug 与 Release APK。本机的 JDK / SDK 路径写在 `build.local.cmd`（不入库），换机器时新建这个文件即可。
- `tools\check.cmd`：回归检查，含页面逻辑、金标用例、版本比较、题库安全替换/崩溃恢复、各 Java 套件。
- `tools\make-source-zip.ps1`：生成源码交付包，并校验其中不含签名材料、本机配置、构建产物或口令。
- `tools\verify-release.ps1`：发布后核对 Release 附件与本地发布件逐字节一致。

## 数据与隐私

核心刷题功能以本地数据为基础，内置题库与个人练习记录保存在设备端；题库导入只在用户主动选择或分享文件时触发。卸载应用或清除应用数据会移除本机题库与学习记录，重要的自定义题库建议保留原始文件。
