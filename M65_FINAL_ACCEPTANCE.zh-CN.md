# M6.5 最终隔离真机验收报告（2026-12-31）

候选 000561e。SM-S9180，批准的独立设置探针与 fixture-only Java Release 安全实验。正式原版或 fork 279 候选均没有安装、签发或发布；无真实第三方 App 内容、规则、账户或私钥访问。

## 实际 Android 包管理器升级测试 4/4

| 阶段 | 版本 | 结果 |
| --- | ---: | --- |
| 安装历史旧源代码 d896dc1 | 278 | PASS |
| 同实验包名、同签名覆盖新代码 320ecc8 | 279 | PASS |
| 停止进程及重新启动 | 279 | PASS |
| 安装旧源代码 d896dc1 的更高版本，前向回滚 | 280 | PASS |

真实读写合成 V1 控件、坐标、关键词、白名单、告知同意状态、通知、时长和未知字段；合法与非法导入、运行读取、重启持久化及旧代码读取均通过。前向回滚没有使用 -d、不卸载中转；旧源码空关键词恢复默认的历史行为与新版修复区别已显式验收，保存原始空列表不变。删除无权限、无服务的唯一实验包；services_unchanged=true，original_presence_unchanged=true，removed=true。详细证据：scripts/device-benchmark/baselines/m65-upgrade-acceptance-2026-12-31.json。

## 最终点击安全用例 23/23

- OFF 3/3 无动作；生产 guard 两轮 20 项，8/8 正确跳过，10/10 非目标无动作，2/2 sticky 各恰好两次动作，全部零误点、零缺失。
- 两次 sticky 动作间隔分别 582、594ms，均达到 500ms 下限且无第三次；累计 12 个 Java 动作标记，Rust 0、fallback 0。
- 正常首广告延迟 124/193ms；burst 目标延迟 44/93ms。仅合成场景样本，不代表实际 App 性能或功耗。
- 两轮服务注册首次尝试成功；completed/restored/removed/watchdog_disarmed=true。证据：scripts/device-benchmark/baselines/m65-guard-acceptance-2026-12-31.json。

## 恢复与结论

两次 runner 退出码均为 0，独立核验原应用仍安装、原无障碍服务开启、其他三个无障碍服务保留，三个实验包均卸载，watchdog 文件 0、一次性 PC 任务不存在、runner 0。未替换原版，未修改真实配置。M6.5 代码及隔离真机验收收尾；可进入签发候选的决策。仍不声称已测试所有实际第三方 App、系统版本、长期日用或已进行正式签名覆盖升级。正式签名、包名选择及是否发布由维护者决定；未批准不实际签名或发布。
