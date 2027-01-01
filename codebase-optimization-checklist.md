# WeKit / XiaoFeng 代码库优化清单

> 基线：提交 `071dde8`（`perf: 冷启动开关偏好批量读取, 归拢刷新丢弃非成员会话, 移除未使用的 miuix-shader 依赖`）
> 规模：`app/src/main` 下 820 个 Kotlin 文件，约 19.35 万行；另有 Rust 组件 `xfeng-native`（约 4.3k 行）、`xfeng-zygisk/native`（约 4.4k 行）与 `xtask`。
> 本文前半部分为执行前的审计与方案快照；下方「执行结果与验收记录」记录已落地的代码改动、行为变化与明确不做项（均保留在工作区，未执行 `git commit`/`push`）。

---

## 〇、执行结果与验收记录（已实施）

> 所有改动均在工作区未提交；未触碰 `.uploads/`、`local.properties` 等敏感/本地文件。下文各小节中的“当前未初始化/待拍板”描述均为动手前快照。

### 1. 批次完成对照表

| 原批次 / 项 | 状态 | 落地结果摘要 |
|---|---|---|
| 第 1 批：P0-A | ✅ 完成 | 删除 `.ref-duck/`（3445 个跟踪文件、43MB）并加 `/.ref-duck/` 入 `.gitignore`；删除零引用的 `icons/xfeng.png`（1.4MB）与 `icons/xfeng-modified.svg`（1.9MB，已确认 CI/workflow/README/脚本零引用）；清理 `SuperConversationPinning`、`WeConversationApi`、`WeSettingsInjector` 的整段注释死代码；修正 `KvStore.kt` 过时注释；`AtReply` 不可达 `ReplyTrigger.AT` 分支随回复协调器重构消除。同步修正 `docs/getting-started.md` 版本表为国内版 8.0.78(3180)。 |
| 第 2 批：P0-B | ✅ 完成（logcat 策略有取舍） | `WeLogger` 在 `recordFileLog` 入口先过 `shouldPersistToFile(level)`，策略拒绝时不分配 `WriteTask.Record`/`LocalDateTime`；`logWriteDisabledMarker` 的 `File` 路径缓存（不再每秒 `createDirsSafe`）；`enqueue` 不再重复查策略。**logcat 保持原样输出**（文案明确写了“普通信息仍输出到 logcat 仅不落盘”，避免改坏用户对开关的预期）。`WeDatabaseListenerApi` 的 appmsg 日志改为仅 `Preferences.verboseLog` 时打 `WeLogger.d` 且去掉 `talker` wxid；`quote insert seen` / `quote ignored` / `quote msg ... title=...` 三处日志删除。 |
| 第 3 批：P0-C + P0-D | ✅ 完成 | 见下方第 2 节「行为变化汇总」与第 3 节「关键实现说明」。 |
| 第 4 批：P1-A + P2-C | ✅ 完成 | `AutoCommentMoments` 主键/状态/防抖落盘/锁边界/重试重构；`MomentActionRateLimiter` 三者共享。详见第 2、3 节。 |
| 第 5 批：P1-B | ✅ 主体完成（两处按保守范围收窄） | insert/update/delete 按表分桶 + 全部 32 个调用点迁移为类型化接口（脚本交叉核对订阅表与回调内表字面量/常量一致）。按原方案 P1-B 末尾保守决策：**query 不做表过滤**（仅保留链式顺序与单监听器异常隔离）；`MessageInsertEvent` 不改 `IInsertListener` 全局接口签名，不可变字段快照在 `ReplyInsertCoordinator.MessageInsertSnapshot` 内一次解析复用。 |
| 第 6 批：P1-C | ✅ 完成（第 3 小项前提证伪后改法） | `ReplyDelivery`（QUOTE/NAME 延迟+wakelock+概率发送）与 `BoundedDedupSet`（FIFO）抽出；`BaseFeature.migrateLegacyPreferences()` 下沉 `FeaturesLoader` 迁移硬编码。**`ConsecutiveMessageTracker` 不做**，见第 4 节非目标清单。 |
| 第 7 批：P2-A / P2-B / P2-D | ✅ 完成（`WeMomentsApi`/`FloatingChatHeader` 整文件拆分不做） | `ConversationGrouping.migrateTabStyle` 收 private 走迁移钩子；`ConversationGrouping` 未读监听只订阅 `rcontact`；`ConversationAggregation` 3155→2387 行并拆出 5 个 `ConversationAggregation*.kt`（SQL/Intent/Members/Store/Summary），全部 `dexMethod` 委托、`technicalId`、SQL 字面量、`rewriteContainerSql` 逻辑与 `suppressQueryRewrite` 原样保留，无 `internal`；`ReorderDraftState` 抽给贴纸/语音面板共用；`Themes` 去 `versionCode < 2980`（改 `BaseSettingPrefUI` 的 `toClassOrNull()` 结构检查）；`HomeSidePanel` 与 `WeMomentsApi` 两处业务反射改 `reflekt`；`RedirectHostLogs` 把 `runCatching` 缩小到只包住 `String.format`（格式串异常静默跳过，不刷 `executeHookAction` 报错）。 |

### 2. 用户可感知的行为变化（真机验收重点）

1. **入库严格单次分发，与「钩子收敛」开关无关**：原先关闭防护检测时，经 `compat.SQLiteDatabase` 转发的插入会回调两次监听器；现在 insert/update/delete 都只回调一次。因此依赖“重复回调碰巧触发第二次”的怪癖不再存在，各功能原有的幂等去重继续保留作兜底。
2. **「钩子收敛」开关彻底移除**：设置 UI 行、`ProtectionGuard` 首次开启播种写入、`Preferences.protectionHookConvergence` 及三语字符串均已删除（数据库里旧的 `protection_hook_convergence` 键无害残留、不再读取）。
3. **logcat 默认更干净、不含正文/wxid**：`MessageInsert` 的 talker 字段与引用回复的 `quote msg`（含多个 wxid + 标题片段）、未开启开关时的 `quote insert seen` 日志不再出现；`verboseLog`（详细日志）开启时才打精简的 appmsg insert 摘要与 DB 参数/堆栈。标准级别 logcat 输出本身未关。
4. **关闭「艾特回复」不再误伤「引用/昵称回复」**：原实现三者共用 `AtReply.scope` 与 `AtReply.dedupKeys`，`AtReply.onDisable` 会取消并清空在途引用/昵称回复任务。现在协调器按 `ReplyTrigger` 集合引用计数管理监听，只有最后一个持有者释放才注销底层监听并取消协调器作用域；AT 自己的批次队列独立取消。
5. **朋友圈自动评论**：
   - 瞬时失败允许冷却补评，但**只允许帖子发布 ≤ 30 分钟**（`MAX_RETRY_AGE_MS`）内重试（冷却 `RETRY_INTERVAL_MS` = 30s），超过 30 分钟直接记为已处理，防止断网恢复后把几天前的帖子批量翻出来补评。
   - 区分失败类型：AI 没出文本、或 `!sent && error == null`（`WeMomentsApi.comment` 前置校验拒绝，未进宿主发送方法）且复查 `hasOwnComment` 确认没发出时，回滚预记账并进入冷却；`!sent && error != null`（宿主发送过程抛异常，可能已发出）保守保留已处理标记与 AI 文本，绝不冒险重发。
   - 去重权威仍是微信 `SnsComment` 表的 `hasOwnComment(snsId)`；内存 `handled` 上限 5000（按时间淘汰最旧，不再与磁盘旧集合无限并集膨胀），AI 记录上限 200（整条 `AiCommentRecord` 淘汰，不再产生孤儿 map 键）。落盘改为 2s 防抖合并写一行 JSON（新 key `moments_auto_comment_records_v1`），首次启动自动迁移旧 6 个 key；正常 `onDisable`/`clearAiCaches` 会同步 flush。进程被瞬间强杀最多丢最后 ≤2s 未落盘的内存记录，由 `hasOwnComment` 兜底防重。
   - 慢 AI 生成在限速锁外执行（受 `inFlight` 原子占位保护，同帖跨入口只跑一份）；`AutoLike`/`AutoRepost`/`AutoComment` 共用 `MomentActionRateLimiter`，仅在 `result.sent == true` 时推进 `lastActionSentAt`，Repost 的已转发记账仍在锁释放前完成。

