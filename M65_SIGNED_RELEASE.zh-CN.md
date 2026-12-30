# MWT 独立 fork 279 正式签名记录（2026-12-31）

维护者选择独立包名 com.mwt6433.touchhelper 和新建专用发布密钥。基于 000561e 构建的已验收 release 候选及 d926498 最终真机安全/升级报告；没有重新改动 APK 代码，没有覆盖安装或公开发布。

- APK 名称：TouchHelper-MWT-279.apk
- package: com.mwt6433.touchhelper
- versionCode: 279
- versionName: 2026.12.31
- bytes: 2020955
- 签名前 APK SHA256：3A343D252D1043DD08F9899FD1680F911B8F00A20815256088BAE7477F01ADF3
- 签发后 APK SHA256：39DB036452E55B5F97662A5984417306FC16AF61D00CC65074FAF6BE01604993
- 唯一发布证书 SHA256：154b59b05af5bb99d96255b5fdec933ab067d1b30328b7de3bf32b7a25087490
- APK v2/v3 签名通过，v1 关闭（minSdk 26），zipalign 校验、aapt2 包名/版本、非 debug、无 lab instrumentation、无 Rust JNI 和全部 13 个 V1 持久化字段 DEX 校验通过。

发布密钥为新建 RSA 4096、约 30 年有效期的 PKCS12，独立于实验 disposable 签名。密钥与加密密码仅保存在维护者电脑的 repo 外受限目录，ACL 核验，仅 Windows 用户和 SYSTEM；DPAPI 解密本机验证成功。私钥、密码、密码密文及 APK 未进入 Git。维护者须另外离线备份 .p12 文件并将密码保存在独立密码管理器中；DPAPI 密文不能替代跨电脑恢复备份。未来覆盖升级应提高 versionCode 并使用同一发布证书。签发不等于通过真实第三方 App 长期验证，不自动发布/安装。
