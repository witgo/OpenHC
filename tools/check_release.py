#!/usr/bin/env python3
"""发布包检查：R8 mapping、baseline profile、资源/身份资产与可选签名验证。

CI 在 assembleRelease 之后运行。仓库不携带签名密钥和真实连接参数，所以
--require-signature / --require-identity 只在 CI 配置了对应 secrets 时加；
默认至少检查 release 确实经过 R8 且包含基线 profile。
"""
import argparse
import json
import os
import subprocess
import sys
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
RELEASE_DIR = ROOT / "app/build/outputs/apk/release"
MAPPING = ROOT / "app/build/outputs/mapping/release/mapping.txt"
IDENTITY_ENTRY = "assets/openhc-identity.json"
BASELINE_ENTRY = "assets/dexopt/baseline.prof"


def find_apk():
    apks = sorted(RELEASE_DIR.glob("*.apk"))
    if not apks:
        raise SystemExit("找不到 release APK：%s" % RELEASE_DIR)
    if len(apks) > 1:
        raise SystemExit("release 目录里有多个 APK，无法确定检查对象：%s" % [p.name for p in apks])
    return apks[0]


def find_apksigner():
    roots = [os.environ.get("ANDROID_HOME"), os.environ.get("ANDROID_SDK_ROOT")]
    local_props = ROOT / "local.properties"
    if local_props.is_file():
        for line in local_props.read_text(encoding="utf-8", errors="replace").splitlines():
            if line.strip().startswith("sdk.dir="):
                roots.append(line.split("=", 1)[1].strip())
    for root in roots:
        if not root:
            continue
        build_tools = Path(root) / "build-tools"
        if not build_tools.is_dir():
            continue
        candidates = sorted(build_tools.glob("*/apksigner"), reverse=True)
        if candidates:
            return candidates[0]
    return None


def check_apk(apk, require_signature, require_identity):
    problems = []
    with zipfile.ZipFile(apk) as zf:
        names = set(zf.namelist())
        for required in ("AndroidManifest.xml", "resources.arsc", BASELINE_ENTRY):
            if required not in names:
                problems.append("APK 缺少 %s" % required)
        if not any(n.startswith("classes") and n.endswith(".dex") for n in names):
            problems.append("APK 缺少 classes.dex")
        if BASELINE_ENTRY in names and zf.getinfo(BASELINE_ENTRY).file_size == 0:
            problems.append("baseline profile 是空文件")

        if IDENTITY_ENTRY in names:
            try:
                identity = json.loads(zf.read(IDENTITY_ENTRY).decode("utf-8"))
                host = identity.get("host") if isinstance(identity.get("host"), dict) else identity
                for key in ("modelId", "subModelId", "brand", "deviceName"):
                    if not str(host.get(key, "")).strip():
                        problems.append("identity 缺少字段 %s" % key)
            except (UnicodeDecodeError, ValueError) as e:
                problems.append("identity JSON 无法解析：%s" % e)
        elif require_identity:
            problems.append("APK 缺少 %s" % IDENTITY_ENTRY)

        if not MAPPING.is_file() or MAPPING.stat().st_size == 0:
            problems.append("缺少 R8 mapping：%s（确认 release 开启 minify）" % MAPPING)

        apksigner = find_apksigner()
        if apksigner is None:
            if require_signature:
                problems.append("找不到 apksigner，无法验证签名")
        else:
            env = dict(os.environ)
            java_home = env.get("JAVA_HOME")
            if java_home:
                java_bin = Path(java_home) / "bin"
                if java_bin.is_dir():
                    env["PATH"] = str(java_bin) + os.pathsep + env.get("PATH", "")
            result = subprocess.run(
                [str(apksigner), "verify", "--verbose", "--print-certs", str(apk)],
                stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, env=env,
            )
            if result.returncode != 0:
                if require_signature:
                    problems.append("apksigner 验签失败：%s" % result.stdout.strip()[:300])
            else:
                print("签名验证通过：%s" % apk.name)
    return problems


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--require-signature", action="store_true")
    parser.add_argument("--require-identity", action="store_true")
    args = parser.parse_args()
    apk = find_apk()
    problems = check_apk(apk, args.require_signature, args.require_identity)
    if problems:
        for p in problems:
            print("发布包检查失败：%s" % p, file=sys.stderr)
        return 1
    print("发布包检查通过：%s（R8 mapping、资源、baseline profile%s%s）" % (
        apk.name,
        "、identity" if args.require_identity else "",
        "、签名" if args.require_signature else "",
    ))
    promoted = ROOT / "app/build/outputs/shrunk_resources/release"
    if promoted.exists():
        print("资源裁剪标记目录：%s" % promoted)
    return 0


if __name__ == "__main__":
    sys.exit(main())
