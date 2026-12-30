# M4：Rust 活动决策、安全约束和 V2 迁移预览

2026-12-31 · 开发分支 `rust-core-refactor` · **PC 与隔离真机受控安全验证通过；V2 仍是预览。**

## 1. 实际改动

- M3 的 JNI 只是 shadow 比对；M4 将纯 Rust `Engine` 连接到 Android 扫描器。实验路径每批 16 个节点，Rust 有状态地返回候选票据、来源批次/节点、规则索引和动作模式。Java 通过确认、拒绝、动作反馈及取消协议与状态机通信。Rust 不持有 Android 对象，不执行触摸。
- ABI 2 追加 `nativeSession`，原 M3 消息及规则编码保持兼容。每个有界句柄持有 immutable 规则及 mutex 保护的 Engine；同一会话/前台世代/窗口/规则快照复用句柄；关闭/重建时旧票据无效。
- Java 是最后一道强制边界：提交时重复确认会话/世代、当前前台包/窗口、规则匹配、节点 refresh / 启用 / 可见性、完整屏幕边界和旋转。锁屏、熄屏、切换窗口、设置变更和超时均阻止旧候选。真实系统仍有不可完全消除的 Binder 检查与动作间竞态，必须通过合成真机回归。
- Java 账本限制每控件最多两次、间隔至少 500 ms。先预留预算再调用 Android，避免异常时误重放；一次 ACTION_CLICK 被拒绝后不立即补一个手势，可信的可点击父级必须同包同窗口且覆盖子节点。报告 Issued 仅表示动作请求，不代表广告消失。
- V1 实验安全差异：确定性 widget 优先级（ID、文字、描述、位置，再用稳定字典序；非手势优先于完全相同选择器的手势规则）；过滤空/仅不可见/分隔符关键词、错包/错 Activity 控件；无明确 Activity 的旧坐标规则不执行，绑定包及 Activity 的坐标规则只尝试一次。正常 Java 构建保留原 V1 行为。
- Native 初始化失败走受同等限制的 Java；动作之前 JNI 中途失败从新鲜根节点回退，可能已经发出动作时不重放该轮，下一轮改用 Java。节点保留表、队列和回退遍历均有 2,048 节点预算，JNI 仍有 1 MiB/256 节点/32 句柄限制。M4 目前选择安全优先，尚未以真机数据证明开销更低。
- `-PrustActiveEnabled=true` 需显式双 ABI libs、与 shadow 互斥；固定实验包名 `com.zfdang.touchhelper.m0`，guard 只允许合成 fixture 包。普通 APK 默认 Java、新状态 JNI 不被开启、不携带原生库。未修改设备原版安装或真实规则。

## 2. V2 规格预览（未自动启用）

`RuleV2` 是当前 Java 侧独立的版本化 schema 编译器/迁移预览（不是生产 Settings 的替代品）。字段：`schema: 2`，每条规则包含 id/包/可选 Activity/数值 priority/gestureOnly/selector，按 priority 降序、id 升序确定排序；支持 all/any/not、exact/contains、受限正则、精确 bounds 和最多 5 层祖先。NOT 或 ancestor 不能单独授权点击。正则拒绝组、回溯引用、分支、嵌套量词；仅简单 literal、点、一个 dot-star 以及锚点。限制 1 MiB、4096 条规则、8 层选择器、每规则 256 项；严格 JSON、重复键和未知字段拒绝。逐条迁移诊断，原 V1 widget JSON 字符串原样保留可回滚。V1 widget OR 条件映射为 V2 any，不自动提升全局关键词或坐标规则。

示例：

```json
{"schema":2,"rules":[{"id":"skip-demo","package":"demo.app","activity":"demo.app.Splash",
"priority":100,"gestureOnly":false,"selector":{"all":[
{"field":"id","op":"exact","value":"demo.app:id/skip"},
{"not":{"field":"text","op":"contains","value":"payment"}}]}}]}
```

V2 尚未接进用户编辑界面/SharedPreferences 或 Rust 活动路径；这一步需要继续完成 V2 JNI 编译执行、真实规则迁移审核和版本切换，不能把预览通过宣称为已替换 V1。M4 实际决策仍是安全过滤后的 V1。

## 3. 验证

| 项目 | 结果 |
|---|---|
| Rust fmt/clippy（workspace / all targets） | 通过 |
| Rust 单测 | 31/31（含非法 wire、取消、过期、陈旧票据、随机状态回放） |
| M2 Java 金标准 | 30,832/30,832，无差异 |
| M3 真实 Windows JNI 回归 | 12,800 节点，1,000 生命周期，8,000 并发调用，缺库 fallback 正常 |
| M4 真实 Windows JNI 状态机 | 20/20，`-Xcheck:jni` 正常 |
| Java/Robolectric | 109/109，包含 V2 schema/优先级/迁移、旧窗口/错包/禁用/超时/旋转拒绝 |
| ARM64/x86_64 | API 26 NDK 链接成功；Debug/Release 的 5 JNI 导出名、R8 方法名、16KiB ELF/APK 对齐全部通过 |
| Android 真机受控 UI 与 JNI | Android 16 / ARM64 JNI 2/2；37 轮合成场景，0 误点，普通 11/12 成功；已还原服务与清理三包 |
| 端到端性能、功耗、公开发布 | 未进行，M5/M6 范围 |

