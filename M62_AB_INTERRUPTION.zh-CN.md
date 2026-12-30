# M6.2 首次真机 A/B 中断及启动修复（2026-12-31）

- 测试 commit b50f276；Windows 一次性任务 04:38:02 启动，手机 SM-S9180。
- 3/3 OFF 对照准确（普通、拥挤均 timeout，快速切换正常 transition，0 误触）。安装第一组 Java 关闭开关的实验 APK 后，Android 连续未保留临时无障碍服务启用设置，runner 报 `Service settings did not settle`，没有执行 A/B 试验，也没有 M6.2 真机性能结论。
- 记录中的恢复/卸载/看门狗解除均为 true；一次性本机任务自删成功。04:40 重连核验：原 TouchHelper 已安装且原服务启用；3 个其他无障碍服务仍在；没有实验服务和两个临时 APK；守护文件、Windows 一次性任务、runner 均不存在。
- 只读诊断：三个 release APK 服务组件和 BIND_ACCESSIBILITY_SERVICE 权限与已成功的 M5.1 一致。此次仅实验包的系统日志显示 Samsung SPEG 优化时 force-stop 首次启动的实验进程，随后才记录 installation completed，再启动 MainActivity；未找到实验包崩溃记录。高度疑似包安装后优化/服务注册竞态，但尚不能唯一证明设置未稳定的原因。
- 修复 M6.2 runner：启用前确认精确实验组件通过 Android 的 `cmd package query-services` 注册，短等待后再次验证；启动界面，等待服务列表实际稳定、确认 PID，最多三轮有限重试。重试前核验原服务未提前恢复、其他服务项原样、设备侧看门狗仍活着；遇到真实系统限制或多次失败停止，不绕过限制。只读确认该 query 命令在此设备可用。没有改 M6.2 Java 候选 APK。
- 17/17 Python 离线测试通过（新增模拟一次服务设置因注册竞态被系统清除再正常启用、完整 39 例及恢复）。真实复测须新授权，默认 Java 且候选合并开关继续关闭。
- 原始数据（仅三个合成控制）：`scripts/device-benchmark/baselines/m62-ab-interrupted-2026-12-31.json`。不提交设备系统日志和本机任务命令日志。
