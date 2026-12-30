# M3 JNI 实验入口

生产默认仍然是 Java。M3 的 NativeBatchMatcher 能调用真实 Rust JNI，但 Android NodeScanner 在 opt-in 构建中**只做 shadow 对照**：Java 始终负责原有匹配、扫描、会话、点击；Rust 返回的任何候选都不用于实际点击。实验开启会有额外读取和比较开销，不建议作为日常 APK 使用。

## 1. JNI 与 wire

```text
Java NodeSnapshot (text/id/description/bounds, optional children)
    -> little-endian bounded binary payload
    -> JNI byte[] / Rust registry handle
    -> compiled Keywords + Widgets
    -> validated triplets of original rule indices
    -> Java reference / shadow comparison
```

- JNI ABI 2，magic THR3，区分规则、批次、响应。null 字符串使用 -1；UTF-8 严格校验，不把无配对 UTF-16 surrogate 静默换成 U+FFFD。
- 256 nodes/batch、4096 keywords/4096 widget rules、5 child labels、16 KiB/string、1 MiB payload、最多 32 个 native handle。解析校验版本、长度、标记和尾部数据。Rust 不持有 JVM 或 Android node 对象。
- 规则创建或批次转换/调用/响应失败，整个批次回退 Java；重复 close/无效或已关闭 ID 不访问释放的内存，JNI panic 捕获为失败；in-flight Arc 防止并发关闭造成悬垂指针。硬崩溃或系统级 OOM 不能由 Java 自动恢复，因此目前仍默认不加载。
- Java runtime profile：JDK 17 与 Android ART 的简单大小写及 ICU 分隔符行为不同。Java 一次性探测补充平面比较，生成合法 BMP separator 集合及实际 Character 简单映射，JNI 编译规则时传入；不支持的 profile 直接走 Java。M2 默认固定的 JDK profile 保留，既有 M2 30,832 组对照不受影响。
- 实验 scanner 每 32 节点 flush，使用实际 Java 快照的 widget / keyword 结果与 native 比较，出现有效响应但不一致则禁用该 handle 并隔离本进程后续 shadow。组合子节点匹配的协议与 JNI 测试已支持，但 scanner 本阶段不额外遍历子节点，仍由 Java 自己决定组合匹配。M2 的 Rust session state machine 尚未接管 Android 服务。

## 2. 构建（Windows）

JDK 17、Android SDK 36、NDK 28.2.13676358（r28c）、Rust 稳定工具链。首次获取依赖：

```powershell
rustup target add aarch64-linux-android x86_64-linux-android
cd rust
cargo fetch --locked
cargo fmt --all --check
cargo clippy --workspace --all-targets --locked --offline -- -D warnings
cargo test --workspace --locked --offline
cargo build -p touchhelper-jni --release --locked --offline
cd ..
.scripts\build_m3_native.ps1 -Ndk "<SDK>\ndk\28.2.13676358"
```

脚本生成忽略的 `scripts/output/m3-jniLibs/arm64-v8a` 和 `x86_64`，API 26 链接，验证 ELF 导出和 16KiB LOAD alignment。普通 APK 无 native，依然不需要 Rust/NDK：

```powershell
.gradlew.bat testDebugUnitTest assembleDebug assembleRelease
```

双 ABI shadow 实验包（原 applicationId，仅构建/检查，**不要覆盖安装到原版**）：

```powershell
$libs = (Resolve-Path scripts/output/m3-jniLibs).Path
.gradlew.bat "-PrustNativeDir=$libs" -PrustShadowEnabled=true testDebugUnitTest assembleDebug assembleRelease
```

仅用于隔离 Android JNI instrumentation 的 ID 固定为 `com.zfdang.touchhelper.m3lab`，测试 ID `com.zfdang.touchhelper.m3lab.test`。开关要求双 ABI 文件和显式 shadow：

```powershell
.gradlew.bat "-PrustNativeDir=$libs" -PrustShadowEnabled=true -PrustIsolatedTest=true assembleDebug assembleDebugAndroidTest
```

经设备所有人明确同意后，用 `scripts/run_m3_device.py --adb <adb> --serial <authorized-device> --aapt2 <aapt2> --app <lab.apk> --test <lab-test.apk> --output scripts/output/m3-device.json --approved`。脚本先校验准确包名和 test runner，拒绝已有实验 ID；不改变无障碍设置、不读取屏幕、不启动原 app、只临时安装/卸载这两个包并检查原版与无障碍设置不变。

## 3. 主机复现

```powershell
py -3 scripts/run_m2_parity.py --java-home "<JDK17>"
py -3 scripts/run_m3_host.py --java-home "<JDK17>" --library-dir rust/target/release --output scripts/output/m3-host.json
```

主机使用实际 JVM `-Xcheck:jni` 和 release DLL；三轮批次测试带 100 warm-up + 100 samples，输出所有原始读数。它测有界 matching 接口，不包含 rule snapshot 编译、Android IPC、真实点击或 shadow 双算时间。首次加载/创建开销、完整扫描、手机电量和内存需要 M4/M5 对照；当前 shadow 每次扫描创建独立 handle，未来实际接管前应缓存不可变规则版本。

见 [M3 报告](../../M3_JNI_REPORT.zh-CN.md)。
