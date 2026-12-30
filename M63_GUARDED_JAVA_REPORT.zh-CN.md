# M6.3 真机首测与修复记录（2026-12-31）

## 首次结果：失败，未完成 23 项验收

候选 a8948db，SM-S9180，fixture-only 隔离 release 实验；原版未替换。证据见 scripts/device-benchmark/baselines/m63-acceptance-initial-2026-12-31.json。

| 用例 | 数量 | 结果 |
| --- | --- | --- |
| OFF normal / crowded / fast_transition | 3 | 无点击，通过 |
| G normal / crowded | 2 | 各正确跳过一次，通过 |
| G sticky | 1 | 3 次点击，超出 2 次上限，停止 |
| 其余 | 17 | 未运行 |

全部已执行用例误点为 0。粘滞按钮三次 Java 动作，间隔 264 ms、1035 ms（前两次 ACTION_CLICK，第三次手势）。旧账本以 class/id/bounds 作为键，布局变化可能导致同一个逻辑控件出现新键；现有证据与此一致，未记录具体键，因此不声称已经证明改变的是哪一个属性。仅靠修复单个键无法保证总体上限。

恢复：runner exit=1；restored/removed/watchdog_disarmed=true；独立核验正式包仍在、原服务开启、其他服务 3 项保留、两个隔离测试包均卸载、watchdog 文件 0、一次性任务不存在、runner 0。未读取真实个人应用内容。

## 修复

- 仅 M6.3 production/production-fixture 路径增加 skip session 全局动作预算，节点身份或位置变化不能重置。整个会话最多发出 2 次动作，不同键也需至少间隔 500 ms。
- 在最新前台、节点验证后、调用 Android 前按会话同步预留预算。Android 显式拒绝或结果不明仍保守消耗本次预算；原逐键账本仍保留。坐标规则共享预算，仍保持实际 Activity、窗口和仅一次调度等约束。
- 这是有意的安全优先策略：一个会话内多于两个确实独立的广告按钮也不会被点击；此兼容性代价需要 M6.4 关注。普通默认 Java 和旧 M4 guard 模式维持原行为，不变更用户规则文件。
- 新增模拟 264 ms 后节点边界变化、后续多次刷新以及坐标与节点共用预算的回归，确保第二次有效动作后不会再次发出第三次。生产 guard JVM 专项 17/17，Python runner 18/18。
- 复测前须重新获得用户同意。不能将 JVM 通过解读为物理手机验证通过，仍需完整 23 项验收。正式候选不签名、不安装。

## 修复候选构建验证

默认 JVM 回归 139 通过、3 跳过、0 失败；生产 guard 专项重新构建 17/17。修复后正式未签名候选、隔离签名 lab 与 fixture 均成功构建，独立目录 scripts/output/m63-retryfix：

- fixture-m63.apk, 16963 bytes, SHA256 18CA188A9AAE1B5C04B5D2BDFA51BA604FAE632A6D11ACCE7647388E36948941
- J-m63-formal-candidate.apk, 2007431 bytes, SHA256 18D2615C2FB179E8B293CC0C9C7762053A46304D14B2D6C164F03A8ADC9A9800
- J-m63-guard-lab.apk, 2066198 bytes, SHA256 17B11EE41C3E1FC890B39B34138D645EF20B47FEAEC6AF61331EEE77154D9B43

## 修复后真机复测：通过（2026-12-31）

候选 87db66e，SM-S9180，同一 fixture、两轮 G、三个 OFF 对照。完整证据：scripts/device-benchmark/baselines/m63-acceptance-retry-2026-12-31.json。

- 23/23 验收；G 20 项中 8/8 有广告正常跳过、10/10 无目标或误导/禁用/快速切换用例无点击、2/2 sticky 恰好各两次动作。OFF 3/3 无动作。所有用例误点和缺失均为 0。
- Sticky 两轮动作间隔 657/658ms；实际两个点击标记，均无第三次。全程 12 次 Java 标记，Rust/fallback 均 0。两轮正常首广告延迟 170/178ms，burst 目标 92/96ms，仅为合成用例样本，不作真实性能或功耗结论。
- 两轮服务注册均首次启用成功，runner exit=0，completed/restored/removed/watchdog_disarmed=true；独立核验正式包仍在、原服务开启、其余三个服务保留、实验包和 fixture 已卸载、watchdog 0、一次性任务不存在、runner 0。未安装正式候选。
- M6.3 隔离安全验收完成。仍需 M6.4 的旧规则兼容性、配置导入导出、升级/回滚验证；当前候选不代表已经通过真实第三方 APP/长期使用测试，也不直接开启默认生产模式。