### 3. 底层去重为什么用「ThreadLocal 重入深度」而不是时间窗/哈希

`WeDatabaseListenerApi` 同时挂 `database.SQLiteDatabase` 与 `compat.SQLiteDatabase` 的同名方法：
- `hookBefore` 递增 `ThreadLocal` 深度，`hookAfter` 递减（外层框架 `executeHookAction` 已用 `runCatching` 兜住回调体异常，桥接层保证已执行 before 的回调都会执行 after）。
- **insert 在最外层 `hookAfter`（深度归零）分发**：保持原实现的“行已落库后再回调”语义，监听器里查库能读到刚插入的行。
- **update / delete 在最外层 `hookBefore`（深度为 1）分发**：保持原实现的写前回调时机（监听器修改 `ContentValues` 仍然对本次 SQL 生效）。
- 不依赖 `identityHashCode`、时间窗或全局单槽变量：多线程写库互不干扰，同一线程连续复用同一个 `ContentValues` 实例也不会误吞第二次真实操作；直接调 `database`（无 compat 包装）时深度同样 `0→1→0` 只分发一次。

### 4. 明确不做的项及源码证据（非漏做）

1. **全量 Rust 重写**：见原「四、明确不建议做的事」第 1 条，95% 以上是 ART hook/反射/Compose UI，强行 Rust 化只增加 JNI 维护成本。
2. **`ConsecutiveMessageTracker`（清单 P1-C 第 3 项）——审计前提证伪**：
   - 逐个读源码核实：`RepeatMessages.kt`（121 行）是无状态的菜单手动转发/发送辅助类；`FollowRepeat.kt` 只按 `群ID|群友wxid` 指定名单跟发，没有连续消息队列；`AutoSolitaire.kt` 只匹配接龙 appmsg XML 并延迟跟接，只有 `handled` 去重集；**只有 `AutoRepeat.kt` 有 `ConversationState(lastToken, lastSender, count, ...)` 一套连续计数**。四套状态机并不存在，硬抽只会制造空壳接口。
   - 已做真正重复的部分：三处手写的 `LinkedHashSet`/`LinkedHashMap` 去重池统一换成线程安全 FIFO 的 `BoundedDedupSet`（顺带修掉 `AutoSolitaire` 里 `accessOrder=true` 但 `containsKey` 不刷新访问序的语义混乱）。
3. **`WeMomentsApi` 门面整体拆成多文件转发、`FloatingChatHeader` 拆成 3~4 个文件（清单 P2-B）——纯搬行数、无干净边界**：
   - `WeMomentsApi` 是 3000+ 行单例门面，内部方法/私有工具大量交叉直调；机械切成几个实现文件再把几百个方法改成纯转发，对运行时零收益，却给日常功能开发带来大面积合并冲突，且与「提取后应内聚职责」的拆分目标不符。已完成其中真正有价值的规范治理（`:1756` 裸 `getDeclaredMethod` 改 `reflekt`）。
   - `FloatingChatHeader`（3411 行）状态与 Compose 生命周期/手势悬浮窗深度耦合，没有能独立成 `State` holder 的纯状态块，强拆只是到处传 lambda/引用。未做，避免无收益的行为风险。
4. **31 处 loader / AOSP / 工具封装层裸反射、真机 hook 与 Compose UI 桌面单测**：严格按 `AGENTS.md` 测试与反射规则保留不动。`app/src/main` 新增/修改代码零 `internal`、零 `Path.of`/`Files.writeString`、零把 delegate 移出功能类。

---

## 一、执行前提与硬约束

### 1. 构建与验证环境
- **当前本地仓库不能直接完整构建**：
  - 7 个 Git 子模块全部未初始化（`libs/common/bsh`、`libs/common/reflekt`、`libs/common/lsparanoid`、`libs/common/scripta`、`third_party/lsplant`、`third_party/proot-static`、`third_party/xz-embedded`）。动手编译验证前必须先执行 `git submodule update --init --recursive`。
  - 本地是 depth=1 浅克隆，只能看当前快照；如需追溯某段烂代码是谁引入的，需先 `git fetch --deepen=200`（或加深到分叉点 `aa3a0dbb`）。
  - 需要 JDK 21、Android NDK、Rust toolchain；每次构建必须走 `./x build`（或 `./x build --native-only` 后再跑 Gradle），**禁止直接 `./gradlew assemble` 打包陈旧的 `libxfeng_native.so`**。
- **目标宿主版本以代码为准**：当前分支 `app/src/main/assets/feature_points/` 只有 `8.0.78-3180-domestic.json`。`docs/getting-started.md` 中“支持 8.0.69~8.0.76”是未同步的旧文档，不应作为验收依据。真机验收环境统一为：**国内版微信 8.0.78（versionCode 3180）、arm64-v8a**。
- **桌面 JVM 测试边界（遵循 `AGENTS.md`）**：
  - 不为 host hook、反射胶水、Compose UI、微信运行时行为写单测，不为了可测性硬拆接口/DI。
  - 抽出的**纯逻辑纯函数**（如不依赖宿主类的 SQL 改写字符串函数、冷却/去重窗口计算、文本规范化）若符合“核心逻辑在 XiaoFeng 内、低耦合微信、不依赖宿主类”的条件，可补充轻量纯 JVM 测试；简单映射和布尔判断不写测试。

### 2. 必须遵守的仓库规则（重构中不能越改越违例）
- `hookBefore` / `hookAfter` **不得**包 `try-catch` / `runCatching`（先确认外层 `HookUtils` / 框架回调是否有统一异常保护，再按规范移除）。
- 不用 `versionCode` / `versionName` 做宿主分支，改为按解析到的类/方法签名或 `isPlaceholder` 做结构判断。
- delegate 名称（`dexMethod()` 等属性名）与 `feature_points` 表 key 强绑定；`FeaturesLoader.loadDescriptors` 只收集各 `Feature` 自身的 `dexDelegates`。**拆分时不能把 delegate 搬到不被扫描的普通 helper 里而丢失 `dexDelegates` 归属**，helper 应接收 `Method`/`Field` 实例或由 feature 转发。
- `onDisable` 不回滚宿主 UI 修改是项目明确的设计约定，**不作为 bug 修复**。
- `app/src/main` 不用 `internal` 修饰符；不用 `Path.of` / `Files.writeString`；业务层反射优先用 `reflekt`。
- 隐私：不提交任何真实 `wxid_...`、`...@chatroom`、`.uploads/`、日志或备份 JSON。

---

## 二、优先级总览

