"""M6.5 isolated Android package-manager upgrade/forward-rollback acceptance.

Only the settings-only .m65lab package is installed. No accessibility setting or
existing package is written. Explicit operator approval is required.
"""
import argparse
import hashlib
import json
import re
import subprocess
import sys
from pathlib import Path

PACKAGE = "com.zfdang.touchhelper.m65lab"
COMPONENT = PACKAGE + "/com.zfdang.touchhelper.UpgradeProbe"
FILES = (("m65-baseline.apk", 278), ("m65-candidate.apk", 279), ("m65-rollback.apk", 280))


def command(args, timeout=30):
    result = subprocess.run([str(a) for a in args], capture_output=True, text=True,
                            encoding="utf-8", errors="replace", timeout=timeout)
    if result.returncode:
        # Do not disclose arbitrary device output or serials.
        raise RuntimeError("command_failed")
    return result.stdout


def verify_apks(directory, aapt, signer):
    manifest = json.loads((directory / "manifest.json").read_text(encoding="utf-8"))
    if manifest["package"] != PACKAGE or manifest["probe"] != COMPONENT.split("/")[1]:
        raise RuntimeError("unexpected_manifest")
    expected = {}
    certs = set()
    for name, version in FILES:
        apk = directory / name
        info = manifest["artifacts"][name]
        if info["version"] != version or hashlib.sha256(apk.read_bytes()).hexdigest() != info["sha256"]:
            raise RuntimeError("artifact_hash_or_version")
        badging = command([aapt, "dump", "badging", apk])
        if f"package: name='{PACKAGE}' versionCode='{version}'" not in badging:
            raise RuntimeError("artifact_package_or_version")
        if re.search(r"application-debuggable|uses-permission|launchable-activity", badging):
            raise RuntimeError("lab_exposed_component")
        xml = command([aapt, "dump", "xmltree", apk, "--file", "AndroidManifest.xml"])
        if re.search(r"\bE: (?:service|activity|activity-alias|receiver|provider|uses-permission)(?:\s|\(|$)", xml):
            raise RuntimeError("lab_exposed_component")
        if COMPONENT.split("/")[1] not in xml or not re.search(r"targetPackage.*" + re.escape(PACKAGE), xml):
            raise RuntimeError("lab_instrumentation_missing")
        verified = command([signer, "verify", "--print-certs", apk])
        digests = re.findall(r"certificate SHA-256 digest: ([a-fA-F0-9]{64})", verified)
        if len(digests) != 1 or digests[0].lower() != info["certificate_sha256"]:
            raise RuntimeError("artifact_signer")
        certs.add(digests[0].lower())
        expected[name] = info
    if len(certs) != 1:
        raise RuntimeError("different_lab_signers")
    return expected


class Device:
    def __init__(self, adb, serial):
        self.adb = adb
        self.serial = serial

    def call(self, *args, timeout=30):
        return command([self.adb, "-s", self.serial, *args], timeout)

    def preflight(self):
        listed = command([self.adb, "devices"])
        devices = [line.split()[0] for line in listed.splitlines()
                   if len(line.split()) == 2 and line.split()[1] == "device"]
        if devices != [self.serial]:
            raise RuntimeError("exactly_one_authorized_device_required")
        if self.call("shell", "getprop", "ro.product.model").strip() != "SM-S9180":
            raise RuntimeError("unexpected_device")
        if self.call("shell", "am", "get-current-user").strip() != "0":
            raise RuntimeError("expected_primary_user")
        # Avoid overwriting a dormant test package in another Android user/profile.
        users = re.findall(r"UserInfo\{(\d+):", self.call("shell", "pm", "list", "users"))
        if "0" not in users:
            raise RuntimeError("cannot_verify_android_users")
        for user in users:
            packages = self.call("shell", "pm", "list", "packages", "-u", "--user", user, PACKAGE)
            if f"package:{PACKAGE}" in packages.splitlines():
                raise RuntimeError("lab_already_known_to_an_android_user")


    def installed(self, pkg):
        # PackageManager may return 1 if no package exists. list packages provides
        # a successful exit and exact-name matching, without exposing the list.
        output = self.call("shell", "pm", "list", "packages", "--user", "0", pkg)
        return f"package:{pkg}" in output.splitlines()

    def services(self):
        return self.call("shell", "settings", "--user", "0", "get", "secure", "enabled_accessibility_services").strip()

    def install(self, path, replace):
        args = ["install", "--user", "0"]
        if replace:
            args.append("-r")
        if "Success" not in self.call(*args, path, timeout=90).splitlines():
            raise RuntimeError("install_failed")

    def stop(self):
        self.call("shell", "am", "force-stop", "--user", "0", PACKAGE)

    def probe(self, phase, version):
        output = self.call("shell", "am", "instrument", "--user", "0", "-w", "-r", "-e", "phase", phase, COMPONENT, timeout=60)
        if not all(token in output.splitlines() for token in (
                "INSTRUMENTATION_RESULT: m65=PASS", "INSTRUMENTATION_RESULT: phase=" + phase,
                "INSTRUMENTATION_RESULT: version=" + str(version), "INSTRUMENTATION_CODE: -1")):
            # The probe's stage is a controlled identifier, not arbitrary config content.
            match = re.search(r"^INSTRUMENTATION_RESULT: stage=([A-Za-z0-9_]+)$", output, re.M)
            raise RuntimeError("probe_" + phase + ("_" + match.group(1) if match else ""))

    def uninstall(self):
        if "Success" not in self.call("uninstall", PACKAGE, timeout=60).splitlines():
            raise RuntimeError("uninstall_failed")


