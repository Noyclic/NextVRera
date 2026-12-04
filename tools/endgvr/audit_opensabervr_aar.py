#!/usr/bin/env python3
"""Static audit of the pinned OpenSaberVR Oculus Android AARs.

Downloads the two public source archives into a temporary directory, verifies
Git blob SHA-1 and size, reads ELF metadata with GNU readelf, then emits only
JSON/Markdown results. It never loads or executes vendor code.
"""
from __future__ import annotations

import argparse
import hashlib
import io
import json
import re
import subprocess
import tempfile
import urllib.request
import zipfile
from pathlib import Path
from typing import Any

SOURCE_REPO = "mstritt/OpenSaberVR-Quest"
SOURCE_COMMIT = "55dd1e0b91b670bcf13d28fa8f80a8fd59f8be30"
RAW_BASE = f"https://raw.githubusercontent.com/{SOURCE_REPO}/{SOURCE_COMMIT}"
UNITY_CS_REFERENCE = "https://github.com/Unity-Technologies/UnityCsReference/blob/2019.2/Editor/Mono/PlayerSettingsAndroid.bindings.cs"

AARS = [
    {
        "key": "android",
        "path": "Assets/Oculus/VR/Plugins/1.41.0/Android/OVRPlugin.aar",
        "meta_path": "Assets/Oculus/VR/Plugins/1.41.0/Android/OVRPlugin.aar.meta",
        "blob_sha": "62ef1fd821bdb2714b7dd4af712103984a23f533",
        "size": 550862,
        "android_enabled": True,
    },
    {
        "key": "android_universal_reference",
        "path": "Assets/Oculus/VR/Plugins/1.41.0/AndroidUniversal/OVRPlugin.aar",
        "meta_path": "Assets/Oculus/VR/Plugins/1.41.0/AndroidUniversal/OVRPlugin.aar.meta",
        "blob_sha": "b21f86ec985ca0976d1e292f57cb21c83d20fb34",
        "size": 1131616,
        "android_enabled": False,
    },
]
LEGACY_PREFIXES = ("vrapi_", "ovrp_")


def fetch_bytes(relative_path: str) -> bytes:
    url = f"{RAW_BASE}/{relative_path}"
    request = urllib.request.Request(
        url, headers={"User-Agent": "NextVRera-Static-Archive-Audit/1.0"}
    )
    with urllib.request.urlopen(request, timeout=60) as response:
        return response.read()


def git_blob_sha1(data: bytes) -> str:
    header = f"blob {len(data)}\0".encode("ascii")
    return hashlib.sha1(header + data).hexdigest()


def readelf(path: Path, *args: str) -> str:
    result = subprocess.run(
        ["readelf", *args, str(path)],
        check=True,
        text=True,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
    )
    return result.stdout


def parse_elf(path: Path, archive_path: str, abi_folder: str) -> dict[str, Any]:
    header = readelf(path, "-h", "-W")
    dynamic = readelf(path, "-d", "-W")
    symbols = readelf(path, "--dyn-syms", "-W")

    machine_match = re.search(r"^\s*Machine:\s*(.+?)\s*$", header, re.MULTILINE)
    class_match = re.search(r"^\s*Class:\s*(.+?)\s*$", header, re.MULTILINE)
    if not machine_match or not class_match:
        raise RuntimeError(f"Could not decode ELF header: {archive_path}")
    machine = machine_match.group(1).strip()
    elf_class = class_match.group(1).strip()

    expected_machine = {
        "arm64-v8a": ("AArch64", "ELF64"),
        "armeabi-v7a": ("ARM", "ELF32"),
        "x86": ("Intel 80386", "ELF32"),
        "x86_64": ("Advanced Micro Devices X86-64", "ELF64"),
    }.get(abi_folder)
    mismatch = bool(expected_machine and (machine != expected_machine[0] or elf_class != expected_machine[1]))

    dependencies = sorted(set(re.findall(r"\(NEEDED\).*?\[(.*?)\]", dynamic)))
    soname_match = re.search(r"\(SONAME\).*?\[(.*?)\]", dynamic)
    rpath_match = re.search(r"\(RPATH\).*?\[(.*?)\]", dynamic)
    runpath_match = re.search(r"\(RUNPATH\).*?\[(.*?)\]", dynamic)

    imported: set[str] = set()
    exported: set[str] = set()
    symbol_rows = 0
    symbol_pattern = re.compile(
        r"^\s*\d+:\s+\S+\s+\d+\s+\S+\s+(\S+)\s+(\S+)\s+(\S+)\s+(\S+)\s*(.*?)\s*$"
    )
    for line in symbols.splitlines():
        match = symbol_pattern.match(line)
        if not match:
            continue
        symbol_rows += 1
        binding, visibility, section_index, name = match.groups()
        name = name.split("@", 1)[0].strip()
        if not name or not name.startswith(LEGACY_PREFIXES):
            continue
        if binding not in ("GLOBAL", "WEAK") or visibility not in ("DEFAULT", "PROTECTED"):
            continue
        if section_index == "UND":
            imported.add(name)
        elif section_index not in ("ABS", "COM"):
            exported.add(name)

    return {
        "archive_path": archive_path,
        "abi_folder": abi_folder,
        "elf_class": elf_class,
        "machine": machine,
        "abi_folder_mismatch": mismatch,
        "file_size": path.stat().st_size,
        "sha256": hashlib.sha256(path.read_bytes()).hexdigest(),
        "dt_needed": dependencies,
        "soname": soname_match.group(1) if soname_match else None,
        "rpath": rpath_match.group(1).split(":") if rpath_match else [],
        "runpath": runpath_match.group(1).split(":") if runpath_match else [],
        "dynamic_symbol_rows_inspected": symbol_rows,
        "undefined_legacy_imports": sorted(imported),
        "defined_legacy_exports": sorted(exported),
    }


