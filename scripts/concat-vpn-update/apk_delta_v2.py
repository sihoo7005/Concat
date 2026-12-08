"""APK binary-entry deltas. Exact reconstruction, never rewrite a signed ZIP."""
import argparse, hashlib, json, struct, subprocess, tempfile, zipfile, zlib
from pathlib import Path
from apk_delta import entries, sha

MAX_ENTRY = 128 * 1024 * 1024
MAX_APK = 512 * 1024 * 1024
FORMAT = "apk-zip-delta-v2"

def deflate(raw):
    c = zlib.compressobj(6, zlib.DEFLATED, -15)
    return c.compress(raw) + c.flush()

def create(base, target, patch):
    a, b = base.read_bytes(), target.read_bytes()
    if len(a)>MAX_APK or len(b)>MAX_APK: raise ValueError("APK too large")
    old = {n:(s,t) for n,s,t in entries(base,a)}
    ops, literal, payloads, pos = [], bytearray(), {}, 0
    def add_literal(chunk):
        if chunk:
            ops.append(["literal",len(literal),len(chunk)])
            literal.extend(chunk)
    with tempfile.TemporaryDirectory() as d, zipfile.ZipFile(base) as az, zipfile.ZipFile(target) as bz:
        d=Path(d)
        for name,s,t in sorted(entries(target,b),key=lambda item:item[1]):
            if name not in old: continue
            x,y=old[name]
            if t-s==y-x and a[x:y]==b[s:t]:
                add_literal(b[pos:s]); ops.append(["copy",x,t-s]); pos=t
                continue
            ae,be=az.getinfo(name),bz.getinfo(name)
            if be.compress_size<65536 or not 0<ae.file_size<=MAX_ENTRY or not 0<be.file_size<=MAX_ENTRY: continue
            if be.compress_type not in (zipfile.ZIP_STORED,zipfile.ZIP_DEFLATED): continue
            new=bz.read(be)
            # Only adopt a recompression recipe whose bytes are proven identical.
            if (deflate(new) if be.compress_type==8 else new)!=b[s:t]: continue
            ref=d/"ref"; raw=d/"raw"; z=d/"delta.zst"
            ref.write_bytes(az.read(ae)); raw.write_bytes(new)
            subprocess.run(["zstd","-q","-f","-3","-T1","--patch-from="+str(ref),str(raw),"-o",str(z)],check=True)
            delta=z.read_bytes()
            if len(delta)+512>=0.9*(t-s): continue
            member=f"entry-{len(payloads)}.zst"
            payloads[member]=delta
            add_literal(b[pos:s])
            ops.append(["zstd-entry",name,member,ae.file_size,be.file_size,t-s,be.compress_type])
            pos=t
        add_literal(b[pos:])
    m=dict(format=FORMAT,base_sha256=sha(a),target_sha256=sha(b),target_size=len(b),ops=ops)
    with zipfile.ZipFile(patch,"x",compression=zipfile.ZIP_DEFLATED) as z:
        z.writestr("manifest.json",json.dumps(m,separators=(",",":")))
        z.writestr("literal.bin",literal)
        for n,data in payloads.items(): z.writestr(n,data,compress_type=zipfile.ZIP_STORED)
    print("v2",patch.stat().st_size,"bytes",len(payloads),"binary entries",flush=True)

def apply(base,patch,out):
    a=base.read_bytes()
    if out.exists():raise FileExistsError(out)
    with zipfile.ZipFile(patch) as p, zipfile.ZipFile(base) as az,tempfile.TemporaryDirectory() as d:
        d=Path(d)
        m=json.loads(p.read("manifest.json"));lit=p.read("literal.bin")
        if m["format"]!=FORMAT or m["base_sha256"]!=sha(a) or not 0<m["target_size"]<=MAX_APK:raise ValueError("Wrong base or format")
        h=hashlib.sha256();total=0
        try:
            with out.open("xb") as f:
                for op in m["ops"]:
                    if op[0] in ("copy","literal"):
                        _,s,n=op;data=a if op[0]=="copy" else lit
                        if not 0<=s<len(data) or not 0<n<=len(data)-s:raise ValueError("Bad span")
                        chunk=data[s:s+n]
                    elif op[0]=="zstd-entry":
                        _,name,member,oldsize,newsize,compressed,method=op
                        if not 0<oldsize<=MAX_ENTRY or not 0<newsize<=MAX_ENTRY or method not in (0,8):raise ValueError("Invalid entry")
                        old=az.read(name)
                        if len(old)!=oldsize:raise ValueError("Wrong reference")
                        ref=d/"ref";z=d/"delta.zst";raw=d/"raw"
                        ref.write_bytes(old);z.write_bytes(p.read(member))
                        subprocess.run(["zstd","-q","-f","-d","--patch-from="+str(ref),str(z),"-o",str(raw)],check=True)
                        data=raw.read_bytes()
                        if len(data)!=newsize:raise ValueError("Wrong raw length")
                        chunk=deflate(data) if method==8 else data
                        if len(chunk)!=compressed:raise ValueError("Wrong recompressed length")
                    else:raise ValueError("Bad operation")
                    total+=len(chunk)
                    if total>m["target_size"]:raise ValueError("Oversize result")
                    f.write(chunk);h.update(chunk)
                if total!=m["target_size"] or h.hexdigest()!=m["target_sha256"]:raise ValueError("Hash mismatch")
        except BaseException:
            out.unlink(missing_ok=True)
            raise
    print("v2 restored",h.hexdigest(),flush=True)

if __name__=="__main__":
    p=argparse.ArgumentParser()
    p.add_argument("action",choices=["create","apply"])
    for n in ("base","second","output"):p.add_argument(n,type=Path)
    a=p.parse_args()
    (create if a.action=="create" else apply)(a.base,a.second,a.output)
