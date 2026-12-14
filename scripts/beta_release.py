#!/usr/bin/env python3
"""Fail-closed release metadata, provenance checks and verified GitHub publication.

Never builds/signs APKs or reads signing material. Network mutations occur only in
an explicit `publish` invocation, after verification of the supplied smoke report.
"""
import argparse
from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import tarfile

VERSION = re.compile(r"(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)(?:-(?:beta|rc)\.([1-9][0-9]*))?\Z")
COMMIT = re.compile(r"[0-9a-f]{40}\Z")
DIGEST = re.compile(r"[0-9a-f]{64}\Z")
PACKAGE = "dev.zakocoder.app"


def release_changes(version, changelog=Path("CHANGELOG.md")):
    """Use only the matching release section, including timestamped build names."""
    if not changelog.is_file():
        return ""
    core, _, suffix = version.partition("-")
    text = changelog.read_text(encoding="utf-8")
    headings = list(re.finditer(r"^## (\d+\.\d+\.\d+(?:-(?:beta|rc)\.[1-9][0-9]*)?)(?:[ \t]+[^\n]*)?$", text, re.MULTILINE))
    # A zero patch is normalized away by build_version (0.3.0 + 121417 -> 0.3.121417).
    # Prefer an exact heading even when a different heading also matches a stamped form.
    for heading in sorted(headings, key=lambda item: item[1] != version):
        base, _, base_suffix = heading[1].partition("-")
        prefix, patch = base.rsplit(".", 1)
        stamped = (re.escape(base) + r"\d{6}" if patch != "0" else
                   re.escape(prefix + ".") + r"(?:[1-9]|1[0-2])(?:0[1-9]|[12]\d|3[01])(?:[01]\d|2[0-3])")
        if suffix != base_suffix or not (core == base or re.fullmatch(stamped, core)):
            continue
        following = re.search(r"^## ", text[heading.end():], re.MULTILINE)
        end = heading.end() + following.start() if following else len(text)
        return "### 本次更新\n\n" + text[heading.end():end].strip() + "\n\n"
    return ""


def version_code(value):
    if isinstance(value, bool) or not re.fullmatch(r"[1-9][0-9]{0,9}", str(value)):
        raise ValueError("versionCode must be an explicit positive decimal integer")
    code = int(value)
    if code > 2_100_000_000:
        raise ValueError("versionCode exceeds the Android publishing limit")
    return code


def validate_inputs(version, code, target_ref="main"):
    if not isinstance(version, str) or not VERSION.fullmatch(version):
        raise ValueError("Use MAJOR.MINOR.PATCH, optionally followed by -beta.N or -rc.N")
    if target_ref != "main" and not COMMIT.fullmatch(target_ref):
        raise ValueError("Target must be main or a full lowercase commit SHA")
    return version_code(code)


def validate_commit(commit):
    if not COMMIT.fullmatch(commit):
        raise ValueError("An immutable full commit SHA is required")


def repository(value):
    if not re.fullmatch(r"[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+", value) or any(part in (".", "..") for part in value.split("/")):
        raise ValueError("Invalid GitHub repository")
    return value


def sha256(path):
    with Path(path).open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def read_json(path):
    return json.loads(Path(path).read_text())


def gh(*arguments, allow_missing=False):
    result = subprocess.run(["gh", *map(str, arguments)], stdout=subprocess.PIPE, stderr=subprocess.PIPE, check=False)
    if result.returncode:
        if allow_missing and re.search(rb"HTTP 404\b", result.stderr):
            return None
        # Do not relay CLI output that might contain signed download URLs or headers.
        raise RuntimeError("GitHub request failed; verify repository access and service status")
    return result.stdout


def gh_json(*arguments, allow_missing=False):
    data = gh(*arguments, allow_missing=allow_missing)
    return None if data is None else json.loads(data)


