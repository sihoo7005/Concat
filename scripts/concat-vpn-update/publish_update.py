#!/usr/bin/env python3
"""Publish only verified Concat release artifacts to the private VPN dashboard."""
import argparse, fcntl, hashlib, json, re, shutil, subprocess, tempfile
from pathlib import Path
from apk_delta import create, apply

HOME = Path.home()
ROOT = HOME / "concat-build-artifacts"
WEB = HOME / "project/dashboard/dist/concat-updates"
FILES = HOME / "project/files"
TOOLS = HOME / "filmcraft-build/android-sdk/build-tools/34.0.0"
def sha(p): return hashlib.file_digest(p.open("rb"), "sha256").hexdigest()
def run(*args): return subprocess.check_output([str(a) for a in args], text=True)
def verify(p, version):
    run(TOOLS/"apksigner", "verify", p)
    line = run(TOOLS/"aapt", "dump", "badging", p).splitlines()[0]
    assert "name='app.concat.editor'" in line and f"versionName='{version}'" in line, line
def atomic_copy(src, dst):
    with tempfile.NamedTemporaryFile(dir=dst.parent, delete=False) as f:
        tmp = Path(f.name)
    try:
        shutil.copyfile(src, tmp)
        tmp.chmod(0o600)
        tmp.replace(dst)
    finally: tmp.unlink(missing_ok=True)
def atomic_json(obj, dst):
    with tempfile.NamedTemporaryFile(dir=dst.parent, mode="w", delete=False) as f:
        tmp = Path(f.name)
        json.dump(obj, f, separators=(",", ":"))
    try: tmp.replace(dst)
    finally: tmp.unlink(missing_ok=True)

# Keep active manifests, APKs and patches for the newest/in-progress target.
# Only delete obsolete Concat .patch files after validating all live manifests.
def prune_obsolete_patches(root=ROOT, web=WEB, dry_run=False):
    pattern = re.compile(r"concat-(\d+\.\d+\.\d+)-to-(\d+\.\d+\.\d+)(?:-v2)?\.patch")
    def version_tuple(version):
        assert re.fullmatch(r"\d+\.\d+\.\d+", version), version
        return tuple(map(int, version.split(".")))
    manifests = sorted(web.glob("*.json"))
    assert manifests, "No update manifests; refusing cleanup"
    refs, versions = set(), []
    snapshot = {}
    for path in manifests:
        assert not path.is_symlink(), path
        raw = path.read_bytes()
        snapshot[path] = raw
        data = json.loads(raw)
        assert re.fullmatch(r"[0-9a-f]{64}", data["base_sha256"])
        assert path.name == data["base_sha256"] + ".json"
        assert re.fullmatch(r"[0-9a-f]{64}", data["target_sha256"])
        versions.append(version_tuple(data["version"]))
        entries = [data]
        if "optimized" in data:
            entries.append(data["optimized"])
        for entry in entries:
            name = entry["patch"]
            match = pattern.fullmatch(name)
            assert match and match[2] == data["version"], name
            live = web / name
            assert live.is_file() and not live.is_symlink(), live
            assert live.stat().st_size == entry["size"], live
            assert sha(live) == entry["patch_sha256"], live
            refs.add(name)
    cutoff = min(versions)
    candidates = []
    for directory in (root / "patches", web):
        assert directory.is_dir() and not directory.is_symlink(), directory
        for path in directory.iterdir():
            match = pattern.fullmatch(path.name)
            if (match and path.name not in refs and version_tuple(match[2]) < cutoff
                    and path.is_file() and not path.is_symlink()):
                candidates.append((path, path.stat().st_size))
    # Fail closed if a manifest changed during the scan.
    assert set(web.glob("*.json")) == set(snapshot), "Manifest set changed"
    assert all(path.read_bytes() == raw for path, raw in snapshot.items()), "Manifest changed"
    if not dry_run:
        for path, _ in candidates:
            path.unlink()
    print("Patch cleanup", "preview" if dry_run else "complete",
          len(candidates), "files", sum(size for _, size in candidates), "bytes",
          "preserved", len(refs), "active patch names", flush=True)
    return len(candidates), sum(size for _, size in candidates)

def main(version, apk):
    assert re.fullmatch(r"0\.2\.\d+", version)
    verify(apk, version)
    WEB.mkdir(mode=0o700, exist_ok=True)
    (ROOT/"releases").mkdir(exist_ok=True)
    (ROOT/"patches").mkdir(exist_ok=True)
    target = ROOT/"releases"/f"concat-{version}-arm64.apk"
    if target.exists():
        assert sha(target) == sha(apk), "Release version already exists with different bytes"
    else: atomic_copy(apk, target)
    target_sha = sha(target)
    bases = sorted((ROOT/"baseline").glob("concat-*-arm64.apk"))+sorted((ROOT/"releases").glob("concat-*-arm64.apk"))
    for base in bases:
        old = re.fullmatch(r"concat-(\d+\.\d+\.\d+)-arm64\.apk", base.name)
        if not old or tuple(map(int,old[1].split("."))) >= tuple(map(int,version.split("."))): continue
        verify(base, old[1])
        base_sha=sha(base)
        patch=ROOT/"patches"/f"concat-{old[1]}-to-{version}.patch"
        if not patch.exists():
            with tempfile.TemporaryDirectory(dir=ROOT/"patches") as d:
                temp=Path(d)/"delta.patch"
                create(base,target,temp)
                atomic_copy(temp,patch)
        with tempfile.TemporaryDirectory(dir=ROOT) as d:
            restored=Path(d)/"restored.apk"
            apply(base,patch,restored)
            assert sha(restored)==target_sha
            verify(restored,version)
        filename=patch.name
        atomic_copy(patch, WEB/filename)
        atomic_json(dict(version=version, base_sha256=base_sha, target_sha256=target_sha,
                         patch=filename, patch_sha256=sha(patch), size=patch.stat().st_size),
                    WEB/f"{base_sha}.json")
        print("Published", filename, patch.stat().st_size, flush=True)
    print("APK",target.name,target.stat().st_size,target_sha,flush=True)
    prune_obsolete_patches()
if __name__=="__main__":
    p=argparse.ArgumentParser()
    p.add_argument("version", nargs="?")
    p.add_argument("apk", type=Path, nargs="?")
    p.add_argument("--prune-only", action="store_true")
    p.add_argument("--dry-run", action="store_true")
    a=p.parse_args()
    if a.prune_only:
        if a.version or a.apk: p.error("--prune-only does not accept a version or APK")
    elif not a.version or not a.apk or a.dry_run:
        p.error("version and APK required for publication")
    with (ROOT / ".publish-update.lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        if a.prune_only:
            prune_obsolete_patches(dry_run=a.dry_run)
        else:
            main(a.version,a.apk)
