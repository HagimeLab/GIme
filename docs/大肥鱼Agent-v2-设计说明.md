# 大肥鱼 Agent v2：把不可靠的执行者关进笼子

> 依据：`D:\desktop\harness` 的 13 条原则（其 README 与《为一个不可靠的执行者造一台机器》）。
> 本文只说 **GIme 里怎么落、为什么这样落、怎么验证**；harness 的原文在那边，不复述。

## 0. 一句话

v1 的 AgentLoop 只会算「轮次 + token + 重复调用 + 写操作批准」；v2 把它补成一套能解释自己的系统：
**终止原因成表、完成有闸门、恢复有熔断、上下文有三层投影、记忆能跨会话、审批带来源与驳回理由**，
并且每一道能力都能在出问题时单独关掉。

## 1. 现状与差距（v1 的问题，按原则编号）

| # | harness 的原则 | v1 的实际状态 | 后果 |
| --- | --- | --- | --- |
| 1 | 终止原因是一张封闭清单 | 只有 `stopped` / `ok` / `error`，stderr 里散落 `budgetStop` 字符串 | 答完、预算用满、网络断、被拦下在统计里分不开；用户也看不出「这是半成品」 |
| 2 | 完成判定不靠模型自评 | 模型说「已改好」就收口，页面只缩一句提示 | 说了没做、做了报错都算完成 |
| 3 | 每条恢复路径有计数与上限 | `badToolRetry < 2`、`toolIntentNudges < 3`、`contLeft` 各自硬编码 | 加一条新恢复就多一个隐患；没有「合计上限」，也没有「放弃之后干什么」 |
| 4/5 | 上下文分层投影、不改原件 | 只按单条 3000 字缩、历史 8 条，10 轮后每轮重发全部工具结果 | 长任务 token 爆炸；又不敢删，因为删了就丢证据 |
| 6 | 长期记忆是事实库 + 检索注入 | `MemoryStore` 只有代码算出来的画像与会话摘要 | 用户说过的「解析别写这么长」下次还得再说一遍 |
| 7 | 工具契约有中断语义与结果上限 | annotations 有 readOnly/destructive/idempotent | 没有「用户插话时听谁的」「这一条结果可能多大」 |
| 10 | 权限是带来源的决策 | HITL 只有 approve/deny 两个布尔 | 驳回之后模型不知道原因；诊断里查不出是谁放行的 |
| 12 | 能力开关 | 无 | 现场出问题只能删代码或回滚整包 |

## 2. 设计

### 2.1 终止协议（原则 1）

新增 `agent/AgentStop.java`，两张封闭清单：

- **终止原因**（互斥，一次 run 一个）：`DONE`、`BUDGET_ROUNDS`、`BUDGET_TOKENS`、`BUDGET_TOOLCALLS`、`BUDGET_TIME`、`USER_STOP`、`USER_STOP_TOOL`、`TOOL_DENIED`、`REPEAT_LOOP`、`PROTOCOL_ERROR`、`NET_FAILED`、`PENDING_USER`、`ERROR`。
- **继续原因**（可多次，只留痕）：`NEXT_ROUND`、`RETRY_NET`、`RETRY_BAD_TOOL`、`NUDGE_TOOL_INTENT`、`CONTINUE_LENGTH`、`RESUME_TOOL_CALL`、`AUDIT_BLOCKED`、`SETTLE_STREAM`。

落点：
- `AgentLoop.finishWith(status, reason)` 只接受清单内的值，不认识的归 `ERROR`（脏值不进统计）。
- `RunTrace` 增加 `metrics.byReason`：**成本按终止原因分组**，这才答得出「钱花在真干活还是反复抢救上」。
- 页面把同一张表（`AGENT_STOP_TEXT`）用在气泡底部的「这次停在：…」上，只有非 `DONE` 才出现。
- `USER_STOP` 与 `USER_STOP_TOOL` 分开：停在上游请求里与停在工具执行里，前者干净、后者可能留半截写盘。

预算也从「轮次 + token」扩到四样：轮次（模型请求数）、token、工具调用次数、墙钟。分开的理由很实在——**
加轮次、砍上下文、治绕圈、压时长是四种完全不同的处置**，混成一个「超预算」就只能瞎猜。

### 2.2 完成闸门（原则 2）

`AgentLoop.audit(payload)` 是纯确定性裁决，不问模型：