def require_new_tag(repo, tag):
    repo = repository(repo)
    if gh_json("api", f"repos/{repo}/git/ref/tags/{tag}", allow_missing=True) is not None:
        raise ValueError("Tag already exists; published versions are immutable")
    if gh_json("api", f"repos/{repo}/releases/tags/{tag}", allow_missing=True) is not None:
        raise ValueError("Release already exists; choose a new version")


def published_builds(repo):
    pages = gh_json("api", "--paginate", "--slurp", f"repos/{repository(repo)}/releases?per_page=100")
    if not isinstance(pages, list) or any(not isinstance(page, list) for page in pages):
        raise ValueError("Unexpected releases response")
    builds = []
    for release in (item for page in pages for item in page):
        if release.get("draft"):
            continue
        body = release.get("body") or ""
        markers = re.findall(r"<!-- zakocoder-build\n(.*?)\n-->", body, re.DOTALL)
        if "<!-- zakocoder-build" in body:
            if len(markers) != 1 or len(markers[0]) > 1_000_000:
                raise ValueError("Release needs exactly one valid embedded build record")
            build = json.loads(markers[0])
            if not isinstance(build, dict) or build.get("schemaVersion") != 1 or build.get("package") != PACKAGE:
                raise ValueError("Unsupported embedded build metadata")
            validate_inputs(build.get("version"), build.get("versionCode"))
            validate_commit(build.get("commit", ""))
            if not isinstance(build.get("apkSha256"), str) or not DIGEST.fullmatch(build["apkSha256"]):
                raise ValueError("Embedded build metadata needs its APK digest")
            builds.append(build)
            continue
        assets = [item for item in release.get("assets", []) if item.get("name") == "BUILD.json"]
        if len(assets) != 1 or type(assets[0].get("id")) is not int:
            raise ValueError("Every published release needs exactly one readable BUILD.json for versionCode ordering")
        data = gh("api", f"repos/{repo}/releases/assets/{assets[0]['id']}", "-H", "Accept: application/octet-stream")
        if len(data) > 1_000_000:
            raise ValueError("Published BUILD.json is too large")
        build = json.loads(data)
        # Independent plugin channels share the repository's Releases endpoint,
        # but their Android package/versionCode is not the main app's identity.
        if (re.fullmatch(r"kernel-plugin-v[1-9][0-9]*", release.get("tag_name", "")) and
                isinstance(build, dict) and build.get("package") == PACKAGE + ".kernel"):
            continue
        builds.append(build)
    return builds


def require_increasing_code(code, builds):
    proposed = version_code(code)
    for build in builds:
        if not isinstance(build, dict) or build.get("schemaVersion") != 1 or build.get("package") != PACKAGE:
            raise ValueError("Published build metadata has an unsupported schema or package")
        if proposed <= version_code(build.get("versionCode")):
            raise ValueError("versionCode must exceed every published Android release")


def preflight(repo, version, code):
    validate_inputs(version, code)
    require_new_tag(repo, "v" + version)
    require_increasing_code(code, published_builds(repo))


def checksums(directory):
    directory = Path(directory)
    paths = sorted(path for path in directory.iterdir() if path.name != "SHA256SUMS.txt")
    if not paths or any(not path.is_file() or path.is_symlink() for path in paths):
        raise ValueError("Public assets must be regular top-level files")
    if any(not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._-]*", path.name) for path in paths):
        raise ValueError("Unsafe public asset filename")
    (directory / "SHA256SUMS.txt").write_text("".join(f"{sha256(path)}  {path.name}\n" for path in paths))