| 阶段 | 主题 | 类型 | 预期收益 | 改动风险 | 是否改变外部行为 |
|---|---|---|---|---|---|
| P0-A | 清除误入的 `.ref-duck`（43MB）、死资源与死代码 | 仓库卫生 | 仓库体积减少 44MB+，减少 `git grep`/IDE 索引噪音和误提交风险 | 极低 | 否 |
| P0-B | `WeLogger` 热路径分配/落盘策略开销与诊断日志收敛 | 性能 + 隐私 | 关闭日志时不再每条日志分配对象/取时间戳；去掉消息 wxid/正文片段日志刷屏 | 低 | **轻微**（logcat 噪音减少） |
| P0-C | 修复 `insert` 双分发与失效的 50ms 单槽去重，拆除「钩子收敛」耦合 | 正确性 + 性能 | 消除底层一次插入多次回调，减少上层各写 dedup 补丁的需求 | 中 | **是**（重复回调消失） |
| P0-D | 合并 `AtReply` / `QuoteReply` / `NameReply` 三次入库分发为一次解析 | 性能 + 结构 | 同一条群消息不再被重复解析 3 次；消除关闭开关仍打引用日志的问题 | 低~中 | **轻微**（异常路径日志减少） |
| P1-A | 朋友圈自动评论去重状态与锁重构（`AutoCommentMoments`） | 修 bug + 结构 | 根治多入口/多 key/淘汰漂移导致的漏去重；去掉全局锁内跑 LLM 网络请求 | 中~高 | **是**（瞬时失败可冷却重试） |
| P1-B | 入库事件预处理一次 + 按表/类型订阅过滤，收敛 SQL 查询监听开销 | 性能 | 32 个入库监听注册点不再各解析一遍 `ContentValues`；无关心 SQL 不再全量回调 | 中 | 否（需严格对齐语义） |
| P1-C | `AtReply` 已有的 `handleInsertFor` 逻辑与 AI 回复执行公共层抽取 | 结构 | 收敛冷却、WakeLock、概率、引用/直发分支、去重键格式 | 中 | 否（纯抽取） |
| P2-A | `ConversationAggregation`（3155 行）按职责拆分，迁移逻辑移出 `FeaturesLoader` | 可维护性 | 归拢 SQL 改写/成员缓存/刷新调度/跳转拦截解耦，修白屏类问题不再牵一发动全身 | 中 | 否（纯结构拆分） |
| P2-B | 面板 UI / 聊天悬浮栏 / `WeMomentsApi` 大文件拆分与重复状态逻辑提取 | 可维护性 | 拆分 3000 行级文件；提取面板 reorder/save 公共状态逻辑 | 低~中 | 否 |
| P2-C | 自动点赞 / 自动转发 / 自动评论的公共调度骨架去重 | 可维护性 | 三处近乎复制的 `AutomationScope`/`sendWithDelay` 收敛为一处 | 低~中 | 否 |
| P2-D | 清理 AGENTS 硬规则违例（版本判断、业务层裸反射、hook 内 try-catch） | 规范治理 | 消除宿主升级时的隐性不兼容和吞异常隐患 | 中（需逐项核实） | 视具体项而定 |

---

## 三、各阶段详细清单（含源码证据与改法）

### P0-A：仓库卫生与纯死代码清理（零行为风险）

#### A1. 删除误入仓库的第三方完整项目 `.ref-duck/`
- **证据**：
  - `.ref-duck/Duck-Detector-Refactoring-nightly-2026-12-30-2c38fc8b/` 是另一个完整的 Android 项目（含它自己的 `.github/workflows`、`AGENTS.md`、`CODING_STANDARDS.md`、字体、图片、评测脚本）。
  - 共 **3445 个被 Git 跟踪的文件，磁盘占用 43MB**。历史中被多条 `feat: update workspace` 提交带进仓库。
  - 全仓检索 `.ref-duck`（排除目录自身与 `.git`），引用数为 **0**，Gradle、`buildSrc`、`xtask`、CI 均不引用它。
- **改法**：
  - `git rm -r --cached .ref-duck` 或直接删除该目录（执行时统一用 git 移除跟踪）。
  - `.gitignore` 增加 `/.ref-duck/`（以及根目录临时参考源码目录约定，防止再次 `git add .` 误提交）。
- **注意**：这只是从历史快照移除当前跟踪；因为仓库历史里已经含它，若想彻底缩减远端 `.git` 体积需要重写历史（成本大、影响协作者，**不建议为此重写远端历史**，从当前提交移除即可）。
- **行为变化**：无。

#### A2. 清理无引用资源与大段注释死代码
- **证据**：
  - `icons/xfeng.png`：**1.4MB**，全仓源码/脚本构建配置 0 引用（对比：`eruda.js` 492KB、`funbox_sticker_catalog_snapshot.json` 372KB 均在用，保留）。`icons/xfeng-modified.svg`（1.9MB）需先查 CI/发布脚本是否用于替换图标再决定去留。
  - `features/items/chat/SuperConversationPinning.kt`：共 279 行，其中 **71 行是注释**（含 `:105-116` 整段注释掉的 `onQuery`）。
  - `features/api/core/WeConversationApi.kt:300-364`：65 行连续注释代码块。
  - `features/api/ui/WeSettingsInjector.kt:61-93`：33 行连续注释代码块。
  - `features/items/chat/ai/AtReply.kt:338-357`：`:338-341` 在 `trigger == ReplyTrigger.AT` 时已 `return`，但下面 `:343-357` 的 `when` 里仍写了不可达的 `ReplyTrigger.AT -> ...` 分支。
  - `data/KvStore.kt:133` 注释声称 `getBoolOrDef` 逐行查 SQLite，实际 `read()` 已有 TTL 内存缓存（见 `KvStore.kt:432-453`），过时注释误导后人重复造批量读取轮子。
- **改法**：删除死资源、已注释的旧实现代码（Git 历史可找回）与不可达分支，修正过时注释。
- **行为变化**：无。

---

### P0-B：`WeLogger` 热路径开销与诊断日志收敛（性能 + 隐私）

#### B1. `WeLogger` 先分配/打 logcat 后才判断策略开关
- **位置**：`app/src/main/java/com/xiao/feng/utils/WeLogger.kt:423-446`、`:252-282`。
- **源码证据**：
  1. `fun d(tag, msg)` 等方法**无条件**执行 `Log.d(TAG, "$tag: $msg")`，然后调用 `enqueue(WriteTask.Record(..., LocalDateTime.now()))`。
  2. `enqueue()`（`:220-228` 一带）内部**第一行才检查** `policy.persist`。也就是说即使运行日志完全关闭，每一次 `WeLogger.i/d` 仍然会：拼接字符串 → 分配 `WriteTask.Record` → 分配 `LocalDateTime.now()` → 写一次 logcat。
  3. `currentLogPolicy()` 每 1 秒 TTL 过期重算时，会触发 `logWriteDisabledMarker` getter（`:278-282`），该 getter 每次都执行 `(KnownPaths.moduleRoot / "logs").createDirsSafe()`（文件系统 `mkdirs` 系统调用）再拼 `.resolve(".run_log_disabled")`。而 `WeLogger` 会在数据库 hook 线程等业务线程上被调用，等于每秒在这些线程上插一次磁盘目录检查。
  4. `setLogReductionEnabled` 注释（`:307`）写明：“只保留 W/E/A，其余记录仍然进 logcat 但不落文件”——「日志降噪」并不减少 logcat 输出。
