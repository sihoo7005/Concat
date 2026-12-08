import argparse, hashlib, json, struct, tempfile, zipfile
from pathlib import Path
def sha(b): return hashlib.sha256(b).hexdigest()
def entries(p,b):
    with zipfile.ZipFile(p) as z:
        for e in z.infolist():
            o=e.header_offset
            if b[o:o+4]!=b"PK\x03\x04": raise ValueError("Bad ZIP header")
            n,x=struct.unpack_from("<HH",b,o+26)
            s=o+30+n+x; t=s+e.compress_size
            if not 0<=s<=t<=len(b): raise ValueError("Bad range")
            if t>s: yield e.filename,s,t
def create(base,target,patch):
    a,b=base.read_bytes(),target.read_bytes()
    old={n:(s,t) for n,s,t in entries(base,a)}
    matches=[]
    for n,s,t in entries(target,b):
        if n in old:
            x,y=old[n]
            if t-s==y-x and b[s:t]==a[x:y]: matches.append((s,t,x))
    ops=[]; lit=bytearray(); pos=0
    def literal(chunk):
        if chunk:
            ops.append(["literal",len(lit),len(chunk)]); lit.extend(chunk)
    for s,t,x in sorted(matches):
        if s<pos: raise ValueError("Overlapping entries")
        literal(b[pos:s]); ops.append(["copy",x,t-s]); pos=t
    literal(b[pos:])
    m=dict(format="apk-zip-delta-v1",base_sha256=sha(a),target_sha256=sha(b),target_size=len(b),ops=ops)
    with zipfile.ZipFile(patch,"x",compression=zipfile.ZIP_DEFLATED) as z:
        z.writestr("manifest.json",json.dumps(m,separators=(",",":")))
        z.writestr("literal.bin",lit)
    print("target",len(b),"patch",patch.stat().st_size)
def apply(base,patch,out):
    a=base.read_bytes()
    with zipfile.ZipFile(patch) as z:
        m=json.loads(z.read("manifest.json")); lit=z.read("literal.bin")
    if m["format"]!="apk-zip-delta-v1" or sha(a)!=m["base_sha256"]: raise ValueError("Wrong base")
    if out.exists(): raise FileExistsError(out)
    with tempfile.NamedTemporaryFile(dir=out.parent,delete=False) as f:
        tmp=Path(f.name)
        try:
            h=hashlib.sha256(); total=0
            for k,s,n in m["ops"]:
                if k not in ("copy","literal"): raise ValueError("Bad operation")
                data=a if k=="copy" else lit
                if s<0 or n<=0 or s+n>len(data): raise ValueError("Bad range")
                total+=n
                if total>m["target_size"]: raise ValueError("Bad size")
                chunk=data[s:s+n]; f.write(chunk); h.update(chunk)
            if total!=m["target_size"] or h.hexdigest()!=m["target_sha256"]: raise ValueError("Hash mismatch")
            f.close(); tmp.rename(out)
        finally: tmp.unlink(missing_ok=True)
    print("verified",h.hexdigest())
if __name__=="__main__":
    p=argparse.ArgumentParser()
    p.add_argument("action",choices=["create","apply"])
    for n in ("base","second","output"): p.add_argument(n,type=Path)
    a=p.parse_args()
    (create if a.action=="create" else apply)(a.base,a.second,a.output)