def audit_archive(entry: dict[str, Any], work_dir: Path) -> dict[str, Any]:
    data = fetch_bytes(entry["path"])
    blob_sha = git_blob_sha1(data)
    if blob_sha != entry["blob_sha"]:
        raise RuntimeError(
            f"Git blob SHA mismatch for {entry['path']}: expected {entry['blob_sha']}, got {blob_sha}"
        )
    if len(data) != entry["size"]:
        raise RuntimeError(
            f"Archive size mismatch for {entry['path']}: expected {entry['size']}, got {len(data)}"
        )

    meta = fetch_bytes(entry["meta_path"]).decode("utf-8")
    enabled_match = re.search(r"^\s*enabled:\s*([01])\s*$", meta, re.MULTILINE)
    if not enabled_match:
        raise RuntimeError(f"Could not read Android importer enabled flag: {entry['meta_path']}")
    enabled = enabled_match.group(1) == "1"
    if enabled != entry["android_enabled"]:
        raise RuntimeError(
            f"Unity importer metadata changed for {entry['path']}: "
            f"expected enabled={entry['android_enabled']}, got enabled={enabled}"
        )

    objects: list[dict[str, Any]] = []
    with zipfile.ZipFile(io.BytesIO(data)) as archive:
        for member in sorted(archive.namelist()):
            if not member.startswith("jni/") or not member.endswith(".so"):
                continue
            parts = member.split("/")
            if len(parts) != 3:
                continue
            abi = parts[1]
            object_path = work_dir / f"{entry['key']}-{abi}-{Path(member).name}"
            object_path.write_bytes(archive.read(member))
            objects.append(parse_elf(object_path, member, abi))

    by_abi_name = {
        (obj["abi_folder"], Path(obj["archive_path"]).name): obj
        for obj in objects
    }
    dependency_checks: list[dict[str, Any]] = []
    for consumer in objects:
        if "libvrapi.so" not in consumer["dt_needed"]:
            continue
        provider = by_abi_name.get((consumer["abi_folder"], "libvrapi.so"))
        imports = consumer["undefined_legacy_imports"]
        exports = provider["defined_legacy_exports"] if provider else []
        unresolved = sorted(set(imports) - set(exports)) if provider else []
        state = (
            "MISSING_BUNDLED_COMPANION" if not provider
            else "UNRESOLVED_IMPORTS" if unresolved
            else "RESOLVED_IN_APK"
        )
        dependency_checks.append({
            "abi": consumer["abi_folder"],
            "consumer": consumer["archive_path"],
            "dependency": "libvrapi.so",
            "provider": provider["archive_path"] if provider else None,
            "state": state,
            "import_count": len(imports),
            "export_count": len(exports),
            "unresolved": unresolved,
        })

    return {
        "key": entry["key"],
        "path": entry["path"],
        "git_blob_sha1": blob_sha,
        "sha256": hashlib.sha256(data).hexdigest(),
        "size": len(data),
        "unity_android_importer_enabled": enabled,
        "selection": "ACTIVE_ANDROID_IMPORTER" if enabled else "DISABLED_REFERENCE_ONLY",
        "native_objects": objects,
        "same_abi_vrapi_dependency_checks": dependency_checks,
    }


