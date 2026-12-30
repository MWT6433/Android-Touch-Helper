# M5：A/B/C Release 真机性能对照

2026-12-31 · Samsung SM-S9180 / Android 16 · **M5 受控对照完成至可作发布决策；复测最后一项因 PC 连接中断缺失。手机已人工核验恢复。**

## 1. 决策

**默认继续用 Java，Rust 保留为实验后端。** 现阶段没有证据证明真实 Android 端到端加速或更省电。Rust 的纯匹配和跨语言批处理在大规则集有收益，但 Android 树提取、前台/窗口/节点复核、JNI 编码和触发时机仍主导总时延。V2 的迁移预览尚未生产接入；M6 不应将实验后端直接改为正式默认或宣称节能。

## 2. 设计与边界

- A：上游固定 commit d896dc13954cdeaf7f6a71e6201cc01f9e751b77，单独 detached worktree。只改实验 package id、测试专用同意/关闭 toast、fixture 限制；原有匹配/点击路径不变。
- B：优化 Java，使用与 C 同样的 M4 LiveTarget、规则过滤、动作确认、尝试预算；不载入 Rust。C：活动 Rust 决策、Java 执行复核、失败回退。三者同样 release 构建、测试签名、默认一条关键词、统一 APK 实验包名（按块交替安装并卸载），仅操作合成 fixture。
- 合成场景 normal/crowded（64 个可见中性标签，目标在末尾）/composite/fast_transition（50ms）/noad。设备侧自绘制到实际广告消失；成功必须真实点击，不能由日志宣告。每轮随机场景次序相同；A/B/C 拉丁方顺序。每块重装/启动实验 app，第一条 normal 是初次服务扫描（不是完整冷启动）；后续同一服务进程。测试不读取或点击真实第三方应用。
- 只对实验 B、C 记录数字指标：每试次按设备 elapsedRealtime 窗口匹配日志，区分 Rust / Java / fallback 的实际动作请求，并记录扫描节点、批次、微秒时长、JNI evaluate、规则/会话 prepare。A 无内部指标。B/C 日志自身也有开销；C 扫描计时截至退出处理、其最终回收在指标打印之后，B 计时含 Java 遍历回收；不能当作完全同口径的端到端速度。动作 timing 是 Java 端确认/发出请求，不等于真实界面消失。
- PSS 为每块结尾的快照；CPU 仅记录 /proc/<PID>/stat 增量 ticks，未换算为功耗。USB 供电且短测非固定温度，不能推断实际耗电。修正版复测温度约 31.7–32.8℃（电池温度，不是 CPU 结温）。样本量小，只报告中位数及范围，不把 P95/P99 当作可靠结论。

## 3. 初测：发现真实 Release 兼容缺陷

第一次 OFF 对照通过，但新装未启动的实验包无法立即启用服务，自动清理成功；修正为先启动并等待设置生效。

初次正式 3×3 块，63 ON + 3 OFF = 66 样本，0 误点，原服务及临时包清理通过。A、B、C 路由数据：

|初测|A 原版|B 优化安全 Java|C **未进入 Rust，不可用于 Rust 性能比较**|
|---|---:|---:|---:|
|正向成功|15/15|13/15|15/15|
|普通成功中位延迟|120.5ms|135ms|175.5ms|
|密集成功中位延迟|166.5ms|208ms|201ms|
|复合成功中位延迟|180ms|170ms|171ms|
|路由动作标记|未插桩|Java 13|fallback 15 / Rust 0|
|块尾 PSS 中位数|46.4 MiB|45.1 MiB|53.2 MiB|
|每块 CPU ticks 中位数|24|27|31|

C 21 次初始化均未成功（prep 21，成功 0）。确认原版 Release DEX：R8 将常量补充字符上的 String.equalsIgnoreCase 比较折叠为 true（DEX 比较常量），ART 的 regionMatches 在该 Android 16 实机上为 false，导致此前 M3 的兼容性自检每次失败，M4 debug 的成功并不能担保 Release。修复：使用运行时 volatile codepoint 构造探针字符串，保留 ART 运行时比较；另增加有限枚举初始化失败原因、路由和数字计时日志，不写屏幕文本。修复 C Release DEX 已实查恢复 Character.toChars + String.equalsIgnoreCase 调用，原 C/修正 C APK 均保留对应 SHA-256。

## 4. 修复后平衡短测（真实 Rust）

顺序 CAB、ABC、BCA；每块 4 场景，计划 36 ON + 3 OFF（39）；完成 35 ON + 3 OFF = **38/39**，连接中断前最后一个 A composite 未取得结果。所有 38 个已记录样本 **wrong=0**，8 个完整块，A 的最后块只有 3/4，保留原始中断状态，不补造数据。后续独立核验恢复。

