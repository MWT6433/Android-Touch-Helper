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