def build_markdown(report: dict[str, Any]) -> str:
    lines = [
        "# OpenSaberVR OVRPlugin AAR static audit",
        "",
        f"- Upstream repository: {SOURCE_REPO}",
        f"- Pinned upstream commit: {SOURCE_COMMIT}",
        f"- Unity AndroidTargetArchitectures: {report['android_target_architectures']}",
        "- Unity 2019.2 mapping: ARMv7=1, ARM64=2, X86=4; value 5 therefore means ARMv7 + X86, ARM64 excluded.",
        f"- Enum source: {UNITY_CS_REFERENCE}",
        "",
        "This is static archive metadata only. It is not a parse of the final distributed APK and does not prove runtime calls or successful game launch.",
    ]
    for archive in report["archives"]:
        lines += [
            "",
            f"## {archive['key']} — {archive['selection']}",
            "",
            f"- Path: {archive['path']}",
            f"- Git blob SHA-1: {archive['git_blob_sha1']}",
            f"- SHA-256: {archive['sha256']}",
            f"- Size: {archive['size']}",
            f"- Android importer enabled: {archive['unity_android_importer_enabled']}",
            "",
            "| ABI | Object | ELF class | Machine | ABI folder mismatch | DT_NEEDED | Legacy imports | Legacy exports |",
            "| --- | --- | --- | --- | --- | --- | ---: | ---: |",
        ]
        for obj in archive["native_objects"]:
            lines.append(
                f"| {obj['abi_folder']} | {Path(obj['archive_path']).name} | {obj['elf_class']} | "
                f"{obj['machine']} | {obj['abi_folder_mismatch']} | "
                f"{', '.join(obj['dt_needed']) or 'none'} | "
                f"{len(obj['undefined_legacy_imports'])} | {len(obj['defined_legacy_exports'])} |"
            )
        lines += ["", "### Same-ABI libvrapi resolution"]
        if not archive["same_abi_vrapi_dependency_checks"]:
            lines.append("- No DT_NEEDED libvrapi.so consumer found.")
        for check in archive["same_abi_vrapi_dependency_checks"]:
            lines.append(
                f"- **{check['state']}** · {check['abi']} · {check['consumer']} → "
                f"{check['dependency']} · provider {check['provider'] or 'not bundled'} · "
                f"imports {check['import_count']} / exports {check['export_count']} / "
                f"unresolved {len(check['unresolved'])}"
            )
            if check["unresolved"]:
                lines.append("  - Unresolved: " + ", ".join(check["unresolved"]))
    lines += [
        "",
        "## Interpretation",
        "",
        "- Only the ordinary Android AAR is enabled by the pinned Unity importer metadata; AndroidUniversal is retained as a disabled reference.",
        "- Project architecture settings describe intended player targets. The final APK ABI directories still need separate inspection.",
        "- Matching exports in an AAR are static package-local link evidence; they do not prove which APK libraries were packaged or loaded by Android.",
        "- No native binaries are copied into NextVRera, loaded, or executed.",
        "",
    ]
    return "\n".join(lines)


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--output-dir", default="opensaber-ovr-audit")
    args = parser.parse_args()
    output_dir = Path(args.output_dir)
    output_dir.mkdir(parents=True, exist_ok=True)

    project_settings = fetch_bytes("ProjectSettings/ProjectSettings.asset").decode("utf-8")
    architecture_match = re.search(
        r"^\s*AndroidTargetArchitectures:\s*(\d+)\s*$",
        project_settings,
        re.MULTILINE,
    )
    if not architecture_match:
        raise RuntimeError("Could not read AndroidTargetArchitectures from pinned ProjectSettings.asset")
    architecture_value = int(architecture_match.group(1))
    if architecture_value != 5:
        raise RuntimeError(f"Expected pinned Unity AndroidTargetArchitectures=5, found {architecture_value}")

    with tempfile.TemporaryDirectory(prefix="opensaber-aar-audit-") as temp:
        temp_dir = Path(temp)
        archives = [audit_archive(entry, temp_dir) for entry in AARS]

    report = {
        "upstream_repo": SOURCE_REPO,
        "upstream_commit": SOURCE_COMMIT,
        "android_target_architectures": architecture_value,
        "android_target_architecture_decode": ["ARMv7", "X86"],
        "archives": archives,
    }
    (output_dir / "opensaber-ovr-aar-audit.json").write_text(
        json.dumps(report, indent=2, sort_keys=True) + "\n",
        encoding="utf-8",
    )
    (output_dir / "opensaber-ovr-aar-audit.md").write_text(
        build_markdown(report), encoding="utf-8"
    )
    print(build_markdown(report))


if __name__ == "__main__":
    main()
