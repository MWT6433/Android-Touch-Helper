# Controlled device benchmark (M0 and future A/B/C)

This suite measures actual fixture dismissal on an Android device, not log messages from AdSkip. It is completely offline and contains no real app content. The fixture is a separate app (`com.zfdang.touchhelper.m0fixture`); the baseline AdSkip APK is a separate locally signed non-debuggable release (`com.zfdang.touchhelper.m0`). Keep the original AdSkip installation and rules intact. Do not reuse the test ID if it already belongs to an installation you need to keep.

## Build

1. Use the same JDK/SDK/Gradle versions as the [host baseline](../../M0_BASELINE.zh-CN.md).
2. Run `build_isolated.ps1` with a source ref, fresh detached worktree path, output APK, local disposable test key, JDK/SDK/cache paths. This changes only package ID and two labels outside the source checkout before building and locally signing. Do not commit the test key or APK.
3. From the main repo root, run `gradlew.bat -p scripts/device-benchmark assembleDebug` with the same process-local toolchain paths. The fixture APK is in `scripts/device-benchmark/build/outputs/apk/debug/`.
4. Verify both package IDs before installation. Explicitly obtain permission for device testing, install only these two test IDs if absent, and open the isolated AdSkip UI to accept its disclosure. Keep the device unlocked and don't use it during the test. Do not grant battery exemptions, disable other accessibility services, or bypass restrictions that the device/user does not permit.

## Run

```text
python scripts/device-benchmark/run_device_m0.py --adb <adb executable> --serial <authorized serial> --output scripts/output/m0-device.json --approved
```

Optional `--smoke-attempts 3` allows up to three initial normal cases before declaring a non-functional setup. Every smoke trial is counted among the 12 normal cases, and any aborted prior run must be retained; never exclude a miss. The runner records whether the isolated service process and service record exist after enabling it, without reading other apps.

The `--approved` flag must reflect actual user authorization for temporary switching of only original and isolated AdSkip services and automated fixture navigation. The runner first tests with both AdSkip services disabled, then enables only the test service; other services stay unchanged. It restores the original AdSkip enabled setting in `finally`. Afterward verify that the original is enabled as before and that other services are unchanged, then uninstall only the two temporary test packages created during this run (do not uninstall a preexisting package). If USB disconnects before restoration, help the user restore the original setting before continuing.

## Cases

- 3 OFF controls: a normal splash must time out after about 8 s, with no intended/wrong tap. Otherwise the benchmark is invalid.
- 12 ON normal: real skip button; successful outcome requires HOME reached by actual intended action, not click log.
- 5 composite: clickable container with two separate character labels.
- 2 sticky: skip action receives clicks but does not dismiss; count as timeout, not pass.
- 2 decoy: no valid skip target, but long containing text; expected timeout, zero wrong taps.
- 3 no-ad: no splash; expected no-ad and zero wrong taps.
- 4 transition: splash automatically transitions to HOME after 250 ms unless a real skip occurs first. Observe HOME for additional 1.6 s to detect wrong/late taps.

Optional `--fast-transition-only` runs one OFF and five ON 50 ms transitions, providing an actual transition-before-click case when the 250 ms cases all skip first.

Every trial is launched cold from the home screen using only the fixture ID, with a unique token; `logcat` is restricted to the fixture PID/tag, never cleared. The fixture measures first draw to confirmed HOME using monotonic elapsed time. The result contains only synthetic outcomes/timings and general device model/OS. A controlled test is not a representative production-app ad success rate; USB testing does not establish battery savings. Keep identical fixture/app release build configuration and measurement conditions in A/B/C, with raw samples and misses preserved. A small n is not sufficient for robust P99. Sample PSS after the run is a snapshot, not a peak or power measurement.
