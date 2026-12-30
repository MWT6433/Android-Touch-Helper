# Android-Touch-Helper：Rust 核心重构计划

**状态：规划 / 尚未实施** · 2026-12-30

上游：[zfdang/Android-Touch-Helper](https://github.com/zfdang/Android-Touch-Helper)
锁定基线：`d896dc13954cdeaf7f6a71e6201cc01f9e751b77`（master，2026-10-19）
Fork：[MWT6433/Android-Touch-Helper](https://github.com/MWT6433/Android-Touch-Helper)
开发分支：`rust-core-refactor`。现有应用代码、上游 master、发布及签名均保持不变。

## 1. 目标、原则与不做的事

将现有开屏跳过软件演进成轻量、高可靠、可扩展的本地 Android UI 规则引擎。采用 **Android 原生外壳（先保留 Java）+ Rust 核心**，而不是把 Android UI 或 AccessibilityService 全部用 JNI 重写。

- 首要目标：点击安全、行为可验证；其次是性能、资源消耗、可维护性。
- 保持当前功能：关键词、指定控件、指定坐标、应用白名单、检测时长、后台切换/解锁、手动配置、规则导入导出及无障碍告知。
- 默认离线，无 root、VPN、Shizuku、额外联网权限、账号、第三方遥测。不得扩大现有权限或采集用户真实屏幕内容。
- 不改变上游包名、签名或正式发布流程；实验 APK 使用独立 `applicationIdSuffix`，避免覆盖用户安装的正式版本。最终是否沿用原包名及发布路线另行决定。
- 不根据语言直接许诺耗电或延迟下降；Rust 若在真实负载下没有净收益，保留 Java 后端作为默认。

### 基线事实

`TouchHelperServiceImpl.java` 约 1757 行：事件分发、扫描队列、控件遍历、匹配、点击、规则配置浮层集中在一个类中；已实现 4 秒默认工作窗、普通扫描队列背压、重复子树合并、限频补扫、每控件尝试限制和会话隔离。`SkipAdRules.java` 已抽出纯匹配逻辑，但每个关键词重复规范化文本，控件规则逐条线性匹配。`Settings.java` 使用 SharedPreferences + Gson 和防御性复制。现有 5 个单测类约 90 个 `@Test`，上游当前 commit CI 成功；`scripts/run_ad_benchmark.py` 是 adb 回归工具，不能直接把识别关键词/发出点击等同于成功跳过广告。

主要性能瓶颈假设是 Android 无障碍 Binder IPC，并非 Java 字符串计算本身。禁止为追求 native 比例而把每次 `getChild` / `getText` / `performAction` 变成 JNI 往返。

## 2. 目标架构与依赖边界

```text
Android event + window lifecycle
    └─ AccessibilityAdapter (Java)
        ├─ event coalescing / bounded queue / node lifetime
        ├─ SnapshotExtractor: incremental bounded node batches
        └─ JNI bridge (batch in / decision out)
                    ↓
             touchhelper-core (Rust, pure)
        ├─ model: SessionId, WindowId, NodeId, rule schema
        ├─ rules: compile, index, keyword normalization
        ├─ matcher: incremental search, scoring/priority
        ├─ session: deterministic state machine, deadline, cancellation
        └─ decision: Candidate / ClickIntent / NoMatch
                    ↓
        ActionExecutor (Java, validates live target, executes)
                    ↓
        existing Settings / UI / overlays (Java, separate packages)
```

建议目录：

```text
app/src/main/java/com/zfdang/touchhelper/
  accessibility/  # Android 事件、窗口跟踪、快照提取
  execution/      # 前台/窗口/会话复核，点击执行与结果回传
  nativebridge/   # JNI 绑定、Java fallback、实验开关
  ui/             # 保留现有界面与规则编辑方式
rust/
  Cargo.toml      # workspace, Cargo.lock
  core/           # 不依赖 Android、JNI、异步运行时
  jni-bridge/     # cdylib, JNI 薄层
  fixtures/       # 合成/脱敏规则和事件树，禁止真实敏感数据
  benches/        # matcher microbenchmark、回放基准
scripts/          # 补充 A/B benchmark 与报告生成
```

关键决策：原生层负责真正的调度和节点生命周期，Rust 状态机拥有逻辑状态与决策，但不同时启动第二套后台调度器。不得让 Rust 长期持有 Android NodeInfo/JNI 全局引用；节点保存在短生命周期的 Java 句柄表中，Rust 只接收批次的紧凑数据和不透明标识。先保留 Java 原有提前退出行为，再评估批次大小（例如 16/32/64；不是固定承诺）。Rust 不直接操作屏幕、输入、应用数据库或系统权限。

## 3. 核心协议与规则设计

### 3.1 状态 / 事件

- `SessionId` 为单调递增世代号；`WindowRef` 携带目标包名、窗口 ID、必要时 Activity，以及前台世代。每批数据和每个动作均绑定当前 SessionId。
- 状态流 `Idle -> Scanning -> Candidate -> AwaitActionResult -> Scanning/Completed`；`Cancelled` / `Expired` 任何时候都可进入终态。窗口变更、锁屏、用户禁用、规则变更、超时使旧世代不可再执行。
- 批次包含 node id、parent id、类型、控件 ID、文字/描述、边界、可见/可点击标志、必要的子节点关系。标识只在当前快照世代内有效；不把真实屏幕文本写盘。
- 匹配输出候选与原因，不直接意味着点击成功。Java 复核当前包名/窗口/会话、节点仍存在且规则仍匹配、可见性、有界坐标、非受保护界面，再执行 `ACTION_CLICK`、可信父级回退或显式允许的手势；返回 action outcome。任何校验失败不执行。
- 坐标规则默认保留旧导入，但显式标记危险/旧行为；新规则必须绑定目标应用及尽可能绑定窗口/Activity；禁止盲点循环。对旧包的实例和界面切换必须取消未执行手势。不要将发出动作当作广告消失。

### 3.2 规则引擎

- V1 兼容：先以黄金测试严格复现现有优先级、关键词空白/零宽字符/拆分匹配、边界 ID/文字匹配及白名单语义；已识别的误点击和白名单冲突由单独测试及变更说明修正，禁止静默改变规则含义。
- V2 作为新 schema：`package + optional activity + selector`，表达 `all/any/not`、精确/包含/正则匹配、区域/祖先关系及明确数值优先级。确定性排序，避免 HashSet 迭代导致同优先级不稳定。按包/控件 ID 建索引，规则和关键词仅在加载时规范化/编译一次，节点文本每次只规范化一次。小规则集优先简单方案，大规则集对多模式匹配做 A/B；正则限制长度和规则数，禁止无界输入与任意代码执行。
- 配置用现有 SharedPreferences 作为唯一真实来源；Rust 接收版本化、只读规则快照，编译失败保留上一个有效版本。JSON 导入校验、大小预算、schema 版本与逐条诊断；保留旧导出/导入并提供迁移预览、回滚。

### 3.3 JNI / 原生构建

首版接口仅表达 `create(config)`, `update_rules(handle, version, rules)`, `begin_session(handle, session_info)`, `evaluate_batch(handle, session_id, batch)`, `on_result(...)`, `cancel(...)`, `close(...)`；明确 ABI 版本、错误码、数据上限、几何坐标单位、UTF-8 处理与生命周期。优先用简单可审计的序列化和批次；只有 profile 证明复制/编码是瓶颈才引入 direct ByteBuffer/紧凑二进制。所有入口捕获可恢复错误，panic 不得跨 FFI；原生句柄重复关闭/并发访问必须安全，native loading 失败自动回退 Java。不可静默吞掉异常。Rust 安全代码优先；unsafe 集中在 bridge，并单独审查。

## 4. 实施阶段（每阶段独立 commit，验证后才推进）

| 阶段 | 交付物 | 退出条件 |
|---|---|---|
| M0 冻结基线 | 锁定 commit、JDK/Gradle/SDK 记录、现有 Android 单测、release/debug 构建及真机对照指标 | 全部现有测试有记录；可重复的原版 A/B 基线；无真实账号数据写入仓库 |
| M1 Java 边界重构 | 抽离扫描/执行/配置浮层，独立 `RuleEvaluator` 接口，保持现有 Java 匹配器 | 现有用例通过、给定事件回放结果一致；安全缺陷修复单列 |
| M2 Rust 纯核心 | Cargo workspace、数据模型、匹配器/索引、状态机、回放 fixture、property/fuzz 测试 | `cargo fmt --check`、`cargo clippy --all-targets -- -D warnings`、`cargo test`；黄金用例与 Java 对齐、差异有解释 |
| M3 JNI 混合接入 | Android nativebridge、NDK/Cargo 打包、实验开关、Java fallback | JVM/仪器测试；ABI arm64-v8a、x86_64 验证（其余 ABI 按上游实际支持补齐），Android 8 最低版本保持；加载失败能回退 |
| M4 安全增强和规则 V2 | 确定性优先级、会话/窗口复核、反馈与可取消重试、规则校验及迁移 | 误点击场景和快速切换/锁屏/旋转测试全部通过；旧规则迁移可回滚 |
| M5 性能对照 | 原版 Java、优化 Java、Rust 混合 A/B/C，真机测试脚本与报告 | 按第5节指标做是否默认切 Rust 的决策；不要为了选择 Rust 而修改数据口径 |
| M6 工程化 | reproducible 工具链锁定、CI、构建说明、变更日志、用户版本兼容及依赖许可清单 | 可构建可回滚、文档齐全；实验 APK 由用户确认后再装机/公开发布 |

优先实现 M0-M2，小步提交，不直接从 M3 开始。当前只完成准备，不实施功能代码。

## 5. 测试与性能验收

1. **三组对照**：A 原版基线（锁定 commit）；B 优化后的 Java 实现（预编译规则、相同快照模型）；C Rust 混合实现（相同规则、数据和行为）。所有版同一 release 优化配置、同一真机、相同 App 版本和测试顺序，配对重复、冷/热启动分别记录；固定功耗测试的电量/温度/网络环境。若无真机只报告桌面 benchmark，不能推断实际安卓耗电。
2. **分层计时**：用 Android monotonic clock/Perfetto 记录事件接收、队列等待、节点提取（IPC）、JNI 编解码、匹配、动作派发与广告实际消失时间；报告 P50/P95/P99、成功率、漏检/误点击、重试次数、节点读取次数、待扫描队列峰值、GC/内存分配、进程 PSS、CPU time、耗电/唤醒、APK/ABI 大小。屏幕内容不得出现在正式性能日志里。
3. **功能回归**：无规则、有规则、不适用包、坐标不合法、页面切换、快速解锁、旧事件延迟回调、同一节点重复、屏幕旋转、分屏/悬浮窗/键盘、无障碍被关闭、进程重建、取消/超时。加入“匹配但未关闭广告”“错误点击导致跳转”等负用例；adb 脚本的输出与截图辅助人工判断，不依据日志宣称成功。涉及支付/登录/银行页面仅使用合成 UI 或经用户授权隔离测试数据；禁止自动确认敏感操作。
4. **基准目标（待 M0 修正，不是承诺）**：所有已有功能回归均通过；自动误点击测试为 0，真实测试不出现已知高风险误点击；大规则集匹配 microbenchmark 力求比优化 Java 快 2x，真机端到端 P95 不回退，在典型负载争取至少 10% 改善；若 JNI/快照引入超过收益、空闲耗电或常驻 PSS 明显上升，则不默认启用 Rust。报告实际置信范围或完整样本分布，避免只有平均值。
5. **可维护性**：核心脱离 Android SDK 做纯 Rust 测试；Java 测试覆盖 service/bridge/error/生命周期；单独模拟 host 断连、丢帧、无效 JNI 参数、空/损坏/超大规则。运行 Gradle existing `testDebugUnitTest` 与 `assembleDebug`，后续 CI 加入 lint、各 ABI、Rust fmt/clippy/test；保留上游 CI。测试签名仅限本地测试。

## 6. 工具链与工作流

现有项目：AGP 8.9.3、Gradle Wrapper 8.11.1、compileSdk/targetSdk 36、minSdk 26，上游 CI 使用 JDK 17。不要改变全局 Java 环境：项目内选择与 CI 一致的 JDK 17、Android SDK Platform 36 和兼容 NDK；Rust/NDK 版本在 M0 校验后锁定，采用官方 rustup 与 cargo-ndk（使用前核对实际工具版本与依赖）。PC 已有 Git/gh/adb，JAVA_HOME 指向 JDK 25；另发现 JDK 21。Rust、Android SDK/NDK 和 JDK 17 尚未确认可用。安装依赖、占用磁盘/下载量与实际手机连接均在 M0 确认，不在文档准备时安装或改变配置。

建议命令（工具安装、版本锁定完成后）：

```powershell
.\gradlew.bat testDebugUnitTest
.\gradlew.bat assembleDebug
cd rust
cargo fmt --check
cargo clippy --workspace --all-targets -- -D warnings
cargo test --workspace
```

Git：以 `rust-core-refactor` 为主开发分支，按 M0-M6 使用配套小分支/提交；不要 push 上游 master，不 force-push；保留原始 LICENSE/作者署名；第三方依赖审计及许可记录随代码提交。上游使用 `upstream`（zfdang），个人 Fork 使用 `origin`（MWT6433）。仅允许向个人 Fork 推送开发分支。不要输出凭据。

## 7. 开工顺序 / 判断标准

第一项工作是 M0：建立可重复构建与基准。在所有 M0 检查完成前不做 Rust 迁移。随后优先拆分 Java 热路径（M1），用同等算法测出 Rust 能改善的上限。只有对照结果证明净收益或测试/扩展性价值时，再扩大 Rust 的职责。目标是更可靠的自动化引擎，而不是单纯提高 Rust 代码比例。

参考：[Android JNI guidance](https://developer.android.com/ndk/guides/jni-tips) · [AccessibilityNodeInfo](https://developer.android.com/reference/android/view/accessibility/AccessibilityNodeInfo) · [基线 CI](https://github.com/zfdang/Android-Touch-Helper/actions/runs/39252631178)。
