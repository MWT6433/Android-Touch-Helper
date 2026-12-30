# M3 JNI 批量桥接与隔离真机验收

日期：2026-12-30；基线 M2 `4d37f889997084d038b6806d2718948ace9b6490`；fork 分支 `rust-core-refactor`。

## 结论

M3 JNI 主机、双 ABI 构建及真实 ARM64 Android 16 合成 instrumentation 验收通过。**默认 APK 不打包 Rust，也不调用 JNI**。显式实验构建为 shadow-only：Java 负责所有实际动作；Rust 批量计算候选索引并和 Java 核对，结果差异隔离本进程后续实验。M2 Rust state machine 尚不参与 Android 实际调度，进入 M4 前不能启用 Rust 点击。

JNI 协议 ABI 2 以严格 UTF-8 / little-endian byte[] 传输规则和快照，限长/限批/限句柄；规则快照不可变；native handle 是单调 ID，不是裸指针；过期、无效 ID、解析错误、异常、缺库/版本不符全部走 Java fallback。Rust 侧无自写 unsafe 操作，仅四个 JNI 导出属性的 scoped lint 允许。实际 Android 启用时通过 32 节点批次做 shadow 对照，未将 native 结果接入动作路径。

## 真机发现及修复

最初 JDK 17 PC 的 12,800 个节点 JNI 对照成功，但是实际 Android 首次 instrumentation 的 parity group 0 失败（生命周期与计时通过）。不将这次失败删除或计为通过。诊断复测保留了数据：

- ART 对补充平面 Deseret 字母 U+10400 / U+10428 的 `regionMatches(true,...)` 不做 JDK 17 式大小写合并；最初 Rust 固定 JDK 表使一个复合匹配返回第 4 条规则而真实 ART 返回第 6 条。
- ART/ICU 把 U+0085 视为该 Java 正则的分隔符；JDK 默认 `\\s` 与固定 M2 profile 不移除它。
- 修复不改变 M1 Java 语义：Java runtime profile 运行时生成 BMP separator 集合、探测 supplementary case folding 语义、生成并校验 Character 简单折叠映射；Rust ABI 2 解析并验证该 profile。不支持/无法表示的 profile、未配对 surrogate、非法长度及格式均走 Java。M2 原固定 JDK profile 仍保留且对照通过。
- 复测 **3/3 instrumented tests 通过**，5,120 节点实际 ART 与 Rust JNI 三种索引零差异，300 次句柄创建/关闭、无效 ID、重复关闭、乱码/超限 fallback 均通过。原版安装及无障碍设置未改变；每次均独立安装并卸载 `com.zfdang.touchhelper.m3lab` 与 `.m3lab.test`，没有启用/切换服务、操作屏幕或读取真实界面。

原始记录：[首次失败](scripts/device-benchmark/baselines/m3-jni-device-initial-2026-12-30.json) · [定位复测](scripts/device-benchmark/baselines/m3-jni-device-diagnostic-2026-12-30.json) · [最终成功](scripts/device-benchmark/baselines/m3-jni-device-2026-12-30.json)。

## 验证总览

| 项目 | 结果 |
|---|---|
| Rust fmt / clippy --all-targets -D warnings | PASS |
| Rust workspace test | 30/30（25 core + 5 JNI，协议突变/截断 20,000 轮、状态回放） |
| M2 default JDK profile 对照 | 30,832/30,832 |
| Windows JDK17 release DLL，-Xcheck:jni | 12,800 JNI 节点一致、1,000 句柄生命周期、8,000 并发 evaluate/close 调用；缺库和错误回退均通过 |
| 常规 APK JVM / shadow APK JVM |各 100/100，Debug/Release 构建成功 |
| Android NDK 28.2.13676358（r28c） | arm64-v8a、x86_64，API 26 链接、4 个 JNI symbols、ELF LOAD alignment >=16KiB |
| 最终 APK 核验 | 正常 Debug/Release 不含 .so；实验包两个 ABI；R8 后准确 Java native class/method 名称，ZIP 16KiB 对齐 PASS |
| 三星 SM-S9180 / Android 16 / arm64 | 实际 JNI 3/3、5,120 节点一致、300 真机生命周期 |
| x86_64 Android runtime、Android 8 设备、实际 UI shadow | 本阶段未运行（API 26 仅编译连接检查）；不可当作已通过 |