- **改法**：
  - 把 `logsDir` 的解析与 `createDirsSafe()` 挪到初始化/`syncLogWritePolicy()` 中一次性完成并缓存；每秒重算时只对缓存好的 `File` 调用 `.exists()`（一次 `stat`），不在热路径做 `mkdirs`。
  - `i/d/v` 增加快速门控：日志级别低于当前策略、或文件不持久化且无 logcat 需求时直接 return，**不构造 `Record` 和 `LocalDateTime`**。
  - 热路径高频日志提供惰性消息重载（如 `inline fun dIfVerbose(tag: String, block: () -> String)`）或先判 `Preferences.verboseLog` 再拼字符串，避免“日志函数内部能关、但参数里的字符串模板已经拼完了”的浪费。
  - 「日志降噪」开启时同步把 I/D/V 的 logcat 也降噪（或单独说明语义）；保留 E/W/A 正常输出。

#### B2. 去掉入库/回复热路径里无条件的 wxid 与正文日志
- **位置**：
  - `features/api/core/WeDatabaseListenerApi.kt:205-215`：每条 `table == "message"` 且 `type == 49` 或含 `<refermsg` 的插入都会执行 `WeLogger.i("MessageInsert", "appmsg ... talker=${...} ...")`。只有「钩子收敛」开启时才受 `Preferences.verboseLog` 约束。
  - `features/items/chat/ai/AtReply.kt:238-245`：`WeLogger.d("quote insert seen ... talker=...")` 位于 `triggerEnabled(trigger)`（`:246`）**之前**。
  - `AtReply.kt:316-320`：只要触发了引用分支，就在判断 `chatusr != self && fromusr != self`（`:322`，即“别人引用别人、与我无关”）**之前**打印 `WeLogger.i("quote msg talker=$talker sender=$sender self=$self chatusr=$chatusr fromusr=$fromusr title=${title.take(40)}")`——把多个真实 wxid 和消息标题片段写进 logcat 和日志文件。
- **改法**：
  - `WeDatabaseListenerApi` 的 `MessageInsert` 日志改为**仅在 `Preferences.verboseLog` 开启时输出**，与「钩子收敛」开关解耦；热路径默认零字符串拼接。
  - `AtReply` 的两处引用诊断日志移到开关与业务匹配条件之后，删除 `title` 正文片段与多余 wxid 输出（排查用计数或 `verboseLog` 下的精简摘要即可）。
- **行为变化（需用户知悉）**：logcat 和日志文件里的 `MessageInsert`、`quote insert seen`、`quote msg` 诊断行默认不再出现；功能开关逻辑不变。**隐私上更干净。**

---

### P0-C：修复 `insert` 双分发、失效去重与「钩子收敛」耦合（正确性 + 性能）

#### C1. 双数据源 hook 导致同一次插入重复回调，去重开关默认关闭且实现有并发缺陷
- **位置**：`features/api/core/WeDatabaseListenerApi.kt:125-190`、`:193-234`。
- **源码证据**：
  1. `hookDatabaseInsert()`（`:173-179`）同时 hook 了 `com.tencent.wcdb.database.SQLiteDatabase.insertWithOnConflict` 和 `com.tencent.wcdb.compat.SQLiteDatabase.insertWithOnConflict`。
  2. 注释（`:146-147`）明确承认：“compat 与常规 SQLiteDatabase 会对同一条插入各分发一次”。
  3. 但对这种重复分发的拦截 `isDuplicateInsert` **只在 `insertConvergence` 为 true 时才执行**（`:200-201`），而 `insertConvergence = Preferences.protectionGuard && Preferences.protectionHookConvergence`（`:141`）——也就是说**用户没开“防护检测/钩子收敛”时，同一次插入会被分发两次给所有 `IInsertListener`**！
  4. 当前共有 **32 个** `WeDatabaseListenerApi.addListener(...)` 注册点（`AtReply`、`AiChat`、`AutoRepeat`、`KeywordAutoReply`、`AutoSolitaire`、`FollowRepeat`、`AutoOpenRedPackets`、`AutoAcceptTransfers`、`GroupWelcomeMessage`、`ConversationAggregation` 等）。上层被迫各自维护 `dedupKeys`/`handledSnsIds` 防重——**底层重复分发是上层“重复回复/重复触发”反复修不干净的温床之一**。
  5. `isDuplicateInsert`（`:160-171`）本身也有问题：
     - 只用单个全局 `@Volatile var lastInsertDispatch` 做单槽比较，多线程同时写库时互相覆盖（A 写入记录 X → B 写入记录 Y 覆盖 `last` → A 的第二个 hook 回调读到 Y，`threadId` 不同判为不重复 → 依然漏去重）。
     - 依赖 `System.identityHashCode(values)`（存在哈希碰撞概率）+ 50ms 时间窗猜测，不是结构化判定。
- **改法**：
  - 先查当前支持宿主（8.0.78，或本地反编译宿主参考）里 `compat.SQLiteDatabase.insertWithOnConflict` 的**实际字节码/方法结构**：它最终是否直接调用主 `SQLiteDatabase` 的同方法？
    - 若是委托关系：只挂主类（或按结构只挂真正独立执行的底层入口）即可，从根本上消除双回调，**删掉 `isDuplicateInsert`、50ms 窗口和 `lastInsertDispatch`**。
    - 若两者独立执行 `INSERT`：不要用身份哈希+时间窗，改为在明确的一条入库路径（如最底层 `SQLiteDatabase`/`WCDB` 执行处）监听；确需保留双 hook 时，用线程内配对计数（同线程重入深度配对）而非跨线程共享单槽字段。
  - 「钩子收敛」开关不再承担“防止模块自身重复分发”的职责。UI 上的开关项为保持用户配置兼容可先保留（映射到纯粹的诊断降噪或隐藏到高级项），**不能让用户默认状态承受双倍消息分发**。
- **行为变化（明确项）**：开启「钩子收敛」与否，入库回调都严格按真实插入次数分发一次。之前靠各功能自身 dedup 兜住的双回调不再发生；上层重复过滤逻辑保留作幂等兜底，不再被迫全天候高频触发。
- **风险与回滚**：这是核心链路，必须真机验证普通文本、引用（type 49）、图片、红包、转账、后台 `:push` 收消息入库。单独一个 commit，出问题可直接 revert 本项而不影响其他优化。

---

### P0-D：合并 `AtReply` / `QuoteReply` / `NameReply` 的三次入库分发

- **位置**：
  - `AtReply.kt:57-58`（`shouldEnableOnStartup = isEnabled || alwaysEnabled || currentType == PUSH`）、`:205`、`:220-222`
  - `QuoteReply.kt:30-31`（`isEnabled || currentType == PUSH`）、`:55`、`:91-92`
  - `NameReply.kt:32-33`（`isEnabled || currentType == PUSH`）、`:93`、`:100-101`
- **源码证据**：
  - 三个 feature 在 **`:push` 进程里即使开关全关也会 `enable()` 并注册到 `WeDatabaseListenerApi`**（为了让 `:push` 收到持久化开关变更后能工作，这是 `triggerEnabled` 读持久化 KV 的设计原因）。
  - 但注册监听的结果是每个 `IInsertListener` 各自被回调一次 `AtReply.handleInsertFor(trigger, table, values)`：同一条消息进来要跑 **3 遍** `handleInsertFor`；每一遍都在 `:234-237` 读取 `content`、做两次 `earlyContent.contains("<refermsg")`，再检查 `triggerEnabled`。
  - `handleNewContact`（新群自动加入列表）只在 `trigger == AT` 分支处理（`:229-231`），`Quote`/`Name` 收到 `rcontact` 直接 return——分发入口职责混杂。