```
输入：answered（有没有正文）、changed（写工具成功落地几次）、claimed（正文里认出来的"我改过了"）、
      toolError（本轮有没有工具失败）、pendingConfirm（是不是停在卡片上）
输出：verdict = accept / continue / stop，continue 时带一段 nudge，stop 时带 stopReason
```

判据：
- 停在变更卡上 → `stop` + `PENDING_USER`（不是完成，也不是失败）。
- 没有任何回答 → 打回一次。
- 说改过、但 `changed == 0` 且没有工具报错 → 打回，提示「要么真做，要么如实说没做」。
- 工具报错又说完成 → 打回。

**只打回一次**：闸门自己也会误判，而误判的账单由用户付。第二次一律放过并留痕。

页面侧的「说改过」用一组保守正则从正文里认（问句、否定句不算：「要不要改」「还没改」不许被当成已完成），
`changed` 直接数写工具的 `toolResult(ok=true)`——两个都是可复核的证据。

### 2.3 恢复熔断（原则 3）

`AgentLoop.recover(path)` 给每条路径配 `{上限, 到顶后的去向}`：

| 路径 | 上限 | 到顶后 |
| --- | --- | --- |
| `RETRY_NET` | 6 | 先按已有内容作答，稍后再问 |
| `RETRY_BAD_TOOL` | 2 | 不再重试，提示把问题拆小 |
| `NUDGE_TOOL_INTENT` | 3 | 按已有信息作答 |
| `CONTINUE_LENGTH` | 2 | 不再续写，要求分段 |
| `RESUME_TOOL_CALL` | 2 | 重新发一次或拆小 |
| `AUDIT_BLOCKED` | 1 | 按现有结果收口，交给用户判断 |
| `SETTLE_STREAM` | 1 | 按已收到的内容收口 |

外加**合计上限 12**：单路都没触顶、但整体在反复抢救时同样收手。
计数跨轮携带，绝不因为某条续跑路径重开而清零——v1 里 `badToolRetry` 就吃过这个亏。

例外：`RESUME_TOOL_CALL`（工具调用被截断后的自动续跑）跨 run 发生，Java 的计数每次 `begin` 会清零，
所以这条仍由页面的 `chatToolResumeLeft` 管；代码里写明了原因，避免下一个人「统一」掉它。

另有一处刻意不并入：**单次网络请求的重试仍在 `chatRequestNet` 里（8 次、带退避与「等待恢复」提示）**。
那是「同一个请求还能不能再发一次」的问题，与「这次 run 还要不要抢救」是两个尺度；
合成一个计数会让一次卡顿既吃掉 run 的恢复额度、又拖着整轮重发。run 级别只在最终失败时记 `NET_FAILED`。

### 2.4 上下文三层投影（原则 4 / 5）

`app-chat.js` 的 `agentProjection(messages, st)`：只在发请求时构造一份投影，**原 `messages` 一个字节都不改**
（改历史会废掉前缀缓存，也让回放式测试全部对不上）。

从便宜到贵：
1. **剥载荷**：旧工具结果换成 `{trimmed:true, chars, head, note}`，保留「调过什么、原来多大」和开头一点线索。
2. **引用去重**：内容完全相同的工具结果只留第一条，其余指向它。
3. **折叠**：只在总量超 `AGENT_CTX_SOFT`（60000 字符 ≈ 30k token）时才动手。

永远不动的是最近 6 条与**最后一条工具结果**——那是模型正在用的工作台。
投影动过就写一条 `note(context.trim)`：按「模型可见即已记录」，这件事必须能在诊断里查到，
否则模型说「我不知道那是什么」时没人能解释。

### 2.5 长期记忆（原则 6）

新增 `agent/FactStore.java` + 第 13 个工具 `remember`：

- **只追加**：`filesDir/agent/facts.jsonl`，一行一条，从不改写。判断「哪条旧记忆过时了」是写入那一刻信息最少、
  风险最高的推理，判错一次就永久丢失；宁可新旧并存，把冲突留给检索时按时间仲裁。
- **写入是工具，不是自动提取**：什么值得记，外部规则永远猜不准（它会把「今天帮我看第 3 题」记成偏好）。
  工具描述里明确写了「只记长期有效的，一次性的任务不要记」。
- **检索**：字符二元组覆盖 × 长度惩罚 × 时间衰减（90 天半衰），命中集内**按时间倒序**——
  当两条互相矛盾的旧条目同时被捞回，时间是唯一的仲裁信号。
- **注入带三条引导语**，「一句都不能少」：这些是过去的事实、不是用户这一轮说的话、冲突以较新的为准。
  少任何一条，模型就可能把一条旧记忆当成新指令去执行。
