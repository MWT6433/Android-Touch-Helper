# M6.5 发布候选与最终隔离验收准备（2026-12-31）

## 1. 发布决策（尚未签发/发布）

Java 安全候选为 M6.3 + M6.4 已验收代码，新增独立包名候选与防止原版/ fork 版相互点击的 guard 排除。普通构建仍保持原始 app 包名、278 版本和旧 Java 默认；显式发布候选使用 -Pm63ProductionGuard=true -Pm65CandidateIdentity=original 或 fork，versionCode 279、versionName 2026.12.31。两种候选均禁用正式签名配置，不包含 Rust JNI、fixture 自动同意、实验 instrumentation；无生产启用、无 GitHub Release、无主分支改变。

| 选择 | 包名 | 说明 |
| --- | --- | --- |
| 推荐独立 fork | com.mwt6433.touchhelper | 独立署名与签名，标签开屏跳过 (MWT)，可与原版共存；不会自动共享原版私有配置。已有 JSON 控件规则可手工复制；坐标、白名单等需重新配置或后续专门迁移。原版与 fork 不要同时启用自动点击服务。 |
| 保持原版身份 | com.zfdang.touchhelper | 仅当能合法使用与原已安装版本一致的发布签名并满足版本条件时，才可能直接覆盖更新并保留私有数据。当前不假设已有可用签名，不能卸载原版来绕过签名限制。 |

发布键应由用户持有、离线备份或存入安全密钥管理服务，保存在 repo 外；不在聊天中发送私钥/密码，不使用 disposable 实验密钥签正式包，不直接使用历史仓库内已跟踪的签名文件。已经忽略新创建的 *.jks/*.keystore，不修改原有跟踪内容。原 MIT License 与归属保留。先做真机隔离验收，再由用户选择包名及签名方式。

## 2. PC 构建与回归

- 默认 Java、独立 fork production guard 编译配置各 152 通过、3 跳过、0 失败；M6.4 的 12 个兼容/事件用例保留，新增互相排除的生产安全策略用例。Python 22/22（新增4条模拟升级流程、失败清理、旧包保护与服务状态变化检查）。
- 原包名与 fork 的 Release/R8 候选均构建成功，aapt2 检查包名与 279 版本号、非 debuggable，apksigner verify 预期未签名；13 个 V1 持久化 DEX 字段名称及类型均通过，未引入 Rust。
- 构建入口：scripts/build_m65_release.ps1。候选输出在 scripts/output/m65-release/（本地，不加入 Git）。

| APK | 字节 | SHA256 |
| --- | ---: | --- |
| TouchHelper-M65-original-UNSIGNED.apk | 2010523 | EDAAB85A24457DCCD93AD0BFA310550B2EEA47CADD09949EAFAD56BB867BCDCF |
| TouchHelper-M65-fork-UNSIGNED.apk | 2010495 | 3A343D252D1043DD08F9899FD1680F911B8F00A20815256088BAE7477F01ADF3 |

## 3. 真机升级/前向回滚实验（待新授权）

脚本 scripts/build_m65_upgrade_lab.ps1 从旧版 d896dc1 和 M6.4 已提交版 320ecc8 精确归档必要源码，不归档原仓库密钥。独立 com.zfdang.touchhelper.m65lab 包只含合成配置探针，替换掉全部原 app 的启动 Activity、无障碍服务、provider、receiver、所有权限与备份功能；三份 Release/R8 APK 使用同一已有一次性实验签名。aapt2 和 apksigner 验证均通过；执行器再次离线核验了三包 SHA256、签名指纹、版本、隔离 manifest；13 个 V1 DEX 字段在三份 APK 均保留。构建证据在 scripts/device-benchmark/baselines/m65-upgrade-apks-2026-12-31.json。

1. 278 实际旧代码，首次安装，写入合成 V1 控件/坐标/关键词、白名单、提示、时长、未同意状态及未知键。验证原文和运行读取。
2. 同包同证书 279 安装更新，验证旧数据零改写、异常导入被拒绝且配置不被覆盖，合法导入和空关键词写入。
3. 279 进程停止再启动，验证新的配置持久化、空关键词仍为空。
4. 280 安装旧实际代码作为前向回滚（不依赖 Android 对降版本的限制/绕过，不使用 -d，也不卸载中转），验证新 V1 文件仍被旧 Gson 读取、未知字段和同意状态不变；旧版自身空关键词恢复默认的历史缺陷明确列为预期旧行为，原始 [] 文件保持。
5. 删除唯一实验包，核验原版存在状态、无障碍服务列表未变。不读取实际个人应用/配置；如果实验包本来已经存在、非主用户或其他 Android 用户存在同名包，拒绝开始。在失败或 disconnect 后只清理已授权的独立实验包，不碰原版。

入口 scripts/run_m65_upgrade.py，必须新用户同意才加 --approved；独立包不改变任何无障碍设置。当前真实 Android 包管理器的升级、进程重启与前向回滚尚未进行。最后也会用当前源码重建的 M63 fixture-only 包复测原 23 项安全案例；这一部分会暂时隔离原无障碍服务并通过 watchdog 与清理检查恢复。两部分可在用户接手机的一次连接内完成，不能把电脑端通过当作真机发布许可。

## 4. 最终点击安全实验 APK

当前源码已重建用于最终 23 项 fixture 复测的独立 lab 与 fixture，正式 278 诊断候选保持未签名。M63/M65 policy 专项重新构建通过。目录 scripts/output/m63-m65-final：

- fixture-m63.apk, 16963 bytes, SHA256 18CA188A9AAE1B5C04B5D2BDFA51BA604FAE632A6D11ACCE7647388E36948941
- J-m63-formal-candidate.apk, 2010523 bytes, SHA256 1A49B78C264933A8B1776A44B905B7C66C7AE396513A50B792B6BEDDC888A06E
- J-m63-guard-lab.apk, 2070294 bytes, SHA256 B192A3A18FE617333C1D26B5E5B459D57457FECCB3CFBC76A1909DA1DFFD64B0