def create_metadata(directory, version, code, commit, certificate, run_url, signing_key_kind="debug-reused-for-beta"):
    code = validate_inputs(version, code)
    validate_commit(commit)
    if signing_key_kind not in ("release", "debug-reused-for-beta"):
        raise ValueError("Unknown signing key kind")
    if not DIGEST.fullmatch(certificate):
        raise ValueError("Signing certificate must be a SHA-256 fingerprint")
    if not re.fullmatch(r"https://github\.com/[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+/actions/runs/[0-9]+", run_url):
        raise ValueError("Invalid workflow provenance URL")
    directory = Path(directory)
    apks = list(directory.glob("*.apk"))
    required = ("native-runtime-sources.tar.gz", "licenses.tar.gz", "runtime-validation.tar.gz", "LICENSE.txt", "THIRD_PARTY.md")
    from distribution import VARIANTS, apk_name
    matrix = {path.name for path in apks} == {apk_name(version, *variant) for variant in VARIANTS}
    if not matrix and (len(apks) != 1 or apks[0].name != f"ZakoCoder-{version}-arm64.apk"):
        raise ValueError("Expected all four distribution APKs (or a legacy ARM64 candidate)")
    primary = directory / (apk_name(version, "lite", "arm64-v8a") if matrix else apks[0].name)
    if any(not (directory / name).is_file() or (directory / name).is_symlink() for name in required):
        raise ValueError("Corresponding source, licenses and runtime evidence must accompany the APK")
    metadata = {"schemaVersion": 1, "version": version, "versionCode": code, "package": PACKAGE,
                "commit": commit, "abi": "arm64-v8a", "buildType": "release", "minified": True,
                "prerelease": "-" in version, "signingKeyKind": signing_key_kind, "apk": primary.name, "apkSha256": sha256(primary),
                "signingCertificateSha256": certificate, "workflowRun": run_url,
                "createdAt": datetime.now(timezone.utc).isoformat(),
                "correspondingSourceSha256": sha256(directory / required[0])}
    if matrix:
        validation = read_json(directory / "distribution-validation.json")
        metadata["distributions"] = [{"edition": edition, "abi": abi, "apk": apk_name(version, edition, abi),
            "sha256": sha256(directory / apk_name(version, edition, abi))} for edition, abi in VARIANTS]
        validate_distribution_inspections(directory, metadata, validation)
    (directory / "BUILD.json").write_text(json.dumps(metadata, ensure_ascii=False, indent=2) + "\n")
    (directory / "BUILD.txt").write_text(f"ZakoCoder {version} / Android versionCode {code}\nCommit: {commit}\n"
        f"{'Lite/Full ARM64/x86_64' if matrix else 'ARM64'} minified {'pre-release' if metadata['prerelease'] else 'stable release'}.\nPrimary APK SHA-256: {metadata['apkSha256']}\n"
        f"Certificate SHA-256: {certificate}\nWorkflow: {run_url}\n" +
        ("Signing key: existing CI Debug key retained for upgrade continuity; not a dedicated production signing key.\n"
         if signing_key_kind == "debug-reused-for-beta" else "Signing key: configured release key.\n") +
        "Release x86_64 emulator smoke verifies shared application code/resources; it does not prove ARM64 hardware compatibility.\n")
    checksums(directory)
    return metadata


def validate_smoke(report, qa_apk, public_apk, metadata):
    if not isinstance(report, dict) or report.get("schemaVersion") != 1 or report.get("status") != "passed":
        raise ValueError("Release smoke report must explicitly pass")
    if report.get("apkSha256") != sha256(qa_apk) or report.get("comparisonApkSha256") != sha256(public_apk):
        raise ValueError("Smoke report does not identify these exact signed APKs")
    identity = report.get("comparisonCodeIdentity")
    if not isinstance(identity, dict) or identity.get("status") != "matched":
        raise ValueError("Release QA and public APK code/resource identity was not proven")
    expected = {"package": metadata.get("package"), "versionName": metadata.get("version"),
                "versionCode": metadata.get("versionCode")}
    validate_inputs(expected["versionName"], expected["versionCode"])
    if expected["package"] != PACKAGE or type(expected["versionCode"]) is not int:
        raise ValueError("Invalid BUILD application identity")
    for field, apk in (("apkInspection", qa_apk), ("comparisonApkInspection", public_apk)):
        inspection = report.get(field)
        if not isinstance(inspection, dict) or inspection.get("status") != "passed":
            raise ValueError("Both actual APK inspections must pass")
        if inspection.get("sha256") != sha256(apk):
            raise ValueError("APK inspection digest differs from the supplied APK")
        if any(inspection.get(key) != value for key, value in expected.items()):
            raise ValueError("APK manifest identity differs from BUILD metadata")
        if type(inspection.get("versionCode")) is not int:
            raise ValueError("APK versionCode must be an integer")
        abis = inspection.get("nativeAbis")
        required = ["arm64-v8a", "x86_64"] if field == "apkInspection" else ["arm64-v8a"]
        if abis != required:
            raise ValueError("APK native ABI inventory differs from the release contract")
    certificate = metadata.get("signingCertificateSha256")
    if not isinstance(certificate, str) or not DIGEST.fullmatch(certificate) or report.get("certificateSha256") != certificate:
        raise ValueError("Actual APK signing certificate differs from BUILD metadata")


