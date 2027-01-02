#!/usr/bin/env python3
"""
Checks the latest official MorpheApp/morphe-patches release for YouTube target updates
and verifies that none of the upstream fingerprints or AddOnApi signatures mirrored by
Live Stream Latency Mitigator have changed.

If no conflicts are detected and YouTube targets changed, updates Constants.kt and
.github/morphe-upstream-state.json.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import sys
import urllib.request
from pathlib import Path

UPSTREAM_REPO = "MorpheApp/morphe-patches"
UPSTREAM_CONSTANTS_PATH = "patches/src/main/kotlin/app/morphe/patches/youtube/shared/Constants.kt"
LOCAL_CONSTANTS_PATH = Path("patches/src/main/kotlin/app/lsm/patches/shared/Constants.kt")
STATE_PATH = Path(".github/morphe-upstream-state.json")

# Upstream files and the exact Kotlin object fingerprints we mirror.
WATCHED_FINGERPRINTS: dict[str, list[str]] = {
    "patches/src/main/kotlin/app/morphe/patches/youtube/video/buffer/Fingerprints.kt": [
        "ShouldContinueLoadingFingerprint",
    ],
    "patches/src/main/kotlin/app/morphe/patches/shared/misc/videoinformation/Fingerprints.kt": [
        "PlayerControllerSetTimeReferenceFingerprint",
        "PlaybackParametersSetterFingerprint",
        "ExoPlayerImplConstructorFingerprint",
        "PlaybackParametersToStringFingerprint",
    ],
    "patches/src/main/kotlin/app/morphe/patches/youtube/video/information/Fingerprints.kt": [
        "PlayerInitFingerprint",
        "SeekFingerprint",
    ],
    "patches/src/main/kotlin/app/morphe/patches/shared/Fingerprints.kt": [
        "FormatStreamModelToStringFingerprint",
        "CurrentAudioVideoFormatToStringFingerprint",
    ],
}

WATCHED_ADDON_API_PATH = (
    "extensions/youtube/src/main/java/app/morphe/extension/youtube/addon/AddOnApi.java"
)
REQUIRED_ADDON_METHODS = [
    "addNewVideoStartedListener(Runnable",
    "addVideoIdListener(Consumer<String>",
    "addVideoStateListener(Consumer<VideoState>",
    "addVideoTimeListener(LongConsumer",
]


def http_get(url: str) -> str:
    headers = {"User-Agent": "Morphe-Live-Stream-Mitigator-Sync"}
    token = os.environ.get("GITHUB_TOKEN")
    if token and "api.github.com" in url:
        headers["Authorization"] = f"Bearer {token}"
    req = urllib.request.Request(url, headers=headers)
    with urllib.request.urlopen(req, timeout=30) as resp:
        return resp.read().decode("utf-8")


def fetch_latest_tag() -> str:
    data = json.loads(http_get(f"https://api.github.com/repos/{UPSTREAM_REPO}/releases/latest"))
    return data["tag_name"]


def fetch_raw(tag: str, path: str) -> str:
    return http_get(f"https://raw.githubusercontent.com/{UPSTREAM_REPO}/{tag}/{path}")


def extract_fingerprint_block(source: str, name: str) -> str | None:
    pattern = re.compile(rf"(?:internal|private|public)?\s*object\s+{re.escape(name)}\s*:\s*Fingerprint\s*\(")
    match = pattern.search(source)
    if not match:
        return None
    start = match.start()
    idx = match.end() - 1  # points to opening '('
    depth = 0
    in_string = False
    escaped = False
    while idx < len(source):
        ch = source[idx]
        if in_string:
            if escaped:
                escaped = False
            elif ch == "\\":
                escaped = True
            elif ch == '"':
                in_string = False
        else:
            if ch == '"':
                in_string = True
            elif ch == "(":
                depth += 1
            elif ch == ")":
                depth -= 1
                if depth == 0:
                    block = source[start : idx + 1]
                    # Normalize comments and whitespace so comment-only edits don't trigger conflicts.
                    block = re.sub(r"//[^\n]*", "", block)
                    block = re.sub(r"\s+", " ", block).strip()
                    return block
        idx += 1
    return None


def sha256_text(text: str) -> str:
    return hashlib.sha256(text.encode("utf-8")).hexdigest()


def collect_upstream_hashes(tag: str) -> tuple[dict[str, str], list[str]]:
    hashes: dict[str, str] = {}
    missing: list[str] = []

    for rel_path, names in WATCHED_FINGERPRINTS.items():
        source = fetch_raw(tag, rel_path)
        for name in names:
            block = extract_fingerprint_block(source, name)
            if block is None:
                missing.append(f"{name} (missing in {rel_path})")
            else:
                hashes[name] = sha256_text(block)

    addon_source = fetch_raw(tag, WATCHED_ADDON_API_PATH)
    for sig in REQUIRED_ADDON_METHODS:
        if sig not in addon_source:
            missing.append(f"AddOnApi.{sig} (missing in {WATCHED_ADDON_API_PATH})")
    hashes["AddOnApi.requiredMethods"] = sha256_text(
        "|".join(sig for sig in REQUIRED_ADDON_METHODS if sig in addon_source)
    )

    return hashes, missing


def extract_targets_block(constants_src: str) -> str:
    marker = "targets = listOf("
    start = constants_src.find(marker)
    if start < 0:
        raise RuntimeError("Could not find 'targets = listOf(' in Constants.kt")
    idx = start + len(marker) - 1  # opening '('
    depth = 0
    while idx < len(constants_src):
        ch = constants_src[idx]
        if ch == "(":
            depth += 1
        elif ch == ")":
            depth -= 1
            if depth == 0:
                raw_block = constants_src[start : idx + 1]
                # Strip inline trailing comments for clean local Constants.kt
                lines = [re.sub(r"\s*//.*$", "", line).rstrip() for line in raw_block.splitlines()]
                return "\n".join(lines)
        idx += 1
    raise RuntimeError("Unterminated targets = listOf(...) block")


def parse_recommended_version(targets_block: str) -> str:
    # First non-experimental AppTarget version is the latest recommended stable version.
    for match in re.finditer(r"AppTarget\s*\((.*?)\)", targets_block, re.DOTALL):
        body = match.group(1)
        if "isExperimental = true" in body:
            continue
        ver = re.search(r'version\s*=\s*"([^"]+)"', body)
        if ver:
            return ver.group(1)
    return "unknown"


def update_local_constants(tag: str, upstream_targets_block: str, recommended: str) -> bool:
    local_src = LOCAL_CONSTANTS_PATH.read_text(encoding="utf-8")
    current_targets_block = extract_targets_block(local_src)
    if current_targets_block.strip() == upstream_targets_block.strip():
        return False

    updated = local_src.replace(current_targets_block, upstream_targets_block, 1)
    updated = re.sub(
        r"Latest stable recommended version:[^\n]*",
        f"Latest stable recommended version: {recommended} (synced with Morphe {tag}).",
        updated,
    )
    LOCAL_CONSTANTS_PATH.write_text(updated, encoding="utf-8")
    return True


def write_github_output(values: dict[str, str]) -> None:
    out_path = os.environ.get("GITHUB_OUTPUT")
    if not out_path:
        return
    with open(out_path, "a", encoding="utf-8") as fh:
        for key, val in values.items():
            fh.write(f"{key}={val}\n")


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--tag", help="Explicit MorpheApp/morphe-patches tag (default: latest release)")
    parser.add_argument("--init", action="store_true", help="Initialize/reset .github/morphe-upstream-state.json")
    args = parser.parse_args()

    tag = args.tag or fetch_latest_tag()
    print(f"Checking upstream {UPSTREAM_REPO} @ {tag}...")

    hashes, missing = collect_upstream_hashes(tag)
    if missing:
        print("CONFLICT: Missing expected upstream symbols:", ", ".join(missing))
        write_github_output(
            {
                "status": "conflict",
                "upstream_tag": tag,
                "changed_fingerprints": ", ".join(missing),
            }
        )
        return 0

    if args.init or not STATE_PATH.exists():
        STATE_PATH.parent.mkdir(parents=True, exist_ok=True)
        STATE_PATH.write_text(
            json.dumps({"last_verified_tag": tag, "hashes": hashes}, indent=2) + "\n",
            encoding="utf-8",
        )
        print(f"Initialized {STATE_PATH} for {tag}.")
        write_github_output({"status": "up_to_date", "upstream_tag": tag})
        return 0

    state = json.loads(STATE_PATH.read_text(encoding="utf-8"))
    prev_hashes: dict[str, str] = state.get("hashes", {})
    changed = [name for name, h in hashes.items() if prev_hashes.get(name) != h]
    if changed:
        print("CONFLICT: Upstream fingerprints changed:", ", ".join(changed))
        write_github_output(
            {
                "status": "conflict",
                "upstream_tag": tag,
                "changed_fingerprints": ", ".join(changed),
            }
        )
        return 0

    upstream_constants = fetch_raw(tag, UPSTREAM_CONSTANTS_PATH)
    upstream_targets = extract_targets_block(upstream_constants)
    recommended = parse_recommended_version(upstream_targets)

    targets_changed = update_local_constants(tag, upstream_targets, recommended)
    if not targets_changed:
        if state.get("last_verified_tag") != tag:
            state["last_verified_tag"] = tag
            STATE_PATH.write_text(json.dumps(state, indent=2) + "\n", encoding="utf-8")
        print(f"Targets already up to date (recommended: {recommended}, Morphe {tag}).")
        write_github_output(
            {
                "status": "up_to_date",
                "upstream_tag": tag,
                "recommended_version": recommended,
            }
        )
        return 0

    state["last_verified_tag"] = tag
    state["hashes"] = hashes
    STATE_PATH.write_text(json.dumps(state, indent=2) + "\n", encoding="utf-8")
    print(f"Updated Constants.kt to Morphe {tag} (recommended YouTube: {recommended}).")
    write_github_output(
        {
            "status": "updated",
            "upstream_tag": tag,
            "recommended_version": recommended,
        }
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