- **改法**：
  - 合并成一个共享的 `ReplyInsertHandler`（普通对象，内部方法不放在 `hookBefore` 里）：只注册**一次** `IInsertListener`（主进程随任一回复开关启用，或跟随常驻分发；`:push` 进程按需注册一次）。
  - 每次 `message` 插入只提取一次公共字段快照（`type`、`talker`、`isSend`、`rawContent`、`msgSource`、`sender`、`looksQuote`），`looksQuote` 只算一次，然后分发给 `handleAt`、`handleQuote`、`handleName`（或复用 `ReplyTrigger` 参数但传入预解析快照）。
  - `rcontact` 新群监听只走一次。
  - **三个 feature 的 `technicalId`、设置项 key、开关、UI 弹窗全部原样保留**，用户无感。
- **行为变化**：无功能开关语义变化；仅消除重复解析、重复读取开关（KV 有缓存但仍有 TTL 判断开销）和未开启时的误打日志。

---

### P1-A：朋友圈自动评论状态/去重与锁重构（结合当前分支“AI 评论重复”痛点）

- **位置**：`features/items/moments/AutoCommentMoments.kt`
  - 持久化字段与内存 Map：`:87-106`
  - 过期清理：`:166-202`
  - 主处理流程 `processSnsInfo`：`:506-571`
  - 状态序列化与截断：`:742-806`
  - `sendWithDelay` 锁：`:817-828`
- **已核实的具体问题**：
  1. **同一条朋友圈混用 3 套 key**：
     - 主去重集合 `handledSnsIds` 用 `handledKey`（数字 `snsId` 的字符串，`:509`），注释自承 `:508`：“table id 在不同入口可能不一致”。
     - 但 `aiCommentTexts`、`aiCommentHistory`、`aiCommentIds`、`aiHistoryAt` 全部以 **`snsTableId`** 为 key（见 `:103-106` 注释及 `isOurAiText`/`rememberAiCommentState` 用法）。
     - 同时又额外存了 `postKey = "$owner:$createTimeSeconds"`（`:511`）塞进同一个 `handledSnsIds` 里。**主去重集合和 AI 去重集合的主键空间不同**，导致 `isOurAiText` 与 `handledKey` 判定经常对不上——这就是为什么历史提交里不断叠加“查评论表兜底”（`:517`、`:535`）、“认自己的 wxid”（提交 `6a96aa4e`）等补丁。
  2. **状态冗余膨胀 + 整表 JSON 反复写 SQLite**：
     - “这条帖评论过了没”同时存在 `handledSnsIds`/`handledAt`/`savedHandledIds`/`savedHandledAt` 和 `aiCommentTexts`/`aiCommentHistory`/`aiCommentIds`/`aiHistoryAt` 及各自对应的 `saved*` JSON 字符串里。
     - `persistAiCommentState()`（`:742-745`）每发一条评论就把两张完整 Map `encodeToString` 全量写进 `prefOption`（即 Room/SQLite `putString`）。`loadAiReplyState`（`:757-788`）里还保留了旧版 `Map<String, Long>` 解码回退等迁移兼容。
  3. **容量截断各删各的，破坏数据一致性**：
     - `trimAiCommentTexts()`（`:791-801`）淘汰 `aiCommentTexts` 时**不删除**对应的 `aiCommentHistory`、`aiCommentIds`、`aiHistoryAt`；`trimAiCommentIds()`（`:803-807`）淘汰 `aiCommentIds` 时同样**不清理** `aiHistoryAt`。
     - `hasAiCommentHistory()`（`:754-755`）用 `aiCommentTexts.containsKey || aiCommentHistory.containsKey` 判断，容量超过 `MAX_AI_COMMENT_META` 后，同一帖子的各判断函数给出的答案取决于哪次裁剪先跑，去重记录出现不一致的“半残”状态。
  4. **全局锁包住了 LLM 网络请求和图片下载**：
     - `sendWithDelay`（`:820`）对整个 `block()` 持 `synchronized(actionLock)`；而 `block()` 里包含了 `AutoCommentAi.generate(...)`（`:546-547`，内部要下载/获取封面图 + 发起 LLM 流式 HTTP 请求，耗时可达几十秒）和 `Thread.sleep(wait)`（`:823`）。
     - 期间所有其他并发进入的评论任务全部阻塞在 `actionLock` 外排队（有的早已过了冷却时间或帖子已删除），拉长尾延迟。
  5. **瞬时网络失败被永久记为“已处理”**：
     - AI 生成失败且固定文案 `template` 为空时（`:560-565`），代码调用 `rememberHandled` 把该帖永久标为已处理（注释：“记为已处理避免反复重试”）。结果一次网络抖动/超时就导致这条朋友圈**永远不会再被自动评论**（即使保留期内）。
- **改法**：
  - **主键统一**：内部所有去重/AI 历史 Map 统一使用 `Long` 类型的数字 `snsId`（拿不到 `snsId` 的异常 `SnsInfo` 直接记录 debug 日志跳过，不再用 `snsTableId`/`postKey` 混写）。迁移旧持久化数据时做一次只读兼容合并，写回时只写新格式。
  - **单一状态结构**：用一个不可变数据类 `CommentRecord(val texts: List<String>, val commentIds: List<Long>, val updatedAtMs: Long)` 存在单个 `MutableMap<Long, CommentRecord>` 中，加一把专用小锁读写；`handled` 判断直接查这一个 Map，不再维护 6 个平行容器。
  - **写盘合并**：状态变更只标脏，由后台协程防抖（如 2 秒无新写入或任务结束时）写一次快照；删除逐条评论触发的双 Map 全量 JSON 序列化。容量淘汰用同一个 `trim` 函数按 `updatedAtMs` 最老优先整体淘汰整条 `CommentRecord`，不产生孤儿字段。
  - **缩小锁范围**：AI 生成阶段放锁外（按 `snsId` 记录 `inFlight` 占位防同帖并发重复生成）；`actionLock` 只包住「频控间隔判断 + 发送前 `hasOwnComment(snsId)` 二次核对 + 实际 `sendComment`」。发送的权威去重依据以微信评论库里是否已有自己 wxid 的评论为准，本地缓存只作加速器。
  - **失败可重试**：区分“已发出但抛异常”（先按评论表核实）与“AI 网络超时/未生成出文本且未发送”（只更新 `lastAttemptAt` 走 `RETRY_INTERVAL_MS` 冷却，**不**写入永久 `handled`）。
  - 同步检查 `AutoLikeMoments` / `AutoRepostMoments` 中对应的 `handle` 判重逻辑（见 P2-C）。
- **行为变化（明确项，逐条需真机验收）**：
  1. AI 临时生成失败/无内容不再永久放弃该帖，会在冷却时间后重试（仍受保留天数限制）。
  2. 去重主键统一为 `snsId`，不同入口上报同一帖子不再因 `snsTableId` 差异穿透去重。
  3. 状态写盘从同步每次全量写改为防抖合并写（极端情况下进程被瞬间杀死可能丢失最后 1~2 秒的记录，但已有微信评论表 `hasOwnComment` 兜底，不会因此重发）。
- **建议验证场景（真机）**：同帖同时被时间线 hook 与 storage hook 命中只发一条；多图/视频朋友圈下载慢时不阻塞其他帖子的已生成评论发送；开关开启重启微信后不重评历史已评帖；模拟无网/断 Key 恢复后能补评。

---

### P1-B：消息/SQL 入库事件预处理一次与按表订阅

