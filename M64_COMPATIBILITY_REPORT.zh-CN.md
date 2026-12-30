# M6.4 旧规则、配置与升级回滚兼容性（2026-12-31）

## 范围

以 M6.3 真机通过的 589bba1 为基线，保持 Java 为主，生产 guard 仍为显式候选；不启用 Rust，不修改用户实际手机/配置，不签正式 APK，不做真实包覆盖安装或生产切换。测试仅使用合成的旧配置（Robolectric SharedPreferences）。

## 发现并修复的问题

- 旧代码把已明确保存的空关键词列表 [] 当成首次使用，重启后会自动恢复默认“跳过”。现在仅在键不存在时使用默认值；显式空列表仍为空，损坏的关键词不启用默认匹配。
- 旧 Gson 导入可能把数字、布尔值误转为规则字段，重复键会覆盖，V1 坐标缺字段也可能默认到零。新增 LegacyRuleCodec 先完整校验 V1 JSON；拒绝重复键、错误类型、缺失坐标、尾部污染、非 JSON、过大和过深内容（UTF-8 1 MiB、深度 16、180000 节点、4096 条规则）。保留旧版省略/空/null 的可选字段和有效 OR 规则语义。
- 任何导入校验失败都不会改变当前运行的控件规则或持久化字符串。合法导入保存原始 V1 JSON，原文/顺序/空白/未知字段可通过现有规则编辑器复制、恢复。启动只读，保持原始配置键、字段和内容；损坏的规则类别跳过，原始字符串仍可在编辑器中获取以修复控件规则。手工编辑或覆盖导入仍是显式替换操作；不是自动备份整个手机。
- 异常 SharedPreferences 字段类型不崩溃；损坏告知同意值不会授权；损坏白名单会在该次加载关闭告知同意状态，避免误扩张目标。时长超出原 UI 的 1–10s 时仅运行期采用 4s，原字段不改写。
- 生产安全投影仍只在运行时过滤：空 Activity 的纯坐标控件不执行；带 ID/文本/描述的旧规则仍能执行，去掉宽泛坐标替代；明确 Activity 则按 M6.3 检查。原位置及 onlyClick 不丢失。V2 仍是预览，不自动迁移、不写 V2 数据。
- 兼容边界：畸形、超预算或依赖旧 Gson 隐式类型转换的手写规则需用户显式修正，不能保证继续执行；保存的原始数据不被迁移改写。旧版本自身清空关键词后重启的历史缺陷并不会因为向下兼容而消失。

## PC 验证

- 11 条新增配置兼容用例：完整旧 V1 配置读入、启动零写入、生产投影零写入、空关键词重启、合法导入/导出/恢复、无效导入不影响状态、超限数据、损坏原文保留、错误存储类型、时长范围、显式空控件及既有直接保存路径（相应用例合并覆盖）。
- 额外 1 条生产 guard 服务事件测试，从真实 Settings 导入旧规则，候选点击成功且原文及 Rect 保持不变。
- 使用重构前 d896dc1 的 V1 Gson 读取契约（TreeMap<String,Set<PackageWidgetDescription>> / TreeMap<String,PackagePositionDescription>）读回新保存数据；全部既有键、布尔、白名单、时长、未知键和控件位置保留。不是只比较 V2 转换结果。
- 两个构建模式完整 JVM：默认 Java 151 passed / 3 skipped / 0 failed；生产 guard 编译模式 151 passed / 3 skipped / 0 failed；跳过的是仅 M6.2 编译开关用例。Python runner 18/18。
- 首次尝试生产 flag 下全量回归暴露旧测试隐式使用当前构建默认后端（30 条旧契约断言不适用于生产 guard）。明确旧契约测试使用 LEGACY，现有 M63/M64 事件级测试显式选择 PRODUCTION/PRODUCTION_FIXTURE，BuildConfig 选择另有测试覆盖，没有移除或放宽断言。随后发现新增事件测试会将合成 Settings 泄漏给其他测试（2 条失败），finally 恢复合成原配置后两套完整回归通过。

## 升级/回滚边界及下一阶段

V1 存储文件名 TouchHelper_Config、字段和包名保持不变；旧 Gson 格式回读和进程重建模拟通过。基线与候选正式包 versionCode 当前仍为 278，签名私钥未使用。M6.5 需确定正式 fork 包名与签名策略、发布版本号，进行隔离的 Android 安装升级与回滚测试（同一测试包名和一次性签名、合成配置），确认 minify 后读取/持久化。实际正式包的覆盖安装需要匹配发布签名、符合安装版本策略，不能把 JVM 模拟夸大为真实手机已无损升级。不要卸载正式包来规避签名或版本限制。

## APK 构建及静态验收

正式与隔离候选、fixture 的 Release/R8 构建全部成功，正式候选 apksigner verify 失败（预期未签名），lab/fixture 的一次性签名校验通过。aapt2 验证正式包 com.zfdang.touchhelper、隔离包 com.zfdang.touchhelper.m0 均 versionCode 278，无 Rust JNI 库。新增 scripts/verify_m64_schema.py，直接验证两个 minify APK 的 DEX 中 13 个 V1 模型字段仍实际声明、名称及类型一致。

- fixture-m63.apk, 16963 bytes, SHA256 18CA188A9AAE1B5C04B5D2BDFA51BA604FAE632A6D11ACCE7647388E36948941
- J-m63-formal-candidate.apk, 2010623 bytes, SHA256 F22D7117AF89A8DDC8264D73E88AE55003C17337AE83C246D4BB0E60537DB903
- J-m63-guard-lab.apk, 2070294 bytes, SHA256 B37D4DB0D666648D0BAA36946CE5F3165F29A3DC8FBD5CCD633169023A8AB71D
