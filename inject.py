#!/usr/bin/env python3
"""
Yinetsu APK injector.

Takes a target APK, injects the Yinetsu bridge agent (classes, native memory
engine and manifest hooks), rebuilds it and signs the result.

    python3 inject.py <target.apk> <output.apk>

The patched app carries no interface: the bridge agent runs inside the target
process and exposes that process memory to the Yinetsu Guardian overlay over a
local socket, so the Guardian app can scan and change values like GameGuardian.
"""

import os
import re
import shutil
import subprocess
import sys
import tempfile

ROOT = os.path.dirname(os.path.abspath(__file__))
PAYLOAD_SMALI = os.path.join(ROOT, "payload", "build", "smali")
PAYLOAD_NATIVE = os.path.join(ROOT, "payload", "build", "native", "lib")
# apktool generates a shell wrapper for aapt2, so the work path must not contain spaces.
WORK = os.path.join(tempfile.gettempdir(), "yinetsu-inject-work")
ANDROID_JAR = os.environ.get("ANDROID_JAR", "/usr/lib/android-sdk/platforms/android-34/android.jar")
KEYSTORE = os.environ.get("KEYSTORE", os.path.expanduser("~/.android/debug.keystore"))
KS_ALIAS = os.environ.get("KS_ALIAS", "androiddebugkey")
KS_PASS = os.environ.get("KS_PASS", "android")

PROVIDER_TEMPLATE = ('        <provider android:name="com.yinetsu.inject.YinetsuModProvider" '
                      'android:authorities="{authority}" '
                      'android:exported="false" android:initOrder="999" />')

HOOK = "    invoke-static {p0}, Lcom/yinetsu/inject/ModBootstrap;->start(Landroid/content/Context;)V\n"


def run(command, cwd=None, check=True, env=None):
    print("+", " ".join(command), flush=True)
    result = subprocess.run(command, cwd=cwd, capture_output=True, text=True, env=env)
    if result.stdout.strip():
        print(result.stdout.strip())
    if result.returncode != 0:
        print(result.stderr.strip(), file=sys.stderr)
        if check:
            raise SystemExit("command failed: " + " ".join(command))
    return result


def decode(target):
    shutil.rmtree(WORK, ignore_errors=True)
    run(["apktool", "d", "-f", "-o", WORK, target])


def patch_manifest():
    path = os.path.join(WORK, "AndroidManifest.xml")
    manifest = open(path, encoding="utf-8").read()

    if "SYSTEM_ALERT_WINDOW" not in manifest:
        permission = '\n    <uses-permission android:name="android.permission.SYSTEM_ALERT_WINDOW" />'
        manifest = re.sub(r"(<manifest[^>]*>)",
                          lambda m: m.group(1) + permission, manifest, count=1)

    package = re.search(r'<manifest[^>]*package="([^"]+)"', manifest)
    package = package.group(1) if package else "yinetsu.target"
    if "YinetsuModProvider" not in manifest:
        provider = PROVIDER_TEMPLATE.format(authority=package + ".yinetsu.mod")
        manifest = re.sub(r"(<application[^>]*>)", lambda m: m.group(1) + "\n" + provider,
                          manifest, count=1)

    open(path, "w", encoding="utf-8").write(manifest)
    return manifest


def launcher_activity(manifest):
    package = re.search(r'<manifest[^>]*package="([^"]+)"', manifest)
    package = package.group(1) if package else ""
    blocks = re.findall(r"<activity\b.*?</activity>|<activity\b[^>]*/>", manifest, re.S)
    for block in blocks:
        if "android.intent.category.LAUNCHER" in block:
            name = re.search(r'android:name="([^"]+)"', block)
            if not name:
                continue
            value = name.group(1)
            if value.startswith(".") and package:
                value = package + value
            return value
    return None


def smali_file(activity):
    relative = activity.replace(".", "/") + ".smali"
    for folder in sorted(os.listdir(WORK)):
        if not folder.startswith("smali"):
            continue
        candidate = os.path.join(WORK, folder, relative)
        if os.path.isfile(candidate):
            return candidate
    return None