def execute(device, directory, record, save):
    owned = False
    services_before = None
    original_before = None
    try:
        device.preflight()
        if device.installed(PACKAGE):
            raise RuntimeError("lab_already_installed")
        services_before = device.services()
        if PACKAGE + "/" in services_before:
            raise RuntimeError("lab_service_unexpected")
        original_before = device.installed("com.zfdang.touchhelper")
        owned = True
        record["preflight"] = True
        save()
        for name, replace, phase, version in (
                ("m65-baseline.apk", False, "seed", 278),
                ("m65-candidate.apk", True, "upgrade", 279),
                (None, False, "restart", 279),
                ("m65-rollback.apk", True, "rollback", 280)):
            if name is not None:
                device.install(directory / name, replace)
            device.stop()
            device.probe(phase, version)
            record["phases"].append({"phase": phase, "version": version, "result": "PASS"})
            save()
        record["completed"] = True
    except Exception as exc:
        record["failure"] = str(exc) if type(exc) is RuntimeError else type(exc).__name__
    finally:
        if owned:
            try:
                if device.installed(PACKAGE):
                    device.stop()
                    device.uninstall()
                record["removed"] = not device.installed(PACKAGE)
                record["services_unchanged"] = device.services() == services_before
                record["original_presence_unchanged"] = device.installed("com.zfdang.touchhelper") == original_before
            except Exception as exc:
                record["cleanup_failure"] = type(exc).__name__
        save()
    return bool(record.get("completed") and record.get("removed") and
                record.get("services_unchanged") and record.get("original_presence_unchanged"))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--adb", required=True, type=Path)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--aapt2", required=True, type=Path)
    parser.add_argument("--apksigner", required=True, type=Path)
    parser.add_argument("--apk-dir", required=True, type=Path)
    parser.add_argument("--output", required=True, type=Path)
    parser.add_argument("--approved", action="store_true")
    args = parser.parse_args()
    if not args.approved:
        parser.error("explicit approval required")
    if args.output.exists() or args.output.with_suffix(".tmp").exists():
        parser.error("refusing to overwrite report")
    # Windows .bat invocation is not used for filesystem mutation; apksigner only
    # verifies public certs/digests. Python subprocess launches it on this host.
    artifacts = verify_apks(args.apk_dir, args.aapt2, args.apksigner)
    record = {"scope": "synthetic settings-only package", "package": PACKAGE,
              "apks": artifacts, "phases": [], "completed": False, "removed": False,
              "services_unchanged": False, "original_presence_unchanged": False}

    def save():
        temp = args.output.with_suffix(".tmp")
        temp.write_text(json.dumps(record, indent=2) + "\n", encoding="utf-8")
        temp.replace(args.output)

    save()
    success = execute(Device(args.adb, args.serial), args.apk_dir, record, save)
    print("M6.5 lab pass" if success else "M6.5 lab failed; inspect synthetic report")
    sys.exit(0 if success else 1)


if __name__ == "__main__":
    main()
