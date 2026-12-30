# touchhelper-core (M2)

Android-Touch-Helper 的独立 Rust 核心。M2 核心保持独立且无第三方 Rust crate。M3 已添加独立 JNI bridge crate，但默认 Android 端仍然使用 Java。详细构建和 shadow 实验见 [M3 JNI 说明](jni-bridge/README.zh-CN.md)。首次构建整个 workspace 需要 cargo fetch；仅 core 不需要 Android SDK 或 JNI。

## 入口

```sh
cd rust
cargo fmt --all --check
cargo clippy -p touchhelper-core --all-targets --locked --offline -- -D warnings
cargo test -p touchhelper-core --locked --offline
cargo bench --locked --offline --bench matcher
```

真实 Java M1 对照（JDK 17 + Python 3 + Cargo；测试 Rect 是 host-only 值类型，不会进入 APK）：

```sh
python scripts/run_m2_parity.py --java-home <JDK17>
python scripts/run_m2_benchmark.py --java-home <JDK17> --sdk-root <AndroidSDK> --output scripts/output/m2-bench.json
```

第二条需要 Android 36 android.jar，因为沿用 M0/M1 的 Java 基准入口。三轮交替 Java/Rust；每轮 20 次 warm-up、50 次测量，基准编译规则快照在计时之外。输出包含每个原始采样、版本、源文件哈希。Rust 单独运行基准不需要 SDK。

## 模块与边界

- `matcher::Keywords`: 不可变规则快照，保持用户规则顺序优先，支持 text/description 与子节点合成。使用 UTF-16 长度而非 UTF-8 字节数，删除 Java V1 定义的不可见字符和分隔符。命中返回原始规则索引，不返回实际执行指令。
- `matcher::Widgets`: 对精确 ID 和有效 bounds 建索引，保留原始规则顺序；较早的描述/文字包含匹配仍然可以胜过较晚的 ID/bounds。空值、空字段、无效矩形遵循 Java V1 语义。
- `java_fold.rs`: 从 JDK 17 Character.toLowerCase(toUpperCase(cp)) 生成的非恒等 Unicode 映射表，ASCII 走快路径；对 Java 源码调用的 regionMatches/equalsIgnoreCase 做主机对照。通过 `python scripts/run_m2_parity.py --java-home <JDK17> --regenerate-fold` 重生成。普通运行会验证表未漂移。Rust 字符串只能表示合法 UTF-8；未配对 UTF-16 surrogate 及 Android Unicode 版本差异是 M3 fallback/兼容性测试项目，不能在 JNI 转换中静默替换。
- `session::Engine`: 单所有者同步纯逻辑状态机，调用方提供单调毫秒时钟，无线程、I/O、系统调用。每个前台会话绑定 session、package、window、foreground generation、rule version；新 session 递增并清除旧 attempt。NodeRef 仅在 session/batch 内有效；ticket 不复用。重复或过旧 batch、错误上下文、过期、取消和错位动作回调均无正常动作输出。
- V1 扫描仍遵循 BFS；启用控件规则时先暂存首个关键词候选，整棵树无控件命中才释放；控件动作被拒绝时可继续扫描未消费 suffix。相同 class、view ID、bounds 在 500ms 后最多尝试第二次，第二次为 gesture intent；只有已发出的动作计数。控件第二次发出后本 session 禁用控件规则。会话内最多 256 节点/批、65,536 节点/扫描、4096 个已点击 key；输入超批次/扫描预算或重复 token 取消，多余 key 不再发出候选。

```text
Idle -> Scanning -> Candidate -> AwaitActionResult -> Scanning
                 ^       |              |
                 +-------+--------------+  refuse / issued
Scanning -> Completed
active -> Cancelled / Expired
new generation -> Scanning (invalidate old tokens/tickets)
```

## 未来适配器的约束（M3，不是本阶段已完成项）

1. Java 负责 Android 权限、BFS 和节点生命周期、活动窗口、线程调度、实时节点校验、点击动作、parent fallback 及坐标安全；Rust 不持有 AccessibilityNodeInfo。
2. 固定规则版本与不可变快照；相同版本不能替换内容。Java 实时获取当前 Context，切换 app/window、注销、屏幕关闭、配置变更立即取消或开始新 generation。不要把旧 Context 当作当前值重放。
3. 维持 batch token 到 Java 节点的映射；延迟关键词可能引用之前批次。必须能定位/刷新并复核当前目标，否则拒绝或降级。Rust 候选只表示逻辑命中，不表示已经发出点击，也不保证广告已消失。
4. Refused widget 后恢复剩余 BFS suffix，使用新 batch id；最后一批被提前截断时用空的 final batch 释放合法的延迟关键词候选。已发出动作终止当前扫描。不会因 Rust 结果而跳过 Java 原有的祖先、可见性、package、bounds 和用户配置检查。
5. Java V1 的 invisible-only 规则（导入数据可能包含只有零宽字符的非空 keyword）有异常的短文字匹配行为，本阶段保留并测试而不偷偷改语义。M4 做配置校验/迁移防止该类规则；在启用 Rust 之前仍以 Java fallback、安全拒绝为准。规则解析仍由 Settings/Java 完成，V2 schema 与 payload/字符串大小预算留给 M3/M4。
6. 本阶段测试为主机 Java 17 与 Rust 对照及合成状态回放，不宣称 Android ART 完全等价、真实 UI 误点击率、电量收益或 JNI 已安全。M3 默认关闭原生后端，先做批量转换、异常回退、ABI 验证；M5 再进行真机实际收益评估。

源码沿用仓库 MIT 许可证。