- **位置**：`features/api/core/WeDatabaseListenerApi.kt:33-98, 240-385`；32 个 `addListener` 注册点（见扫描列表）。
- **证据**：
  - `IInsertListener.onInsert(table: String, values: ContentValues)` 把宿主可变的 `ContentValues` 直接交给 32 个潜在监听者。几乎每个监听者第一行都写 `if (table != "message") return`（或判断 `rcontact` / `sns...` 表），不满足也先跨了一次虚调用分发。每个关心消息的监听者又各自 `values.getAsString(...)` 解析一遍 `ContentValues`。
  - SQL 查询方面：`queryListeners` 只要非空（`EventTriggerBus.kt:70` 在 Agent 总线激活时注册，其 `onQuery` 在 `:141-143` 对任何 SQL 都调 `dispatchSql`；`EnhanceQuery`、隐藏联系人、归拢等也在关注各自特定的表），微信每次 `rawQuery` 都会遍历全部监听器去跑各自的 `sql.contains(...)`。
  - `hookDatabaseQuery`（`:307-312`）还在用 `HostInfo.versionCode >= WeChatVersions.MM_8_0_43` 判断 `rawQuery` vs `rawQueryWithFactory`；且 `:253`、`:325`、`:356` 三处 `hookBefore` 直接包了 `try { ... } catch`（违反 `AGENTS.md`）。
- **改法**：
  - **按表/主题分流订阅**：给 `WeDatabaseListenerApi` 增加按表注册的轻量映射（例如 `ConcurrentHashMap<String, CopyOnWriteArrayList<TableInsertListener>>`，或 `message` / `rcontact` / 其他表三类分桶），`dispatchInsert` 先按 `table` 取出该表的监听列表；对 `table != "message"` 但关心多张表的监听器提供多表订阅接口。保留原 `addListener` 兼容接口或一次性迁移全部 32 处调用点（调用点数量可控，一次性迁干净更彻底）。
  - **`message` 预解析快照**：对 `message` 表构造一次轻量不可变 `MessageInsertEvent`（普通 Kotlin `data class`/`class` 字段：`talker`, `isSend`, `type`, `content`, `msgSource`, `createTime`, `msgId`, 常用判断结果 `isQuote` 等），**在同步分发前完成提取，不把 `ContentValues` 带进异步协程**。把 `AtReply.groupSenderOf`、XML 引用解析等改为接收这个不可变快照。
  - **查询监听**：让 `IQueryListener` 声明关心的 SQL 特征前缀/表名（如 `EnhanceQuery` 关心 `"select *,rowid from SnsInfo"`，`ConversationAggregation` 只在 `activeFolderId != null` 时才需要被调用——目前 `ConversationAggregation.onQuery` 内部第一行 `:802` 才判 `activeFolderId ?: return null`，完全可以在分发表为空时直接跳过注册或先判状态）。`hookDatabaseQuery` 改为按 reflekt 解析 `rawQuery(String, Array<Any>)` 方法是否存在（`isPlaceholder` / 可空性判断）选择分支。
  - **hook 内 try-catch**：先阅读 `HookUtils` / `hookBefore` 的实现（`libs/common` 或 loader 桥接），确认外层 hook 回调是否已有统一 `Throwable` 捕获与日志。若有，移除 `WeDatabaseListenerApi` 这 3 处包裹，让监听器异常各自隔离（只保留 listener 循环内部对每个业务 listener 的隔离——注意 AGENTS 规则禁止的是包住 `hookBefore`/`hookAfter` 整体吞错，若希望隔离单个 listener 异常，应把分发循环放在普通非 hook 函数里调用，结构上也更清晰）。
- **风险**：中等。`queryListeners` 的顺序、`onQuery` 链式改写 SQL 的顺序（前一个 listener 改完 SQL 后一个基于新 SQL 继续改）必须原样保留，不能改成并发执行。表过滤必须确保没遗漏 `rawQuery` 的 SQL 注释/大小写情况——保守起见第一期只对 `insert/update/delete` 做按表分桶，`query` 仅做开关状态前置跳过。

---

### P1-C：AI 回复执行层与公共策略收敛（复用已有基础，不造重复 HTTP 层）

- **已确认的基础（不重复造轮子）**：
  - LLM 底层 HTTP 请求已经统一走 `ModelProviderManager.buildRequest(...)` 和 `ModelProviderManager.clientFor(provider).stream(...)`（见 `AutoCommentAi.kt:228-252`），`AtReply` 也已复用 `AiChat.requestReplyFor(...)`（`AtReply.kt:370-383`，`AiChat.kt:412-436`）。**这一层是健康的，不需要重写。**
- **真正重复的部分（建议抽取）**：
  1. **回复执行模板**（`AtReply.kt:359-403`）：`acquireReplyWakeLock()` → `delay(REPLY_DEBOUNCE + delaySeconds)` → 调 `requestReplyFor` → 按 `probability` 决定 `sendQuotedOrMentioned` 还是 `sendText` → `finally` 释放 wakelock 并打结果日志。这段逻辑与 `AiChat`、关键词回复中的延迟/概率/引用发送高度同构。
     - 抽取 `ReplySender` 执行器（普通类，接收 `scope`、配置数据类 `ReplyDeliveryConfig(delaySeconds, contextCount, probability, apiKeyOverride)`），各 feature 只提供文本解析与 prompt 上下文参数。
  2. **去重键与去重池**：`AiChat.kt:233-271` 和 `AtReply.kt:332-335`（`"$talker|$msgId|$createTime|$text"`）各自实现 `markDedup` 与淘汰逻辑（`AtReply.kt:532-540`）。
     - 抽一个内部通用 `BoundedDedupSet(capacity)`（基于 `LinkedHashMap` 按插入顺序淘汰最老项；注意当前 `AtReply` 若是普通 `HashMap` 迭代删除首项并非删最老项，顺手统一成语义明确的 FIFO/LRU）。
  3. **连续复读窗口跟踪**：`AutoRepeat.kt`（724 行）、`FollowRepeat.kt`（202 行）、`RepeatMessages.kt`（121 行）、`AutoSolitaire.kt`（250 行）共约 1300 行，各自维护“最近连续消息/发送者/时间窗”队列。可提取纯逻辑的状态机类 `ConsecutiveMessageTracker`（输入 `(talker, sender, content, timestamp)`，输出是否满足连续 N 条/冷却/同一人刷屏排除），各 feature 只保留自己的开关、触发策略与发送调用。这类纯状态机与微信类解耦，可按 `AGENTS.md` 允许的条件写轻量 JVM 测试。
  4. **跨模块迁移硬编码移出 loader**：`FeaturesLoader.kt:35-38` 硬编码调用 `ConversationGrouping.migrateTabStyle(BeautifyConversationList.isLayoutBeautificationEnabled)`。
     - 给 `BaseFeature` 增加 `open fun migrateLegacyPreferences() {}`（或放到 `prefOption` 的懒迁移初始化中），由 `ConversationGrouping` 自己声明依赖的旧键，loader 只统一遍历调用，不再 import 具体业务类。
- **行为变化**：纯抽取部分无行为变化（迁移钩子调用时机保持在 `featuresToStart` `startup()` 之前即可）。

---

### P2-A：`ConversationAggregation`（3155 行）拆分与归拢/分组边界梳理