- **入口边界**：只在每轮开头检索一次（提示在一轮内不变，反复问等于白烧钱）；注入放在可变段（固定段前缀不被它打断）。
- **可看可清**：桥方法 `factsCall("snapshot" | "clear")`，`agentCall` 也支持 `facts` / `forget`。
  （用户此前明确要求把「记忆」入口从设置里撤掉，所以**不加界面**，只留能力与桥口。）

### 2.6 审批流水线（原则 10）

- 批准是一个**事件**：`approve(signature, tool, scope, note)`，落进 `RunTrace.approvals`，带 `source=user` 与
  范围（目前只给 `turn`；`session` 级放行要用户明确要求才开，否则等于替他担后面的风险）。
- 驳回不是终点：`deny(signature, tool, reason)` 的理由会作为工具结果与下一轮的开场话**回喂模型**，
  让它换做法，而不是让用户重打一遍需求。连续拒绝计入 `consecutiveRejects`，到 3 次提示换策略。
- 弹窗把「自己写一个答案」改成 **「换个做法，写一句」**：这一格不是答案，是一条驳回理由，措辞必须区分开，
  否则用户以为自己在答题。
- 诊断里查得到「这一条是谁、以什么范围、附了什么话放行的」——`note` 就是用户随「允许」一并给的那句要求，
  它进了模型上下文却不占对话轮次，事后必须能复盘。

### 2.7 工具契约补两格（原则 7）

`ToolRegistry` 给每个工具加：

- `interrupt`: `cancel` | `block` —— 用户在我执行到一半时插话，我该听谁的。读工具可取消，改数据的一律跑完
  （半截文件比等待更糟）。这份名单与 `AgentLoop.MUTATING_TOOLS` 同源，不另写一份。
- `resultCap`: 单条结果的字符上限 —— 页面裁剪的依据，不是硬截断点。

`remember` 作为第 13 个工具**追加在 `ORDER` 末尾**：schema 是 prompt 的前缀，插进中间会让缓存全废。

### 2.8 能力开关（原则 12）

`agentFlags()` 读 `localStorage["gime.agent.flags"]`，四道能力各自可关：
`facts`（记忆）、`audit`（闸门）、`projection`（投影）、`recover`（熔断）。

- 控制台里 `agentSetFlag("audit", false)` 就能只关掉一道，看问题还在不在——**二分归因的前提是能力能单独熄火**。
- 关闭后不是「什么都不做」，而是回到 v1 的行为（例如关掉 `recover` 就走旧的固定次数），保证基线可比。

### 2.9 状态整体替换（贯穿原则 1–3）

`agentRunState()` 一次性产出这次 run 的全部跨轮状态：预算计数、终止原因、恢复计数、投影统计、落地证据。
`chatRun` 开头 `var st = agentRunState(...)` 整体换新，不再散落在七八个 `var` 上。

理由不是代码洁癖：散落赋值意味着**每条续跑路径都要记得重置所有相关字段**，漏一个就是一个能烧钱的死环。
（harness 里真踩过：一条续跑路径顺手把「重压缩已试过」的标记清掉，死环立刻重开。）

## 3. 明确不做的（以及为什么）

| 原则 | 不做的原因 |
| --- | --- |
| 9 并发执行只读工具 | 页面工具是**同步本地调用**（题库内存、localStorage），没有 IO 可重叠；`Promise.all` 只是换个写法，不会变快。真要并发，得先把工具改成异步，收益不足 |
| 8 工具按需发现 | 13 个工具的 schema 合计约 7k 字符，仍在缓存前缀里；懒加载省下的 token 抵不过一次「模型不知道有这个工具」的返工 |
| 11 预取上下文 | 记忆检索与方案进度都是毫秒级本地读，预取的收益小于代码复杂度 |
| 6 记忆自动提取 | 见 2.5：入口故意只留工具 |
| 会话级审批 | 风险边界是这一轮；跨轮放行要用户明确要求，默认不给 |

## 4. 改动清单

**Java**
- 新增 `agent/AgentStop.java`（终止/继续原因表 + 人话 + 分类）。
- 新增 `agent/FactStore.java`（只追加事实库 + 二元组检索 + 时间仲裁）。
- `agent/AgentLoop.java`：四维预算、`audit` / `recover` / `approvals` / `note` / `remember` / `recall` / `facts` / `forget` 等 op；`finishWith(status, reason)`。
- `agent/RunTrace.java`：`note` / `audit` / `recover` / `approval` 四类事件，`metrics.byReason`、`avgToolCalls`。
- `agent/ToolRegistry.java`：第 13 个工具 `remember`；`interrupt` / `resultCap` 注解。
- `MainActivity.java`：初始化 `FactStore` 并注入 `AgentLoop`；新增桥方法 `factsCall(op)`。

