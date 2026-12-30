# M0 原版基线（2026-12-30）

**状态：主机构建、单测、匹配器微基准完成。受控真机 M0 已于同日补齐，见 [真机基线](M0_DEVICE_BASELINE.zh-CN.md)。**

原始应用源码锁定 `d896dc13954cdeaf7f6a71e6201cc01f9e751b77`，当前分支仅增加规划、基准用脚本和报告。没有改动 app、Gradle 配置、签名或正式 APK 的包名，没有安装到手机。

## 1. 工具链与构建结果

| 项目 | 基线 |
|---|---|
| JDK | Eclipse Temurin 17.0.21.1+2（SHA-256 验证） |
| Gradle / AGP | 8.11.1 / 8.9.3 |
| SDK | Android 36 rev.2、Build Tools 35.0.0、Platform Tools 37.0.3、CLI 22.0（CLI 压缩包 SHA-256 验证） |
| 主机 | Ryzen 5 5600X，12 逻辑 CPU，Windows 11 x64 |
| 首次冷构建任务 | 82/82 执行，BUILD SUCCESSFUL，3m48s（含依赖解析与首次构建，不是纯编译性能） |
| 重跑脚本 | BUILD SUCCESSFUL，11s，81 up-to-date / 1 executed，复用首次单测 XML |
| 测试 | 90 passed / 0 failed / 0 errors / 0 skipped；5 个类 |
| APK | Debug 可验证本地调试签名；Release 未签名，按预期不能安装 |

| APK | 字节 | SHA-256 |
|---|---:|---|
| debug | 6,765,395 | `1b4503722cb9f38ebf09047ba2e133d9e41ceee488275830015057681018f9e4` |
| release | 2,000,503 | `359c0ffdd4932520d3def858d72594197f71ed4499010309dab71bdd3ff1c3b3` |

应用仍为 `com.zfdang.touchhelper`，版本码 278；编译/目标 SDK 36，最低 SDK 26（原版项目配置）。构建有 SDK XML 格式版本差异、过时 API 及测试 unchecked 警告，未阻塞。AGP 8.9 官方兼容表列出的最高 API 为 35，当前上游以 API 36 成功构建；暂不改动原版工具版本，后续单独评估升级。

## 2. 主机匹配器微基准

直接编译原始 `SkipAdRules.java` 与 `PackageWidgetDescription.java`（不是重制算法）。使用 SDK android.jar 仅声明类型，未调用其运行时功能。每批 256 个纯合成节点，关键词真实命中 48 次、控件 ID 命中 16 次；每一批都验证预期命中且没有意外命中。真实匹配项置于规则列表末尾，故是偏保守的线性查找压力测试。

每组 20 次预热、50 次计时、3 个独立 Java JVM，共 150 个计时样本；下面为合并计时样本近邻秩分位数（单位 ms / 256 节点）。P99 只有少数尾部样本，不应作为精确真机尾延迟估计。

| 匹配类型 | 规则数 | P50 ms | P95 ms | P99 ms |
|---|---:|---:|---:|---:|
| keyword | 1 | 0.678 | 1.414 | 2.752 |
| keyword | 8 | 2.954 | 4.607 | 5.840 |
| keyword | 32 | 11.617 | 12.728 | 13.626 |
| keyword | 128 | 46.769 | 48.391 | 49.336 |
| widget_id | 1 | 0.015 | 0.024 | 0.040 |
| widget_id | 16 | 0.071 | 0.095 | 0.100 |
| widget_id | 128 | 0.079 | 0.104 | 0.104 |
| widget_id | 1024 | 0.435 | 0.453 | 0.469 |

- 关键词匹配的规则数拉大时，耗时明显线性增长，M1 应优先比较每节点仅一次文本规范化、预编译规则和减少重复 regex 的收益。
- 单纯 ID 匹配即使 1024 条规则，主机扫描 256 个节点也很快；普通规则量不必过早优化。
- 数据仅代表桌面 JVM 纯匹配开销，不能外推安卓 ART、Binder、节点提取、JNI、广告跳过成功率、实时内存和耗电。
- [原始样本](scripts/benchmarks/baselines/java-host-2026-12-30.json)保留 3 次 JVM 所有样本、源码文件 SHA-256 和工具链版本，用于之后 A/B/C 对照。

## 3. 复现

在仓库根目录使用项目专用 JDK、SDK 和 Gradle 缓存（以下路径按实际配置填写）。

```powershell
$ToolRoot = "<isolated-toolchain-directory>"
$Jdk = Join-Path $ToolRoot "jdk17/jdk-17.0.21.1+2"
$Sdk = Join-Path $ToolRoot "android-sdk"
.\scripts\run_m0_build.ps1 -JavaHome $Jdk -SdkRoot $Sdk -GradleCache (Join-Path $ToolRoot "gradle-cache") -AndroidUserHome (Join-Path $ToolRoot "android-user") -Rerun
1..3 | ForEach-Object { python scripts/run_matcher_baseline.py --java-home $Jdk --sdk-root $Sdk --output "scripts/output/matcher-$_.json" }
```

构建脚本生成完整日志与 JSON 报告到忽略的 `scripts/output/`；测试以 `app/build/test-results/testDebugUnitTest` XML 为准。输出 APK 不纳入 Git。比较不同实现应使用同样的 fixture、JVM 内存参数、空闲负载及统计口径。

## 4. 首次主机测试时的未验收项（历史记录）

- ADB 枚举没有发现设备；真实启动广告跳过率、误点击率及设备端性能（P95/P99、CPU、PSS、功耗、Binder/IPC 等）尚未测量。须连接授权的测试机并使用可重复、无敏感数据的样本；不能把脚本识别关键词当成成功。
- Rust/NDK 尚未安装与锁定，现阶段 Java 基线不需要它们。原版构建与测试可重复。
- 首次主机验收时需先补齐真机基准；同日已完成受控真机基线，详见独立报告。Rust 核心迁移之前须明确两端测试边界。

## 5. 完成检查

- [x] 原版源码基线与工具链固定
- [x] 原版真实 Java 单测、Debug/Release 构建、APK 验证
- [x] 合成主机规则基准及全部原始样本
- [x] 可重复构建与 benchmark 入口
- [x] 真机受控 fixture 基线已补齐（实际 App 覆盖率、长时间耗电等后续专项）
- [ ] M1/M2 实施（本阶段不改动应用源码）