def validate_distribution_inspections(directory, metadata, reports):
    from distribution import VARIANTS, apk_name
    expected = {(edition, abi): apk_name(metadata['version'], edition, abi) for edition, abi in VARIANTS}
    items = metadata.get('distributions', [])
    if len(items) != 4 or {(item.get('edition'), item.get('abi')) for item in items} != set(expected):
        raise ValueError('Release needs exactly four distributions')
    if not isinstance(reports, list) or len(reports) != 4:
        raise ValueError('Four actual APK inspections are required')
    for item in items:
        key = item['edition'], item['abi']
        name = expected[key]
        if item.get('apk') != name or item.get('sha256') != sha256(Path(directory) / name):
            raise ValueError('Distribution APK changed or has an unexpected filename')
        matches = [r for r in reports if (r.get('edition'), r.get('abi')) == key]
        if len(matches) != 1:
            raise ValueError('Missing or duplicated distribution inspection')
        r = matches[0]
        expected_fields = {'status': 'passed', 'package': PACKAGE, 'versionName': metadata['version'],
            'versionCode': metadata['versionCode'], 'nativeAbis': [item['abi']],
            'sha256': item['sha256'], 'certificateSha256': metadata['signingCertificateSha256']}
        if any(r.get(field) != value for field, value in expected_fields.items()):
            raise ValueError('Actual distribution inspection disagrees with release identity')


def validate_matrix_smoke(directory, metadata, reports):
    validate_distribution_inspections(directory, metadata, read_json(Path(directory) / 'distribution-validation.json'))
    if not isinstance(reports, dict) or reports.get('status') != 'passed' or set(reports.get('editions', {})) != {'lite', 'full'}:
        raise ValueError('Both Lite and Full Release smoke must pass')
    from distribution import apk_name
    for edition, report in reports['editions'].items():
        if report.get('status') != 'passed' or report.get('certificateSha256') != metadata['signingCertificateSha256']:
            raise ValueError('Distribution smoke failed or signing certificate differs')
        for field, abi in [('apkSha256', 'x86_64'), ('comparisonApkSha256', 'arm64-v8a')]:
            if report.get(field) != sha256(Path(directory) / apk_name(metadata['version'], edition, abi)):
                raise ValueError('Distribution smoke identifies a different APK')
        if report.get('comparisonCodeIdentity', {}).get('status') != 'matched':
            raise ValueError('Same-edition code/resource identity was not proven')


def verify_assets(directory):
    directory = Path(directory)
    expected = {}
    for line in (directory / "SHA256SUMS.txt").read_text().splitlines():
        match = re.fullmatch(r"([0-9a-f]{64})  ([A-Za-z0-9][A-Za-z0-9._-]*)", line)
        if not match or match[2] in expected or match[2] == "SHA256SUMS.txt":
            raise ValueError("Malformed or duplicate asset checksum entry")
        expected[match[2]] = match[1]
    actual = {path.name for path in directory.iterdir()}
    if actual != set(expected) | {"SHA256SUMS.txt"}:
        raise ValueError("Public assets differ from checksum inventory")
    for name, digest in expected.items():
        path = directory / name
        if path.is_symlink() or not path.is_file() or sha256(path) != digest:
            raise ValueError("Public asset checksum mismatch")
    return expected