|修正短测|A 原版|B 安全 Java|C 真正 Rust|
|---|---:|---:|---:|
|实际 ON 样本|11|12|12|
|正向真实跳过|8/8|9/9|8/9|
|普通初次扫描成功中位数（范围）|129 (95–150)ms|432 (358–489)ms|453 (130–1103)ms|
|密集成功中位数（范围）|161 (159–225)ms|217 (212–257)ms|347 (222–437)ms|
|复合成功中位数（范围）|97.5 (96–99)ms，n=2|169 (127–178)ms|150.5 (125–176)ms，2/3 成功|
|50ms 快切无旧点击|3/3|3/3|3/3|
|真实发出动作路由|未插桩|Java 9 / 9|Rust 8 / 8，fallback 0|
|扫描处理时长中位数（范围）|未插桩|3.053 (1.595–163.628)ms，43 次|2.716 (0.528–94.329)ms，45 次|
|Java 动作调用链中位数|未插桩|20.162ms|14.409ms|
|块尾 PSS 中位数（完整块）|47.2 MiB（2 块）|45.9 MiB（3 块）|46.8 MiB（3 块）|
|CPU ticks 中位数（完整块）|15（2 块）|23（3 块）|24（3 块）|

C 26/26 prepare 成功（中位 0.434ms，含首次运行时配置初始化），45 次 native batch，JNI evaluate 累计 6.107ms；所有已观察的 C 发出动作均来自 Rust（8 个对应 8 次真正成功，没有遗漏 route marker），没有 fallback。复合第 2 轮一次 timeout 不算成功，也不应以成功中位数掩盖。C 相对 B 普通成功中位数约慢 4.9%，密集约慢 59.9%；内部扫描中位数约少 11% 但并非完整链路及严格同口径。冷启动长尾（1103ms）不可忽略，三轮只适用于方向性判断。A 新的一轮 composite 缺失，复合样本不等量。

修正版端到端仍未显示确定的净收益；0 误点只代表这些合成场景，未覆盖真实应用、锁屏/旋转真机现场、Android 8/x86 真机、长时运行及电池。下一阶段以安全为先，保留 Java 默认，可继续做小规则快路径、减少重复 Binder 查询、复用规则句柄、异步调度与 V2 接入；无需追求 Rust 比例而牺牲延迟和稳定性。

## 5. 主机回归及真机恢复

- 31 Rust 测试沿用 M4（Rust 源码本阶段未改）；109/109 Android JVM，正常 Debug/Release 构建通过。
- Windows 实际 JNI 12,800 节点对齐、1,000 生命周期、8,000 并发调用，缺库回退正常；M4 状态机 20/20，-Xcheck:jni；M5 Python 解析/区分动作与成功 2/2。
- M5 初始基准与校正 APK 同一签名策略，二者 release、非 debuggable；C 修正签名 APK SHA256 54fd4f2ff80c337c305172d33ddcfaad9d81e55d2195b5d1b010c0594a8aa940。
- 第二轮因用户电脑连接通道中断，Python 进程已结束但原服务未自动复位。重新接入后用户已授权的手动恢复成功：原 app 仍安装并重新启用原无障碍服务，另 3 个服务核验不变；两个临时 app 均已卸载。单独记录恢复结果，不更改原始 38 条数据或把 benchmark 标为完整。M6 需要增加独立于连接进程的恢复 watchdog/断连时安全回收策略。

## 6. 复现实验

固定工具链，运行 `scripts/build_m5.ps1`（仅本地 Release 测试签名，输出目录不得覆盖；依赖 M3 双 ABI nativeLibs）。`scripts/run_m5_device.py` 必须获得当次隔离真机授权后传 `--approved`，默认跑 66 个样本；修正短测传 `--corrected`（使用 C-active-rust-fixed.apk，39 个样本）。若再次中断先恢复原服务再讨论是否补测。不要使用生产签名或真实个人屏幕。报告：

- `scripts/device-benchmark/baselines/m5-abc-initial-2026-12-31.json`：首次准备中断。
- `scripts/device-benchmark/baselines/m5-abc-2026-12-31.json`：66 轮完整但原 C 为 fallback。
- `scripts/device-benchmark/baselines/m5-abc-corrected-2026-12-31.json`：修正后 38/39，保留原始中断记录。
- `scripts/device-benchmark/baselines/m5-recovery-2026-12-31.json`：独立恢复核验。
- `scripts/benchmarks/baselines/m5-m3-host-regression-2026-12-31.json`、`m5-m4-host-regression-2026-12-31.json`：JNI 兼容与微基准回归；不是实际手机端到端性能。
