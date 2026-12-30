# M2：独立 Rust 核心验收报告

日期：2026-12-30
基线：M1 `8a38d8fddc4d0c08e7c64a0e717ff7ddddd484e0`
分支：`rust-core-refactor`（用户 fork；不变更 upstream 或 master）

## 结论

M2 主机验收通过。Rust 核心与现有 Android 应用完全隔离。实现没有第三方 Rust 依赖、没有 unsafe、没有 JNI，也不读取设备、真实界面文字或用户配置。现有 APK 仍使用 M1 Java。手机没有连接/操作要求。

主要实现：

- `rust/core/src/matcher.rs`：不可变关键词快照，按 Java V1 UTF-16 长度、简单大小写、不可见字符、分隔符和原始优先级匹配；控件精确 ID/bounds 索引，描述/文字匹配仍保留原始规则优先级。
- `rust/core/src/session.rs`：分批 BFS 候选选择，控件优先于关键词，session/window/generation/rule version 与 ticket 绑定；延迟回调拒绝、取消、过期、重复 token、500ms 重试间隔及两次尝试预算。
- 真实 Java oracle、Rust 纯逻辑测试和无 Android 的主机基准。详见 [Rust 核心说明](rust/README.zh-CN.md)。

## 验证

| 项目 | 结果 |
|---|---|
| Rust 1.101.0 / GNU x86_64 Windows，JDK 17 | 实测工具链 |
| `cargo fmt --all --check` | PASS |
| `cargo clippy --workspace --all-targets --locked --offline -- -D warnings` | PASS |
| `cargo test --workspace --locked --offline` | 24 passed，0 failed（8 matcher + 16 session） |
| Java 真实 M1 源码对照 | 30,832/30,832 一致：14,832 keyword（含 2,832 全部非恒等简单大小写映射双向用例）、4,000 composite、12,000 widget |
| 状态回放 | 上述 Rust 测试中含 5,000 轮快速会话切换/延迟回调及 2,000 轮随机 BFS 分批优先级回放，均通过 |
| 原 Android 工程 Gradle 入口 | BUILD SUCCESSFUL，JUnit 缓存结果 92/92、0 failure；Debug/Release APK 均生成（现有 Java/Gradle 源文件未改，testDebugUnitTest 为 UP-TO-DATE） |
| 手机/真实 app/耗电 | 本阶段未测试、未操作 |

本轮 Windows 工具链安装在既有 Android 开发工具专用目录，使用官方 rustup 独立 CARGO_HOME/RUSTUP_HOME，不修改用户全局 PATH。库可在同样支持 Rust 的其他平台构建；本轮没有 Linux、arm64 或 Android ABI 的实测。

## 同机匹配 microbenchmark（M1 Java vs M2 Rust）

复用 M0/M1 256 节点 fixture；每种规则规模 3 次独立进程、每次 20 次 warm-up + 50 次采样，共 150 次。Java/Rust 交替运行；命中数/规则身份核查一致（keyword 48，widget ID 16）。编译规则快照不在计时内，Java M1 的 widget 仍为原来的线性规则遍历，Rust 的 widget 已预索引。

| 类型 / 规则数 | Java P50 ms | Rust P50 ms | P50 倍数 | Java P95 ms | Rust P95 ms |
|---|---:|---:|---:|---:|---:|
| keyword 1 | 0.6654 | 0.0456 | 14.59× | 1.5105 | 0.0504 |
| keyword 8 | 0.4391 | 0.0523 | 8.40× | 0.5582 | 0.0822 |
| keyword 32 | 0.7170 | 0.1136 | 6.31× | 1.0378 | 0.1235 |
| keyword 128 | 2.2403 | 0.4509 | 4.97× | 3.1197 | 0.5640 |
| widget ID 1 | 0.0219 | 0.0045 | 4.87× | 0.0357 | 0.0062 |
| widget ID 16 | 0.0691 | 0.0046 | 15.02× | 0.1279 | 0.0047 |
| widget ID 128 | 0.0781 | 0.0046 | 16.98× | 0.0875 | 0.0090 |
| widget ID 1024 | 0.4131 | 0.0046 | 89.80× | 0.6074 | 0.0082 |

[完整原始采样和 SHA256](scripts/benchmarks/baselines/rust-m2-host-2026-12-30.json)。

解释：关键词收益来自一次大小写归一化、较便宜的字符串扫描与预计算长度，而非语言本身的固定倍率。控件规则大规模加速主要是算法改为精确索引；带大量描述/文本包含规则的场景仍需要按序检查。首个 Java case 有 JIT 热身和平台计时扰动（1 条规则反而比 8 条慢），不将 14.59× 当作稳定单规则结论。两轮完整基准 128 条关键词 P50 约 4.97–5.46×，1024 条精确 ID 约 89.8–98.1×。

没有结果能证明全机同倍率提速或电池改善：这里没有 Android Binder 取节点、JNI 编解码、实际动作、分配/GC/常驻 PSS、端到端延迟。状态机运行时间也未计入本 matcher 微基准。下一阶段必须测批量 JNI 代价。

## 风险与进入 M3 的条件

- 仍以 M1 Java 为生产默认；M3 单独引入 feature flag 和可恢复 Java fallback。真实 ART Unicode 版本、未配对 UTF-16 surrogate、Java/Android 其余行为与 Rust 的差异要验证，禁止静默替换字符。
- M2 明确保留 V1 规则含义，包括导入零宽字符-only keyword 的既有短文本匹配缺陷，避免迁移时悄悄改变行为。M4 通过版本化规则校验、迁移、回归修复；启用实验后端前须有安全拒绝机制。
- JNI 适配必须绑定并复核 live window、package、generation、不可变规则版本、geometry 和匹配目标；任何待决节点丢失、过期/取消、返回值或初始化异常都不能造成新会话误动作。Android Java 保留节点生命周期、权限和实际点击。
- M3 验证 arm64-v8a / x86_64、minSdk、native loading failure、错误与 JNI 转换上限；M5 再对照优化后的 Java 做真机实测。M2 的通过不是同意开启 Rust 默认路径。