def public_files(version, with_smoke, matrix=False):
    names = {f"ZakoCoder-{version}-arm64.apk", "BUILD.json", "BUILD.txt", "SHA256SUMS.txt", "LICENSE.txt",
             "THIRD_PARTY.md", "licenses.tar.gz", "native-runtime-sources.tar.gz", "runtime-validation.tar.gz"}
    if matrix:
        from distribution import VARIANTS, apk_name
        names.remove(f"ZakoCoder-{version}-arm64.apk")
        names.update(apk_name(version, *variant) for variant in VARIANTS)
        names.add("distribution-validation.json")
    if with_smoke:
        names.add("release-validation.tar.gz")
    return names


def finalize(directory, qa_apk, report_file):
    directory, report_file = Path(directory), Path(report_file)
    verify_assets(directory)
    metadata = read_json(directory / "BUILD.json")
    if {path.name for path in directory.iterdir()} != public_files(metadata["version"], False, bool(metadata.get("distributions"))):
        raise ValueError("Unexpected public assets; QA APKs and mapping files must remain private")
    apk = directory / metadata["apk"]
    if metadata.get("apkSha256") != sha256(apk):
        raise ValueError("Candidate APK changed before smoke validation")
    if metadata.get("distributions"):
        validate_matrix_smoke(directory, metadata, read_json(report_file))
    else:
        validate_smoke(read_json(report_file), qa_apk, apk, metadata)
    evidence = report_file.parent
    files = sorted(evidence.rglob("*"))
    if any(path.is_symlink() or (not path.is_dir() and not path.is_file()) for path in files):
        raise ValueError("Smoke evidence must contain only regular files and directories")
    if sum(path.stat().st_size for path in files if path.is_file()) > 100_000_000:
        raise ValueError("Smoke evidence exceeds the publication size bound")
    with tarfile.open(directory / "release-validation.tar.gz", "w:gz") as archive:
        for path in files:
            if path.is_file():
                archive.add(path, arcname=path.relative_to(evidence).as_posix(), recursive=False)
    metadata["qaApkSha256"] = sha256(qa_apk)
    metadata["releaseSmokeReportSha256"] = sha256(report_file)
    (directory / "BUILD.json").write_text(json.dumps(metadata, ensure_ascii=False, indent=2) + "\n")
    checksums(directory)