def inject_hook(activity):
    if not activity:
        print("inject: no launcher activity found, relying on the content provider hook")
        return False
    path = smali_file(activity)
    if not path:
        print("inject: smali for %s not found, relying on the content provider hook" % activity)
        return False

    source = open(path, encoding="utf-8").read()
    for signature in (".method protected onCreate(Landroid/os/Bundle;)V",
                      ".method public onCreate(Landroid/os/Bundle;)V",
                      ".method protected onStart()V",
                      ".method public onStart()V"):
        index = source.find(signature)
        if index < 0:
            continue
        directive = re.search(r"^\s*\.(locals|registers)\s+\d+\s*$", source[index:], re.M)
        if not directive:
            continue
        insert_at = index + directive.end()
        source = source[:insert_at] + "\n" + HOOK + source[insert_at:]
        open(path, "w", encoding="utf-8").write(source)
        print("inject: hooked %s (%s)" % (activity, signature.split("(")[0].split()[-1]))
        return True
    print("inject: no hook point in %s, relying on the content provider hook" % activity)
    return False


def copy_payload(smali_folder):
    for package in ("com/yinetsu/inject", "com/yinetsu/studio/nativebridge"):
        source = os.path.join(PAYLOAD_SMALI, package)
        if not os.path.isdir(source):
            continue
        target = os.path.join(WORK, smali_folder, package)
        os.makedirs(os.path.dirname(target), exist_ok=True)
        shutil.copytree(source, target, dirs_exist_ok=True)


def copy_native():
    if not os.path.isdir(PAYLOAD_NATIVE):
        print("inject: native payload missing, run build-payload.sh first")
        return
    lib_root = os.path.join(WORK, "lib")
    abis = []
    if os.path.isdir(lib_root):
        abis = [name for name in sorted(os.listdir(lib_root))
                if os.path.isdir(os.path.join(lib_root, name))]
    if not abis:
        abis = ["arm64-v8a", "armeabi-v7a"]
    for abi in abis:
        source = os.path.join(PAYLOAD_NATIVE, abi, "libyinetsu_native.so")
        if not os.path.isfile(source):
            continue
        target = os.path.join(lib_root, abi)
        os.makedirs(target, exist_ok=True)
        shutil.copy2(source, os.path.join(target, "libyinetsu_native.so"))
        print("inject: native engine -> lib/%s" % abi)


def apktool_yml():
    """Reads the decode metadata apktool wrote for the target project."""
    data = {}
    path = os.path.join(WORK, "apktool.yml")
    if not os.path.isfile(path):
        return data
    for line in open(path, encoding="utf-8"):
        if ":" not in line:
            continue
        key, value = line.split(":", 1)
        data[key.strip()] = value.strip()
    return data


def assemble_dex():
    """Smali -> dex for every dex folder apktool produced (smali, smali_classes2...)."""
    dex_files = []
    folders = sorted([name for name in os.listdir(WORK) if name.startswith("smali")],
                     key=lambda name: (len(name), name))
    for index, folder in enumerate(folders):
        source = os.path.join(WORK, folder)
        if not os.path.isdir(source):
            continue
        output = os.path.join(tempfile.gettempdir(), "yinetsu-inject-%s.dex" % folder)
        run(["smali", "assemble", source, "-o", output])
        name = "classes.dex" if index == 0 else "classes%d.dex" % (index + 1)
        dex_files.append((output, name))
    return dex_files


def link_resources():
    """Resources + patched manifest -> base APK (apktool's own builder is unusable here)."""
    meta = apktool_yml()
    res_zip = os.path.join(tempfile.gettempdir(), "yinetsu-inject-res.zip")
    base = os.path.join(tempfile.gettempdir(), "yinetsu-inject-base.apk")
    for path in (res_zip, base):
        if os.path.exists(path):
            os.remove(path)

    run(["aapt2", "compile", "--dir", os.path.join(WORK, "res"), "-o", res_zip])
    command = ["aapt2", "link", "-I", ANDROID_JAR,
               "--manifest", os.path.join(WORK, "AndroidManifest.xml"),
               "--min-sdk-version", meta.get("minSdkVersion", "23"),
               "--target-sdk-version", meta.get("targetSdkVersion", "28"),
               "--version-code", meta.get("versionCode", "1"),
               "--version-name", meta.get("versionName", "1.0"),
               "-o", base, res_zip]
    run(command)
    return base


