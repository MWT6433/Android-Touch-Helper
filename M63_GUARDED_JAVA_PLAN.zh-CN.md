# M6.3 正式 Java 安全后端候选

## 目标和构建边界

- 默认普通 Java 构建目前仍保持兼容（生产 guard 候选开关默认 false），Rust 原样作为实验路径，M6.2 合并开关也默认关闭。此阶段构建、测试安全候选，不替换用户正式应用、不发布。
- `-Pm63ProductionGuard=true` 构建普通包 com.zfdang.touchhelper 的正式 Java 候选，不含 native matcher，不启用 M5 自动同意披露，不读取测试 fixture 规则，不使用一次性测试签名。普通候选仍需用户自己的正式发布签名，勿直接安装。
- `-Pm63ProductionGuard=true -Pm63Lab=true` 构建同一安全策略但强制只允许 com.zfdang.touchhelper.m0fixture 的独立实验包（com.zfdang.touchhelper.m0），使用明确区分的测试数字日志及一次性密钥。与正式模式的差别是只处理合成包及隔离配置；实验开关不向正式包传播。Rust active/shadow、M5 或事件合并不能与 M6.3 同时启用。

## 安全机制

1. 生产 guard 从原应用允许列表求交：原披露已同意、当前目标 package 精确一致、窗口 ID 与活动 root 一致、会话及前台 generation 未变化、未过期、屏幕交互且未锁、可见/启用/旋转与屏幕尺寸/边界。白名单、输入法、系统设置/SystemUI/自身/非受管应用拒绝；自定义规则不能覆盖排除条件。窗口变化和规则刷新会失效旧 generation。
2. 节点点击前刷新并重新匹配，Java ledger 仍限制同一组件最多 2 次动作和最小 500 ms 重试间隔；未真正通过校验不计新动作；成功后不盲目重放。父节点必须当前仍为同窗口真实可点击祖先，几何包含本身不是充分依据。禁用或失效的首个关键词候选不会自动吞掉后续安全有效节点。异常或不可读状态 fail-closed；额外回收当前处理中的节点。
3. 跨代际的积压和延迟全窗口回扫不再执行到新范围；锁屏唤醒延迟回扫绑定原始会话与 generation。旧坐标点击也绑定实际声明 Activity、精确包与窗口、单次触发，延时前捕获不可变 x/y。
4. 配置文件与键名不改动、不自动迁移。深复制 widget/position 规则。明确 ID / 文本 / description 仍保留旧的 OR 匹配和 onlyClick 标志；空 Activity 的 V1 节点规则可在当前精确包内用标识/文字继续匹配，但其绝对 Rect 备选匹配在运行时禁用；仅坐标/Rect 且无页面绑定的规则不执行，原数据保留，应重新采集明确页面规则。已绑定 Activity 的原坐标规则只尝试一次、无盲重试；若不是实际已声明的 Activity，保守拒绝。这些是有意的安全收紧，而不是修改用户自定义数据。
5. 原 M4/Rust fixture 隔离边界保留。正式安全候选只调用 Java 引擎；不再以 Rust 化比例为发布目标。

## 可复现验证

- 全量默认 JVM 回归 137 通过、3 项 M6.2 候选测试跳过、0 失败；启用正式 guard 编译开关的针对性 15/15：包含普通合法非 fixture 目标、实验包硬隔离、跨窗口/跨代际拒绝、父子重新挂载、禁用候选、白名单、真实已声明 Activity 的一次坐标点击及旧规则快照兼容。
- Python 18/18，包括之前隔离 runner 和当次新增 23 例全流程模拟。
- `scripts/build_m63.ps1` 生成 J-m63-formal-candidate.apk（普通包，未通过签名校验，尚未正式签名，勿安装）、J-m63-guard-lab.apk（fixture-only 实验包）及 fixture-m63.apk（包含新增禁用控件、干扰文本、粘滞按钮）。三个 release 构建均成功并检查包名、不含 libtouchhelper_jni.so；仅 lab 和 fixture 经测试签名校验。默认 Debug/Release 也均构建成功。

## 真机验收（须新的用户明确授权）

`scripts/run_m5_device.py --m63 --adb <adb> --serial <device> --aapt2 <aapt2> --apk-dir scripts/output/m63 --output <unique-json> --approved`

23 个合成用例：3 OFF + 两轮各 10 个普通/拥挤/组合/快速转场/无广告/晚出现目标 burst/无广告 burst/长干扰文本 decoy/禁用跳过 disabled/粘滞按钮 sticky，检测实际 Java 路由、所有负例不点、正常正例命中、sticky 仅 1–2 次尝试。监测启动注册、守护、恢复；同一设备单次本机任务、8 分钟宿主与 9 分钟设备硬截止。验证的是生产安全策略在 fixture 限制下的路径，不会验证真实第三方 App 的规则覆盖率、配置升级或实际功耗。

正式 app 的 V1 配置输入一致性、异常数据卫生、迁移/回滚及长时真实使用需进入 M6.4/M6.5 后再考虑把候选变成默认模式。

## 首测后的安全修订

真机首次验收在 sticky 用例发现 3 次点击，提前停止；手机已恢复。详细证据与修复见 M63_GUARDED_JAVA_REPORT.zh-CN.md。生产 guard 现额外限制整个 skip session 的节点与坐标动作总数最多 2 次，任意动作相隔至少 500 ms；节点几何变化不会重置预算，派发失败也不重放。此约束可能影响同一会话多个独立广告，需后续验证。未获得真机复测通过前，不得把候选切换为默认发布模式。
