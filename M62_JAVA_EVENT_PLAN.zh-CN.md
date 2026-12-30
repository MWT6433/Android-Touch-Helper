# M6.2 Java 事件合并候选

## 为什么优先 Java

M6.1 完全配对的第一轮：Java 端到端 P50 150.5 ms，Rust 365.5 ms。Rust 内部扫描更快（2.334 vs 4.085 ms），但 CPU 无明确优势、PSS 更高。后续默认 Java，无 Rust 依赖；已有 Rust 保留为实验路径，不再以 Rust 占比为优化目标。

## 优化边界

- 当 M6.2 开关启用时，内容事件先按运行状态、披露授权、当前受管 package 和有效规则过滤，再取得节点快照。不会扫描属于其他受管 app 的内容事件。
- 只对同一 package、window、会话、generation 且 **AccessibilityNodeInfo.equals 精确相同来源** 的纯 SUBTREE 变化做 64 ms leading/trailing 合并。首事件立即交付；持续同源 burst 保留最新快照，最多一个计时器；重复到期按固定窗口处理，不无限延迟；不同来源及时交付，文字/描述/混合/未知类别即刻通过。Android 自身 50 ms notificationTimeout 不调整。
- 不持有 AccessibilityEvent；每个窗口仅持有一个独立 identity copy 和一个最新待交付节点。被覆盖节点及时回收，静默窗口回收 identity，停止、前台状态、规则刷新及会话变化取消待扫描。计时器拒绝时立即回退为直通。
- 延迟扫描前重新检查会话、前台包、授权、锁屏、规则以及 active root 的真实窗口；refresh 失败只允许换成相同当前活动窗口的全新 root。M4 点击 guard、重试限制、native fallback 逻辑不变。**默认生产构建开关关闭**，Java candidate 经真机量化验证后再考虑启用。
- 该策略减少重复遍历及子节点读取，但不能宣称减少所有 getSource 调用；Android 已有事件合并，因此主机合成数据不能直接代表真机 CPU、功耗或时延收益。

## 主机验证

- 开启候选开关的完整 JVM 回归 125/125（旧 115 项 + 7 项纯调度测试 + 3 项实际 service 入口/窗口测试）；关闭候选开关的默认构建 122 项通过、3 项候选专属测试跳过，0 失败。
- 确定性 100 次相同源、5 ms 间隔的合成事件：100 次提交/9 次遍历交付（91% 数量减少，最后快照正确、无遗漏不同源、没有持有未回收节点）；这是调度器微测，不是真机收益。
- Python 16/16：包括之前的看门狗及 M5/M6.1 模拟、M6.2 新 target/事件标记解析和 39 个用例的全流程模拟恢复。

## 真机 A/B（待授权）

`scripts/build_m62.ps1`：同源码同 release 配置，从 Java 关闭/开启候选开关生成 J-m62-off.apk、J-m62-on.apk（均 com.zfdang.touchhelper.m0），新合成 fixture-m62.apk，原一次性 M5 签名；校验 release 包名及没有 libtouchhelper_jni.so。不安装正式 APK。三套 release 构建及签名/包名校验已通过。

`scripts/run_m5_device.py --m62 --adb <adb> --serial <device> --aapt2 <aapt2> --apk-dir scripts/output/m62 --output scripts/output/m62-<unique>.json --approved`：3 次 OFF + AB/BA 各一轮，每块 9 次（普通/拥挤/组合/快速切换/无广告/重复 burst 正例 x2/重复 burst_noad 负例 x2）。共 39 个隔离试验，20 正例和 19 负例。新 fixture 对同源发 36 个间隔 55 ms 的 SUBTREE 事件，并于第 29 个脉冲时添加合成跳过按钮；Android 可能自行合并事件，因此只用**实际服务日志**统计源请求、direct/merged/trailing、refresh miss、扫描次数和目标添加后的延迟。当前未运行真机 A/B，不代表候选已具备生产结论。

验收：全部正例实际命中且 Java 路由，所有负例零误触；比较同场景真实扫描/事件及目标延迟，对收益不明显或尾延迟恶化不直接启用。手机端守护使用原子 monotonic heartbeat，120 秒失联恢复，9 分钟绝对硬截止，宿主 8 分钟停止；最终原服务恢复、实验包卸载、守护清理。每次测试都要求独立用户同意，不因本方案而直接安装。
