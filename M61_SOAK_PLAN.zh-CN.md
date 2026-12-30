# M6.1 长时稳定性测试方案

## 目标与范围

验证 M5.1 之后的 Java 和实验性 Rust 后端在持续无障碍事件、拥挤节点树、组合文字、快速切换、无广告和空闲情况下的表现。测试 APK 仅处理本地合成 fixture；不访问真实应用内容，不替换正式安装，不改默认后端。USB 电源、显示屏、系统进程等会影响电池数据，因此本阶段只比较被测服务的 CPU 时间、PSS、时延和正确性，不把电量变化当作耗电结论。

## 设计

- 现有 M5.1 两个等配置 release APK（B-m51-java.apk、C-m51-rust.apk）作为 J/R；新增 fixture-m61.apk，记录在 FINAL 之后的误触。
- OFF 的三次控制试验；J/R、R/J 两轮（四个隔离块）平衡热机和顺序。每块连续运行相同后端，固定五场景循环：普通/拥挤/组合/快速切换/无广告，前四个由同一份种子生成，每个循环末尾无广告。
- 默认 6 循环/块，120 次后端试验 + 3 次 OFF 控制（正例 72、负例 51）。每块结束后在 benign fixture 页面保持 120 秒，四块共 8 分钟空闲；预计总耗时约 20–30 分钟（实际取决于 ADB 和手机）。可用 3 循环/块、60 秒空闲先进行约 10–15 分钟短验证。
- 每循环采样服务进程 CPU ticks、PSS、PID 稳定性、公开设备温度/USB 供电状态。活跃与空闲分开统计；空闲期间每 30 秒采样并检查 late wrong / issued action marker。报告 n、P50、P95（最近秩）、max、扫描节点/批次/child_reads、fallback、逐块采样及完整试验记录。
- 到达 42°C 电池温度、PID 改变、错点、正例遗漏/重复、路由标记不符、负例出现 action marker、日志缺失或超时则停止；不把失败试验算作通过。所有输出只保存数值/合成标记；不保存设备序列号、真实应用记录或凭据。

## 安全与恢复

仅在用户单独同意本次真机测试后执行。应用和 fixture 的包名都经 aapt2 校验，只使用一次性测试签名的 release 构建。正式应用的 APK、配置、签名文件和数据保持不变，暂时禁用其无障碍服务并恢复原状态。其他无障碍服务保留。设备侧守护确认启动后才安装，连续 120 秒无心跳自动恢复；默认 35 分钟绝对截止，宿主提前 60 秒结束。正常结束后核验原服务状态和两测试包卸载，随后解除守护；如果 USB 断开而无法核验，不声称已恢复。不要在测试期间使用手机。

## 复现（Windows，已准备好 M5.1 APK）

`scripts/build_m61_fixture.ps1` 用原 M5 一次性签名构建独立 fixture APK。若有现成 fixture-m61.apk 不覆盖。
```powershell
python -B -m unittest discover -s scripts -p 'test_m*_*.py' -v
python scripts/run_m5_device.py --soak --soak-cycles 6 --soak-idle-seconds 120 --soak-budget-minutes 35 --adb <adb.exe> --serial <authorized-device> --aapt2 <aapt2.exe> --apk-dir scripts/output/m5 --output scripts/output/m61-soak.json --approved
```
上面的运行命令是说明，不构成用户授权。原始结果首先留在忽略的 output 目录，经检查只有合成数据后才提交基线。短样本 M5.1 不能替代长时结果。

## 验证状态

- 新 fixture release 构建、一次性签名与精确包名通过。
- Python 10/10：原 M5 两项、M6.1 计划/统计/路由/采样五项、完整模拟 runner 流程/故障恢复/空闲误触三项；模拟测试没有访问任何真机。
- 长时真机数据尚未采集；不宣称 Rust 已改善长期内存、CPU 或耗电，也不宣称已经实际触发过断线守护。