最终正常 Release 为 2,002,235 B，双 ABI 实验 Release 为 3,170,870 B；arm64 .so 589,800 B，x86_64 .so 557,712 B。普通 APK 不承担这部分原生库体积。

[主机原始 JNI 对照/benchmark](scripts/benchmarks/baselines/m3-jni-host-2026-12-30.json) · [APK 二进制验证](scripts/benchmarks/baselines/m3-apk-verification-2026-12-30.json)。

## JNI 性能：匹配 256 节点、同时查 keyword 和 widget/composite

M3 工作负载与 M2 纯 matcher 不同：每节点返回三种规则索引，Java reference 同样构造索引结果。PC JDK 17 三轮，每种情形 300 次取 P50，JNI full 含 Java 编码、JNI 数组拷贝、Rust matching、响应解码；prepacked 则复用已编码请求，仍包含 JNI 与回复读取。两边的 rule snapshot 编译不计时。

| 关键词 / 控件规则 | 每批节点 | Java P50 ms | JNI full P50 ms | JNI prepacked P50 ms | full 倍数 |
|---|---:|---:|---:|---:|---:|
| 8 / 16 | 1 | 0.5245 | 0.8378 | 0.3889 | 0.63× |
| 8 / 16 | 32 | 0.1546 | 0.1580 | 0.0823 | 0.98× |
| 8 / 16 | 64 | 0.1869 | 0.1490 | 0.0801 | 1.25× |
| 128 / 128 | 32 | 1.4887 | 0.6031 | 0.5279 | 2.47× |
| 128 / 1024 | 1 | 1.9874 | 0.7544 | 0.6449 | 2.63× |
| 128 / 1024 | 32 | 1.9460 | 0.6070 | 0.5825 | 3.21× |
| 128 / 1024 | 64 | 1.9840 | 0.5978 | 0.6578 | 3.32× |

小规则 + 单节点频繁调用反而慢；32/64 节点批次消除一部分 JNI 固定开销。同等小规则下，prepacked 与 full 差异提示序列化/分配很重要。prepacked 与 full 不同采样/热身轮，不能把两者 P50 差逐项当精确单次 JNI 开销。

真机 Android 16 隔离 **Debug instrumentation** / Rust Release：50 次 warm-up、50 次采样，合成值，仅同次试验内比较：

| 关键词 / 控件规则 | 每批节点 | ART Java P50 ms | JNI full P50 ms | 倍数 |
|---|---:|---:|---:|---:|
| 8 / 16 | 1 | 3.5194 | 1.5516 | 2.27× |
| 8 / 16 | 32 | 3.1719 | 0.7338 | 4.32× |
| 8 / 16 | 64 | 3.1546 | 0.7245 | 4.35× |
| 128 / 1024 | 1 | 23.7644 | 1.8860 | 12.60× |
| 128 / 1024 | 32 | 23.6526 | 1.3353 | 17.71× |
| 128 / 1024 | 64 | 23.6346 | 1.3545 | 17.45× |

**不把 Debug ART 与 native Release 的倍率等同生产 Release 或真实应用加速。** 大控件集收益主要来自精确索引，Java reference 输出原始索引额外涉及检索；当前 shadow 双算和额外快照本身增加开销。实际 Binder 取节点、rule 初始化/handle 复用、Java action 重检、功耗、常驻内存、真实广告关闭等待时间均未测量。M4/M5 根据功能和真实性能选择分批粒度、缓存规则、减少转换或小规则走 Java。

## 下一阶段

M4：明确 session/window/generation 与当前规则版本，Rust M2 state machine 接入的安全协议、实时目标验证、符号/native loading fallback、手动禁用与规则迁移；shadow 对照不意味着已有 native click 路径。M5 使用隔离真实 Release A/B/C 整体测量再决定是否默认启用。

[构建和调试入口](rust/jni-bridge/README.zh-CN.md)。
