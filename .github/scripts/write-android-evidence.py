"""Bind detached Android emulator reports to their CI run and actual APK bytes."""

import argparse
import datetime
import hashlib
import json
import os
import pathlib


def describe_apk(path, package_id, channel, cert_sha256=None):
    if not path.is_file() or path.stat().st_size == 0:
        return None
    with path.open("rb") as stream:
        digest = hashlib.file_digest(stream, "sha256").hexdigest()
    return {
        "file_name": path.name,
        "package_id": package_id,
        "delivery_channel": channel,
        "size_bytes": path.stat().st_size,
        "apk_sha256": digest,
        "certificate_sha256": cert_sha256,
    }


def make_record(env, artifacts, now):
    smoke = env.get("SMOKE_OUTCOME")
    return {
        "schema_version": 1,
        "scope": "android_emulator_not_physical_phone",
        "generated_at_utc": now,
        "repository": env.get("GITHUB_REPOSITORY"),
        "head_sha": env.get("GITHUB_SHA"),
        "ref": env.get("GITHUB_REF"),
        "run_id": env.get("GITHUB_RUN_ID"),
        "run_attempt": env.get("GITHUB_RUN_ATTEMPT"),
        "android_emulator_smoke": smoke if smoke in ("success", "failure", "cancelled", "skipped") else "unknown",
        "artifacts": [entry for entry in artifacts if entry is not None],
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=pathlib.Path, required=True)
    parser.add_argument("--app", type=pathlib.Path)
    parser.add_argument("--probe", type=pathlib.Path)
    parser.add_argument("--channel", choices=("persistent_test", "runner_debug"))
    parser.add_argument("--certificate")
    args = parser.parse_args()
    artifacts = [
        describe_apk(path, package, args.channel, args.certificate)
        for path, package in ((args.app, "com.noyclic.questphonexr"),
                              (args.probe, "com.noyclic.xrclientprobe"))
        if path is not None
    ]
    now = datetime.datetime.now(datetime.timezone.utc).isoformat(timespec="seconds")
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(make_record(os.environ, artifacts, now), indent=2) + "\n",
                           encoding="utf-8")


if __name__ == "__main__":
    main()