def publish(repo, directory, qa_apk, report_file):
    repo = repository(repo)
    directory = Path(directory)
    verify_assets(directory)
    metadata = read_json(directory / "BUILD.json")
    version, code, commit = metadata["version"], metadata["versionCode"], metadata["commit"]
    if {path.name for path in directory.iterdir()} != public_files(version, True, bool(metadata.get("distributions"))):
        raise ValueError("Only the approved public release assets may be uploaded")
    validate_inputs(version, code)
    validate_commit(commit)
    if (metadata.get("schemaVersion") != 1 or metadata.get("package") != PACKAGE or metadata.get("abi") != "arm64-v8a"
            or metadata.get("buildType") != "release" or metadata.get("minified") is not True or metadata.get("prerelease") is not ("-" in version)):
        raise ValueError("Invalid public build metadata")
    apk = directory / metadata["apk"]
    if metadata.get("apk") != apk.name or metadata.get("apkSha256") != sha256(apk):
        raise ValueError("BUILD metadata does not identify the public APK")
    if (metadata.get("qaApkSha256") != sha256(qa_apk) or metadata.get("releaseSmokeReportSha256") != sha256(report_file)
            or metadata.get("correspondingSourceSha256") != sha256(directory / "native-runtime-sources.tar.gz")):
        raise ValueError("Finalized provenance differs from supplied files")
    smoke = read_json(report_file)
    if metadata.get("distributions"):
        validate_matrix_smoke(directory, metadata, smoke)
    else:
        validate_smoke(smoke, qa_apk, apk, metadata)
    with tarfile.open(directory / "release-validation.tar.gz") as evidence:
        reports = [member for member in evidence.getmembers() if member.name in ("report.json", "./report.json") and member.isfile()]
        if len(reports) != 1 or reports[0].size > 1_000_000:
            raise ValueError("Public smoke evidence needs the exact validated report")
        if json.loads(evidence.extractfile(reports[0]).read()) != smoke:
            raise ValueError("Public smoke report differs from the validated report")
    preflight(repo, version, code)
    tag = "v" + version
    prerelease = "-" in version
    key_kind = metadata.get("signingKeyKind")
    if key_kind not in ("release", "debug-reused-for-beta"):
        raise ValueError("BUILD must identify its actual signing key kind")
    signing_note = ("沿用现有 CI Debug 证书以保持覆盖升级兼容；尚未切换专用正式发布证书。 "
                    if key_kind == "debug-reused-for-beta" else "Signed with the configured release key. ")
    notes = (f"ZakoCoder {version} · Lite / Full · ARM64 / x86_64 {'RC 候选版' if '-rc.' in version else ('测试版' if prerelease else '正式版')}\n\n"
             + ("### 发布阶段\n\n本版本是准备转正式版的 Release Candidate，标记为 Pre-release，尚非稳定版。"
                "本阶段原则上不新增功能，重点进行问题修复、兼容适配、性能与交互优化，以及安装、升级和数据保留验收。"
                "如发现问题将发布后续 RC，验收通过后再发布正式版，不承诺固定转正日期。\n\n"
                if '-rc.' in version else ("### 发布阶段\n\n正式维护版本，聚焦问题修复、兼容适配和体验优化。维护者已授权本次发布；实际自动检查和设备覆盖以下文构建记录为准，不代表所有场景均已验收。\n\n" if not prerelease else "")) +
             release_changes(version) +
             "ZakoCoder 是面向 Android 的独立开源 AI 编码工作台，采用 Kotlin + Jetpack Compose 原生开发。"
             "在手机上管理项目、编辑代码、运行 Linux 开发工具，并审阅 AI 的工具调用与文件变更。\n\n"
             "### 主要功能\n\n"
             "- 项目创建、导入与本地目录绑定，Sora 代码编辑及 Markdown 预览。\n"
             "- 按需安装 Ubuntu 与开发工具包，最多 4 个终端会话，支持启动服务和浏览器预览。\n"
             "- 自行配置模型，支持流式对话、文件与图片引用、工具审批、Skill 和 MCP。\n"
             "- 文件差异审阅、任务检查点、项目验证命令、Git 与按需启用的实验性多语言 LSP。\n\n"
             "### 安装与开始\n\n"
             "按设备架构选择 Lite 或 Full APK 安装；Full 内置基础 Ubuntu 安装包，Lite 支持在线下载或本地导入。开发工具包仍需按需安装；代理仅支持外部 HTTP／SOCKS5 服务，不内置代理内核。SHA256SUMS.txt 可用于校验文件。升级前请先备份重要项目。"
             "首次进入可创建或导入项目；终端开发需按需安装 Ubuntu 和工具包，AI 功能需自行配置有额度的模型服务。\n\n"
             f"使用方法见 [项目介绍](https://github.com/{repo}/blob/{commit}/README.md) 和 "
             f"[Beta 测试指南](https://github.com/{repo}/blob/{commit}/docs/BETA_TESTING.md)。\n\n"
             "### 测试范围与已知限制\n\n"
             "提供 ARM64 与 x86_64 安装包，测试目标为 Android 11–17；模拟器兼容性基线不代表全部厂商真机。"
             + ("厂商系统、复杂工程及真实 16 KiB 页设备仍需持续验证。"
                if not prerelease else "最终 ARM64 Release 的真机安装、覆盖升级、Ubuntu／终端／HTTP 链路及真实 16 KiB 页设备仍待补测。") +
             "绑定目录会直接修改原文件；建议先使用测试项目。项目导出不包含会话、设置和密钥的完整备份。\n\n"
             "### 反馈问题与建议\n\n"
             f"发现问题请到 [Issues](https://github.com/{repo}/issues/new/choose) 选择“缺陷报告”，"
             "功能建议可选择对应模板。请附应用版本、手机型号和 Android 版本、复现步骤、预期与实际结果，"
             "以及脱敏截图或日志；环境问题请补充工具包安装状态。不要上传 API Key、授权头、密码或私人源码。\n\n"
             f"安全漏洞请按 [安全政策](https://github.com/{repo}/blob/{commit}/SECURITY.md) 私下报告。\n\n"
             "<details>\n<summary>构建与兼容信息</summary>\n\n"
             "Release 构建，已启用 R8，非 debuggable。" + signing_note +
             "升级需要相同签名；如提示签名不一致，请勿直接卸载以免丢失数据。\n\n"
             "已验证 Release 模拟器上的共用代码与资源；ARM64 真机和厂商系统覆盖仍有限。\n\n"
             f"提交：`{commit}` · [构建与验证记录]({metadata['workflowRun']})\n\n"
             f"[本版本完整源码](https://github.com/{repo}/archive/{commit}.tar.gz) · "
             f"[许可证](https://github.com/{repo}/blob/{commit}/LICENSE) · "
             f"[第三方声明](https://github.com/{repo}/blob/{commit}/THIRD_PARTY.md) · "
             f"[原生运行时源码](https://github.com/{repo}/tree/{commit}/native-runtime)\n\n"
             "</details>\n\n<!-- zakocoder-build\n" + json.dumps(metadata, ensure_ascii=False) + "\n-->\n")
    payload = {"tag_name": tag, "target_commitish": commit, "name": tag, "body": notes,
               "draft": True, "prerelease": prerelease, "make_latest": "false"}
    created = None
    downloads = tempfile.TemporaryDirectory(prefix="zako-beta-downloads-")
    try:
        download_directory = Path(downloads.name)
        for item in metadata.get("distributions", [{"apk": apk.name}]):
            source = directory / item["apk"]
            shutil.copyfile(source, download_directory / source.name)
        checksums(download_directory)
        with tempfile.TemporaryDirectory(prefix="zako-beta-") as temporary:
            body = Path(temporary) / "release.json"
            body.write_text(json.dumps(payload))
            created = gh_json("api", "--method", "POST", f"repos/{repo}/releases", "--input", body)
        release_id = created["id"]
        if type(release_id) is not int or not created.get("draft") or created.get("tag_name") != tag:
            raise ValueError("GitHub did not return the expected new draft")
        files = sorted(download_directory.iterdir())
        for path in files:
            # Address only this newly created draft ID. The uploads API rejects duplicate
            # asset names; there is no overwrite or tag-based race with another release.
            gh("api", "--method", "POST", f"https://uploads.github.com/repos/{repo}/releases/{release_id}/assets?name={path.name}",
               "-H", "Content-Type: application/octet-stream", "--input", path)
        remote = gh_json("api", f"repos/{repo}/releases/{release_id}")
        expected = {path.name: path for path in files}
        assets = remote.get("assets", [])
        if not remote.get("draft") or remote.get("tag_name") != tag or {asset.get("name") for asset in assets} != set(expected):
            raise ValueError("Draft asset inventory differs from prepared public assets")
        for asset in assets:
            path = expected[asset["name"]]
            if type(asset.get("id")) is not int or asset.get("size") != path.stat().st_size:
                raise ValueError("Uploaded asset size differs")
            data = gh("api", f"repos/{repo}/releases/assets/{asset['id']}", "-H", "Accept: application/octet-stream")
            if hashlib.sha256(data).hexdigest() != sha256(path):
                raise ValueError("Uploaded asset SHA-256 differs")
        # A concurrent publication must not silently make this versionCode stale.
        require_increasing_code(code, published_builds(repo))
        with tempfile.TemporaryDirectory(prefix="zako-beta-publish-") as temporary:
            body = Path(temporary) / "publish.json"
            body.write_text(json.dumps({"draft": False, "prerelease": prerelease, "make_latest": "false" if prerelease else "true"}))
            released = gh_json("api", "--method", "PATCH", f"repos/{repo}/releases/{release_id}", "--input", body)
        if released.get("draft") or released.get("prerelease") is not prerelease or released.get("target_commitish") != commit:
            raise ValueError("Published release state was not confirmed")
        print(released["html_url"])
    except BaseException:
        if isinstance(created, dict) and type(created.get("id")) is int:
            # Never delete a tag, an older draft or a release that already became public.
            current = gh_json("api", f"repos/{repo}/releases/{created['id']}", allow_missing=True)
            if current and current.get("draft") and current.get("tag_name") == tag:
                gh("api", "--method", "DELETE", f"repos/{repo}/releases/{created['id']}")
        raise
    finally:
        downloads.cleanup()