**页面**
- `app-chat.js`：`agentRunState` 整体替换、`agentProjection`、`agentRecover`、`agentAuditLocal`、`agentFlags`、
  `remember` 工具执行、记忆注入、HITL 驳回理由与范围、气泡底部「这次停在」。

**回归**
- `tools/AgentLoopTest.java`：+4 组剧本（工具次数预算 / 审批来源与反馈 / 完成闸门 / 恢复熔断 / 记忆桥）。
- `tools/FactStoreTest.java`：新增 14 项（去重、上限、检索、时间仲裁、坏行、清空）。
- `tools/ToolRegistryTest.java`：13 个工具 + 中断语义 + 结果上限。
- `tools/check.mjs` 新增 `[42]` 段 25 项行为断言（不是源码正则）：停因上屏、闸门打回一次、投影不改原件、
  熔断到顶、记忆注入位置、`remember` 失败不阻断。

## 5. 验收

```text
node tools\check.mjs        → 全部通过：1371 项
tools\check.cmd             → Java 套件全绿（AgentLoop 60 / FactStore 14 / ToolRegistry 124 / RunTrace / MCP …）
```

现场可复核的三件事：
1. 长任务收口时，回答底部出现「这次停在：轮次预算用完」，而不是一条看起来完整的答案。
2. 让它改解析但没真落地时，它会被打回一次并如实说「没改成」。
3. 「我的 → 导出诊断包」里，每次 run 能读到 `stopReason` / `stopText` / `approvals[]` / `recoveries[]` / `notes[]`。

真机（M600 Pro / Android 11）实测补充，两条在本机才暴露、已修：
- **用户按停算 `stopped` 不算 `error`**。原先页面收口时一律报 `status=error`，
  于是诊断包里 `runs=4 / completed=3 / stopped=0`、多出来一条不明不白的失败账。
  现在 `USER_STOP` / `USER_STOP_TOOL` 报 `status=stopped`，`metrics.stopped` 与 `byReason` 对得上。
- **按停也要说清为什么停**。原先只留一句「已停止这次回答。」，与 trace 里的
  `stopText="你点了停止"` 不是同一句口径；现在统一成「这次停在：你点了停止 / 停在工具执行里（半成品未落盘）」。
- **打断不许把已经出现过的东西删掉**。工具调用轮里那条临时流式气泡本来会被 `chatDrop` 丢掉，
  思考与工具步只活在 `chatWork.rounds` 里；用户一按停止，气泡进 catch 又被当成「空的」删一次，
  屏幕上就只剩一句停因。现在 `chatStop` / 收起面板 / 切后台**先冻结再收手**：
  - `chatFreezeLive()`：有流式气泡就把它铺到全量并补 `loopTrace`；气泡已在工具轮被丢掉的，
    用 `rounds` 重建一条只带过程的回答（`_frozenStandin`）。
  - 正文一个字都还没出来时，`traceOpen` / `thinkOpen` 直接摊开——过程就是这一轮的全部内容，
    折起来在用户眼里等于空的；同时**不画**空的「回答」抬头。
  - 内层 catch 见到 `frozenAt` 就原样留着，不再按「空就丢」删第二遍。
  - `rounds.length` 不能当「有内容」：每轮一开头就 push 了一条空记录，模型还没吐字时它也是 1，
    按长度判断会留下一个只有「回答」两个字的空壳。
- **收起对话面板 = 结束这一轮**（`chatOnExit`）。面板关着继续跑既看不见也烧 token；
  若以后要「关着也在后台跑」，改成只冻结落盘、不停轮。


## 6. 已知风险

- **闸门的正则认领**会有误判（把一句「已经改好的样子是……」当成完成宣告）。代价是白打回一次，
  上限为 1 次，且用户会看到原因；反过来（放过）的代价是用户相信一个没落地的结论，所以宁可误报。
- **二元组检索**对同义改写不敏感（「解析短点」搜不到「不要写太长」）。这是刻意的取舍：可复现、零依赖；
  如果实测漏得厉害，再考虑接本地 embedding，而不是现在猜。
- **投影阈值 60000 字符**是估值（约 30k token）。真机抓到上下文仍超时，先调这个数，
  不要先去改折叠规则。