APK 实测：普通 Release 2,002,131 B，实验双 ABI Release 3,255,850 B，ARM64 623,672 B，x86_64 593,536 B。完整校验记录：`scripts/benchmarks/baselines/m4-apk-verification-2026-12-31.json`。

JSON：`scripts/benchmarks/baselines/m4-jni-host-2026-12-31.json` 和 `m4-m3-host-regression-2026-12-31.json`（M3 兼容验证额外 microbenchmark 仅一次采样组，非 M4 端到端性能）。

### 真机验收补充（2026-12-31）

- 设备 SM-S9180 / Android 16 / SDK 36 / ARM64。用户当次授权后，隔离 debug 版与合成 fixture 的测试已运行完成。
- 首次 JNI 状态机用例通过，但 fixture 准备用例现场发现旧版 SkipAdRules.parseKeywords 使用 JDK inline (?U)，Android ICU 不支持，会抛 PatternSyntaxException。两次诊断失败均已完整恢复与清理，未执行点击。将分词正则换成 Unicode White_Space 显式字符集（Z + U+0009..000D + U+0085），加入 JDK/ART 回归；修复后 2/2 instrumentation 通过，全量 JVM 109/109，正常与 Rust Debug/Release APK 双 ABI/16KiB 验证通过。不改原手机安装。
- 37 轮原始数据：4 轮 OFF 对照（三普通超时，一 50ms 主动跳转）；33 轮 ON 测试。普通 11/12 成功（首轮漏检超时，保留），成功中位数 257ms，136–384ms；复合关键词 5/5；粘滞界面 2/2 正常超时（各有 1 次点击，不计为跳过成功）；诱饵 2/2 未点击；无广告 3/3 未点击；250ms 切换 4/4 在跳转前命中；50ms 快切换 5/5 主动跳转，无旧点击。所有 37 轮 wrong=0。
- 合成服务 PID 的最后日志中保留了 4 条确定的 Rust 候选动作发出标记，可证实 Rust 真实接管，但现有日志统计不是逐轮路由审计，不能确定所有点击 Native/Java 占比，也不有 Rust 全程接管的结论。M5 需增加单轮路由计数与冷/热受控性能对比。Debug 版合成用例耗时不等于生产性能提升。
- 恢复确认：原无障碍服务启用状态恢复，另外 3 个服务保持不变，APP/TEST/FIXTURE 三个临时包已删除，原安装保留。
- 原始记录：`scripts/device-benchmark/baselines/m4-active-device-2026-12-31*.json`，含 initial/diagnostic 失败报告，fixture 和 fast_transition 原始样本与最终清理状态。真机锁屏/旋转交互仍未独立实测，桌面负用例通过。

## 4. 可复现入口

先使用 M3 固定的 JDK 17、NDK r28c、Rust 工具链和 Gradle cache。Windows：

```powershell
cd rust
cargo fmt --all --check
cargo clippy --workspace --all-targets --locked --offline -- -D warnings
cargo test --workspace --locked --offline
cargo build -p touchhelper-jni --release --locked --offline
cd ..
py -3 scripts/run_m4_host.py --java-home $env:JAVA_HOME --library-dir rust/target/release --output scripts/output/m4-host.json
.\gradlew.bat --offline testDebugUnitTest assembleDebug assembleRelease
.\scripts\build_m3_native.ps1 -Ndk "$env:ANDROID_HOME\ndk\28.2.13676358"
$lib=(Resolve-Path scripts/output/m3-jniLibs).Path
.\gradlew.bat --offline -PrustNativeDir="$lib" -PrustActiveEnabled=true assembleDebug assembleRelease assembleDebugAndroidTest
```

真机脚本 `scripts/run_m4_device.py` 接收 adb、serial、aapt2、实验 debug app APK、instrumentation APK、合成 fixture APK、output；必须用户本阶段明确同意才传 `--approved`。检查三包名与未安装条件，独立测试设置，使用既有 M0 synthetic 场景验证正常/复合/粘滞/诱饵/无广告/250ms 及 50ms 快速切换，同时检查 Rust 实际动作日志；finally 恢复原无障碍设置并卸载本次临时包。不得覆盖用户真实安装。锁屏和旋转真实设备交互、实际 app 成功率/功耗仍需独立验证。