def stage_extra_files(base, dex_files):
    """Adds dex, native libraries, assets and unknown files into the rebuilt APK."""
    staging = os.path.join(tempfile.gettempdir(), "yinetsu-inject-stage")
    shutil.rmtree(staging, ignore_errors=True)
    os.makedirs(staging)

    for dex, name in dex_files:
        shutil.copy2(dex, os.path.join(staging, name))

    lib_root = os.path.join(WORK, "lib")
    if os.path.isdir(lib_root):
        for abi in sorted(os.listdir(lib_root)):
            source = os.path.join(lib_root, abi)
            if not os.path.isdir(source):
                continue
            target = os.path.join(staging, "lib", abi)
            os.makedirs(target, exist_ok=True)
            for entry in sorted(os.listdir(source)):
                shutil.copy2(os.path.join(source, entry), os.path.join(target, entry))

    assets = os.path.join(WORK, "assets")
    if os.path.isdir(assets):
        shutil.copytree(assets, os.path.join(staging, "assets"), dirs_exist_ok=True)

    unknown = os.path.join(WORK, "unknown")
    if os.path.isdir(unknown):
        for entry in sorted(os.listdir(unknown)):
            if entry == "META-INF":
                continue
            source = os.path.join(unknown, entry)
            target = os.path.join(staging, entry)
            if os.path.isdir(source):
                shutil.copytree(source, target, dirs_exist_ok=True)
            else:
                shutil.copy2(source, target)

    unsigned = os.path.join(tempfile.gettempdir(), "yinetsu-inject-unsigned.apk")
    shutil.copy2(base, unsigned)

    # Native libraries stay uncompressed so PackageManager can mmap them.
    native_entries = []
    for root, _dirs, files in os.walk(os.path.join(staging, "lib")):
        for entry in files:
            native_entries.append(os.path.relpath(os.path.join(root, entry), staging))
    if native_entries:
        run(["zip", "-0", "-q", unsigned] + native_entries, cwd=staging)
    other_entries = []
    for root, _dirs, files in os.walk(staging):
        for entry in files:
            relative = os.path.relpath(os.path.join(root, entry), staging)
            if relative.startswith("lib" + os.sep):
                continue
            other_entries.append(relative)
    if other_entries:
        run(["zip", "-q", unsigned] + other_entries, cwd=staging)
    return unsigned


def write_marker(manifest):
    """Writes the agent marker so the Guardian app knows this build carries the agent."""
    package = re.search(r'<manifest[^>]*package="([^"]+)"', manifest)
    package = package.group(1) if package else "yinetsu.target"
    assets = os.path.join(WORK, "assets")
    os.makedirs(assets, exist_ok=True)
    with open(os.path.join(assets, "yinetsu.agent"), "w", encoding="utf-8") as handle:
        handle.write("yinetsu-agent|1|" + package + "\n")
    print("inject: agent marker -> assets/yinetsu.agent")


def build(output):
    dex_files = assemble_dex()
    base = link_resources()
    unsigned = stage_extra_files(base, dex_files)

    aligned = os.path.join(tempfile.gettempdir(), "yinetsu-inject-aligned.apk")
    run(["zipalign", "-f", "-p", "4", unsigned, aligned])

    environment = dict(os.environ)
    environment["KS_PASS"] = KS_PASS
    run(["apksigner", "sign", "--ks", KEYSTORE, "--ks-key-alias", KS_ALIAS,
         "--ks-pass", "env:KS_PASS", "--key-pass", "env:KS_PASS", "--out", output, aligned],
        env=environment)
    run(["apksigner", "verify", output])
    run(["zipalign", "-c", "-p", "4", output])
    print("patched APK:", output)


def main():
    if len(sys.argv) < 3:
        raise SystemExit("usage: inject.py <target.apk> <output.apk>")
    target = os.path.abspath(sys.argv[1])
    output = os.path.abspath(sys.argv[2])
    if not os.path.isfile(target):
        raise SystemExit("target APK not found: " + target)
    if not os.path.isdir(PAYLOAD_SMALI):
        raise SystemExit("payload is not built, run build-payload.sh first")

    decode(target)
    manifest = patch_manifest()
    activity = launcher_activity(manifest)
    copy_payload("smali")
    copy_native()
    inject_hook(activity)
    write_marker(manifest)
    build(output)


if __name__ == "__main__":
    main()