- **位置**：`features/items/chat/ConversationAggregation.kt`（3155 行）、`ConversationGrouping.kt`（2478 行）。
- **现状结构（已核实区段）**：
  - `:99-103` 同时实现 `IQueryListener / IInsertListener / IUpdateListener / IDeleteListener`（外加 Activity 生命周期/跳转监听，`:806` 有 `onStartActivity`）。
  - `:174-229` 挤在一起的核心状态：`suppressQueryRewrite`（`ThreadLocal.withInitial { false }`，写法本身是安全的）、`folderMembersCache`、`pendingRefreshMembers`、`autoMembersCache`、`fallbackAvatarCache`、`membersByFolder`/`folderByMember`/`memberIndexReady` 等十余个可变字段。
  - `:189-194` 基于 DB 写入的 250ms 防抖刷新线程（注释解释微信物化行不会自动重算摘要）。
  - `:283-307` `releaseAllFolders` 内做数据库清理、索引清空、缓存 clear 和 `reloadConversations`。
  - `:799-804` `onQuery` 改写容器 SQL（`rewriteContainerSql`）；`:806-811` `onStartActivity` 把目标 Activity 改写为容器 UI（且 `:811` 存在 `as? Context ?: return` 这类与“已知类型直接强转”规范不一致的写法）。
  - 归拢嵌套（子归拢套父归拢）、标签同步、群成员变动自动摘除、退出归拢闪白/暂无聊天等修复补丁层层叠加。
- **与其他功能的关系**：
  - `ConversationGrouping` 主要负责微信原生会话分组/tab 样式与未读角标监听（`:356` 注册 `contactUnreadListener`），与 `ConversationAggregation` 的“物化 folder 虚拟会话行 + 改写 `rconversation` SQL”是两套不同机制，**不建议强行合并成一个功能或一个类**。
  - 两者的共性在于都监听 DB 变化并触发会话列表刷新（重复触发 `WeConversationApi.reloadConversations()` / `refreshConversation`），可共享轻量的刷新合并工具（防抖与去抖）。
- **拆分方案（保持 `technicalId = ConversationAggregation` 及全部 delegate 不变）**：
  1. `AggregationFolderStore`（内部类/对象）：管理文件夹与成员的索引映射、缓存失效、成员标签/群成员变动同步，不直接做 SQL hook。
  2. `AggregationSqlRewriter`（纯函数优先）：输入原始 SQL + folderId + 成员集合，输出改写后 SQL。把 `rewriteContainerSql` 及辅助判断收敛为纯字符串函数（这部分不依赖微信类，可写轻量 JVM 测试覆盖归拢嵌套/大小写/别名情况）。
  3. `AggregationRefreshScheduler`：接管 `REFRESH_DEBOUNCE_MS` 防抖、待刷新成员合并、异步收敛与同步删除占位行的调度，替代散落在主类里的 `pendingRefreshMembers` 等裸字段。
  4. `AggregationLaunchInterceptor`：接管 `onStartActivity` 与 Intent 的 `folderId` 解析、Activity className 改写（`ConversationAggregation` 主类只挂 hook 并把参数转交，遵守 hook 内不包 try-catch 的约定）。
  5. 主 `ConversationAggregation` 类收敛为生命周期装配 + `dexMethod`/`dexClass` delegate 声明持有者，拆出去的 helper 需要调宿主方法时通过构造函数接收已解析好的 `Method` 实例，**绝不**在 helper 内重新定义 `dexMethod` 导致 `dexDelegates` 漏收集。
- **行为变化**：无（纯结构搬迁，禁止顺手改 SQL 逻辑；闪白类逻辑修改另立单独小 commit 验证）。

---

### P2-B：其余 3000 行级文件与 UI 重复逻辑拆分

- **位置与策略**：
  - `FloatingChatHeader.kt`（3411 行）：按面板内独立子区域（头部快捷操作栏、嵌入的搜索/筛选 UI、拖拽吸附与悬浮窗状态管理）拆分为同目录下的 3~4 个文件，公共状态用一个小的 `State` holder 管理。
  - `StickerPanelSheet.kt`（3379 行）与 `VoicePanelSheet.kt`（3079 行）：
    - 核实结果：两者函数名完全相同的只有 7 个（`cancelReorder`、`changeLocalSortMode`、`refreshLocal`、`saveReorder`、`send`、`startReorder`、`stopOnlineSave`），说明**并非整文件互相复制**，不能盲目合并两个面板；但它们各自都实现了一套“本地列表排序草稿状态 + 拖拽重排 + 批量保存到在线仓库 + 排序模式切换”的状态机（正是上面那 7 个函数的职责）。
    - 建议只提取真正重复的**拖拽重排草稿状态控制器**（`ReorderDraftState`：`start/cancel/save/move`）与公共的排序行外层 Composable，各自业务面板（贴纸 vs 语音）的数据源和渲染保持独立。
  - `WeMomentsApi.kt`（3028 行，`features/api/ui/`）：
    - 它是被全仓广泛调用的 API 门面。按职责拆出内部实现文件（评论/点赞操作、图片 CDN/宿主下载、帖子字段解析），`WeMomentsApi` 保留原有对外方法签名做转发（`object WeMomentsApi` 名称不变，所有调用点零改动）。
    - 其中 `:1756` 直接 `clazz.getDeclaredMethod(...)` 属于业务 API 层反射，按规范改为 `reflekt` 并保留签名匹配逻辑。
- **行为变化**：无。

---

### P2-C：自动点赞 / 自动转发 / 自动评论的公共骨架去重

- **位置**：
  - `features/items/moments/AutoCommentMoments.kt:481-487`（`processSnsInfoAsync` + `AutomationScope`）与 `:817-828`（`sendWithDelay`）
  - `features/items/moments/AutoLikeMoments.kt:40,198-200,272-275`（`actionLock` + `sendWithDelay`）
  - `features/items/moments/AutoRepostMoments.kt:35,174-188,253-257`（同上）
- **证据**：三个朋友圈自动化 feature 各自复制了一份 `AutomationScope` 的捕获与有效性校验、`actionLock`、`sendWithDelay`（`delay - (now - lastActionSentAt)` 频控算法逐行一致）。而且三者的频控间隔变量命名/持久化键各自为政。
- **改法**：在 `moments` 包内提取一个内部共用的小工具 `MomentActionRateLimiter`（纯 Kotlin，只管 `intervalSeconds` 频控计算和发送互斥锁，**不**把 AI 生成塞进锁内，也不吞发送异常），并提供共用的协程 `AutomationScope` 生命周期 token 检查辅助类。
- **依赖**：建议在 P1-A 完成后做，避免与 `AutoCommentMoments` 的状态重构大面积冲突。
- **行为变化**：无。

---

### P2-D：`AGENTS.md` 硬规则违例清单（精确核实版，避免误伤底层框架）

以下是按非注释代码精确扫描出的结果，**区分了该改的和不该改的**：

1. **`hookBefore` / `hookAfter` 直接被 try-catch / runCatching 包裹：共 8 处**
   - `WeDatabaseListenerApi.kt:253, 325, 356`（3 处）：随 P1-B 处理（先核实 `HookUtils`/框架入口的统一异常保护）。
   - `features/items/debug/RedirectHostLogs.kt:45, 59, 73, 87, 101`（5 处）：属于日志重定向的管道读写保护，贸然去掉可能让 IO 异常打断宿主日志线程。处理方式：先确认 `HookUtils` 外层是否已有按 hook 粒度的异常捕获（若有则直接去掉内部 try，异常交由外层记日志）；若外层无保护，单独保留并加注释说明属于底层 IO 管道例外，**不强改**。
2. **业务代码用 `HostInfo.versionCode` 做宿主分支**
   - `features/api/core/WeDatabaseListenerApi.kt:309`（`versionCode >= MM_8_0_43`）：改为按 resolved 结构/方法存在性判断（见 P1-B）。
   - `features/items/beautify/Themes.kt:2831`（`if (HostInfo.versionCode < 2980) return`）：改为检查对应资源 ID / 类字段在当前宿主是否存在（`reflekt` 或 `FeaturePointsTable` 占位结构）。
   - 其他 7 处 `versionCode/versionName` 匹配属于**正常用途**，不改：`WeInfoToolBindings.kt`（给 Agent 输出环境信息）、`JavaEngine.kt`（暴露给脚本变量）、`MonetEngineModuleGenerator.kt`（生成 RRO overlay 包的版本元数据）。