def require_publishable_target(commit, latest_main):
    """Keep automatic tagging within the token's existing workflow permissions."""
    validate_commit(commit)
    validate_commit(latest_main)
    subprocess.run(["git", "merge-base", "--is-ancestor", commit, latest_main], check=True)
    result = subprocess.run(["git", "diff", "--quiet", commit, latest_main, "--", ".github/workflows"], check=False)
    if result.returncode == 1:
        raise ValueError("Target workflow files differ from main; choose main or a commit with identical workflows")
    if result.returncode:
        raise RuntimeError("Could not verify the target workflow tree")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="command", required=True)
    resolve = sub.add_parser("resolve")
    resolve.add_argument("--target-ref", default="main")
    resolve.add_argument("--version", required=True)
    resolve.add_argument("--version-code", default="")
    resolve.add_argument("--stamp-version", action="store_true",
                         help="Append Beijing MMddHH to the base version before validation")
    resolve.add_argument("--repository", required=True)
    resolve.add_argument("--github-output", type=Path)
    meta = sub.add_parser("metadata")
    for name in ("version", "version-code", "commit", "certificate", "run-url"):
        meta.add_argument("--" + name, required=True)
    meta.add_argument("--directory", required=True, type=Path)
    meta.add_argument("--signing-key-kind", choices=("release", "debug-reused-for-beta"), default="debug-reused-for-beta")
    final = sub.add_parser("finalize")
    for name in ("directory", "qa-apk", "report"):
        final.add_argument("--" + name, required=True, type=Path)
    publish_parser = sub.add_parser("publish")
    publish_parser.add_argument("--repository", required=True)
    for name in ("directory", "qa-apk", "report"):
        publish_parser.add_argument("--" + name, required=True, type=Path)
    args = parser.parse_args()
    if args.command == "resolve":
        resolved = {}
        if args.stamp_version or args.version_code == "":
            from build_version import resolve_version
            resolved = resolve_version(args.version, "release")
        actual_version = resolved["version"] if args.stamp_version else args.version
        actual_code = version_code(args.version_code if args.version_code != "" else resolved["version_code"])
        validate_inputs(actual_version, actual_code, args.target_ref)
        latest_main = subprocess.check_output(["git", "rev-parse", "--verify", "origin/main^{commit}"], text=True).strip()
        commit = latest_main if args.target_ref == "main" else args.target_ref
        validate_commit(commit)
        require_publishable_target(commit, latest_main)
        preflight(args.repository, actual_version, actual_code)
        if args.github_output:
            with args.github_output.open("a") as output:
                output.write(f"commit={commit}\nversion={actual_version}\nversion_code={actual_code}\n")
        print(json.dumps({"commit": commit, "version": actual_version, "versionCode": actual_code}))
    elif args.command == "metadata":
        create_metadata(args.directory, args.version, args.version_code, args.commit, args.certificate, args.run_url, args.signing_key_kind)
    elif args.command == "finalize":
        finalize(args.directory, args.qa_apk, args.report)
    else:
        publish(args.repository, args.directory, args.qa_apk, args.report)


if __name__ == "__main__":
    main()
