#!/usr/bin/env python3
"""Add a verified v2 patch for 0.2.44 clients, retaining the v1 update."""
import json, tempfile
from pathlib import Path
from apk_delta_v2 import create, apply
from publish_update import ROOT, WEB, sha, verify, atomic_copy, atomic_json, run, TOOLS
base=ROOT/"releases/concat-0.2.44-arm64.apk"
target=ROOT/"releases/concat-0.2.45-arm64.apk"
verify(base,"0.2.44"); verify(target,"0.2.45")
base_hash=sha(base); target_hash=sha(target)
meta_path=WEB/f"{base_hash}.json"
meta=json.loads(meta_path.read_text())
assert meta["version"]=="0.2.45" and meta["base_sha256"]==base_hash and meta["target_sha256"]==target_hash
name="concat-0.2.44-to-0.2.45-v2.patch"
with tempfile.TemporaryDirectory(dir=ROOT) as d:
    patch=Path(d)/name
    restored=Path(d)/"restored.apk"
    create(base,target,patch)
    apply(base,patch,restored)
    assert sha(restored)==target_hash
    verify(restored,"0.2.45")
    def cert(p):
        return [line for line in run(TOOLS/"apksigner","verify","--print-certs",p).splitlines() if "certificate SHA-256 digest:" in line]
    assert cert(base) and cert(base)==cert(restored)
    if patch.stat().st_size>=meta["size"]:
        print("v2 patch not smaller; retained v1")
        raise SystemExit(0)
    atomic_copy(patch,ROOT/"patches"/name)
    atomic_copy(patch,WEB/name)
    meta["optimized"]=dict(patch=name,size=patch.stat().st_size,patch_sha256=sha(patch))
    atomic_json(meta,meta_path)
    print("Verified optimized publication:",name,patch.stat().st_size,"bytes")