3. **直接 `getDeclaredField` / `getDeclaredMethod`：共 33 处非注释调用，但只有少数属于业务层**
   - **建议改 `reflekt` 的业务代码（2 处）**：
     - `features/items/beautify/home_screen_panel/HomeSidePanel.kt:128`
     - `features/api/ui/WeMomentsApi.kt:1756`
   - **保留不动的框架底层反射（其余 31 处）**：`TheUnsafe.kt`、`MethodUtils.kt`（本身是对反射的工具封装）、`ActivityUtils.kt`、`ResourcesInjector.kt`、`ActivityProxy.kt`（Android 系统隐藏 API 字段，固定 AOSP 名称）、`HybridClassLoader.kt`、`StartupAgent.kt`、`ArtHookBridge.kt`、`ZygiskEntry.kt`、`WeUnsafeApi.kt`（读 `Unsafe.theUnsafe`）、`DexDelegates.kt:126`（特征点 DSL 底层解析实现）等。**`AGENTS.md` 的意图是“业务代码摸微信混淆类走 reflekt”，不是把 loader 里稳定的 AOSP/自身类反射也强行重写。**
4. **`as?` 与 `?:` 过度防御（抽查归拢模块）**
   - 如 `ConversationAggregation.kt:811`（`param.thisObject as? Context ?: return`）。按规范在拆分 P2-A 时顺手把类型已知的参数改为直接强转，让真实 bug 抛出来被记录而不是静默 `return` 导致“点归拢没反应”类疑难杂症查不到日志。

---

## 四、明确不建议做的事（防止重构变灾难）

1. **不做全量 Rust 重写**：当前模块 95% 以上是 ART 方法 hook、混淆类字段反射与 Compose UI，全 Rust 化会把每次微信适配变成 JNI 地狱。沿用现有“Kotlin 管 hook/UI、Rust 管重计算/编解码/底层 native”的分工即可。
2. **不动 `KvStore` 的缓存与 `prefOption` 委托机制**：`KvStore` 已经有 `entryCache`/`setCache` + 短 TTL 跨进程可见 + 写后本进程立即失效（`KvStore.kt:39,432-453`），`AtReply` 在 `:push` 进程靠它实现开关跨进程生效是合理设计，不要画蛇添足改成每次读磁盘或加复杂 IPC。
3. **不为“看起来重复”硬合并 `ConversationAggregation` 和 `ConversationGrouping`**：一个改 SQL 物化虚拟会话行，一个管原生分组 UI/tab，强行合并开关和缓存会制造更多“归拢白屏/分组错乱”。
4. **不动 `onDisable` 尽力而为的卸载约定**：不要为了“完美卸载还原”给几百个 hook 写复杂状态快照。
5. **不为 hook 写低价值桌面单测、不为测试拆接口**：只给抽出的纯字符串/纯状态机函数写必要测试。
6. **不动 31 处 loader/AOSP 底层反射**（见 P2-D）。

---

## 五、建议执行批次与验收顺序

每个批次独立验证、独立可回滚；**执行阶段默认不自动 `git commit` / `git push`**，除非你在对应批次明确要求提交（若要求提交，严格按批次单独 commit，绝不混入无关文件或敏感文件）。

| 批次 | 包含项 | 主要验收点 | 预计改动规模 |
|---|---|---|---|
| 第 1 批 | P0-A（删 `.ref-duck`、死资源、注释死代码、不可达分支） | 仓库体积、源码引用检查、编译通过 | 大量删除，逻辑零改动 |
| 第 2 批 | P0-B（`WeLogger` 快速路径、热路径 wxid/正文诊断日志收敛） | 开关「运行日志」「日志降噪」「详细日志」组合下 logcat 与文件日志符合预期；消息收发热路径无日志阻塞 | 2~4 个文件 + 调用点微调 |
| 第 3 批 | P0-C（入库双分发去重结构化修复、「钩子收敛」解耦）+ P0-D（At/Quote/Name 单次解析分发） | 主进程与后台 `:push` 收文本/引用/图片/红包时各监听器只收一次；艾特回复、引用回复、昵称回复独立开关及组合开关互不抢话；新群自动加入目标群列表仍正常 | 3~5 个核心文件 |
| 第 4 批 | P1-A（朋友圈自动评论状态/锁/主键重构）+ P2-C（点赞/转发/评论限流公共骨架） | 同帖多入口只评论一次；并发慢 AI 不阻塞其他评论；重启不重评；瞬时无网络恢复后可冷却补评；点赞/转发间隔不变 | 3~4 个文件（含状态迁移） |
| 第 5 批 | P1-B（入库按表分桶与不可变 `MessageInsert` 快照、query hook 结构兼容与 try-catch 规范） | 红包、转账、群成员变动通知、隐藏联系人、脚本触发器等 32 个入库监听功能逐一回归 | 中等（跨约 20 个调用文件改订阅接口） |
| 第 6 批 | P1-C（回复执行器、去重池、复读窗口抽取）+ `FeaturesLoader` 迁移钩子下沉 | 艾特/关键词/AI 聊天回复行为与冷却一致；自动复读/跟发/接龙规则一致；冷启动日志耗时无回退 | 中等 |
| 第 7 批 | P2-A（`ConversationAggregation` 拆分）+ P2-B（`WeMomentsApi` facade 拆分、`HomeSidePanel` 反射规范、面板 Reorder 状态提取） | 嵌套归拢、归拢置顶、归拢内快捷移动、退群摘除、标签同步、跳转返回首页均正常 | 纯结构拆分为主 |

> 若想优先见效且风险最小：建议从 **第 1 批 → 第 2 批 → 第 3 批** 连续做起（这三批正好覆盖“仓库垃圾、日志刷 wxid、同一条消息重复处理”三大体感痛点），第 4 批（朋友圈自动评论）单独作为一次专项攻坚。

---

## 六、需要你在动手前拍板的「行为变化」点汇总

以下几项即使写“顺手修 bug”，也会让用户能感知到和以前略有不同，建议提前确认接受：

1. **默认 logcat 不再打印 `MessageInsert`、引用消息未匹配日志与聊天标题片段**（P0-B）。排查问题时需打开「详细日志 / `verboseLog`」才看到。→ 强烈建议接受（省性能、防隐私泄露）。
2. **关闭「防护检测 / 钩子收敛」时，底层入库也严格只回调一次**（P0-C），「钩子收敛」开关不再控制“是否去重底层重复回调”（开关 UI 保留，但语义收缩为纯诊断/日志选项或后续再议文案）。→ 强烈建议接受。
3. **朋友圈自动评论在 AI 请求失败/超时且无固定兜底文案时，允许按冷却间隔重试**，而不是像现在一样直接永久放弃这条帖（P1-A）。→ 需你确认期望（如果担心“断网恢复后把几天前的帖子突然补评一遍”造成打扰，可以设定：只允许在帖子发布后 N 分钟内重试，超龄放弃）。
4. **更新/删除监听按表分桶后，若某功能此前把 `onUpdate` 用在非预期表上做副作用，需以实际订阅表为准**（P1-B）。这属于实现核对项，正常不应有依赖全表回调副作用的功能。
