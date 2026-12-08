#!/usr/bin/env python3
"""Single-device MCP relay; edit permission is enforced by the device. Bind loopback; TLS terminates at trusted proxy."""
import argparse, hmac, json, os, queue, secrets, threading, time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

MAX_BODY = 2 * 1024 * 1024
MAX_REQUEST = 128 * 1024
TOOLS = {"concat_version", "timeline_read", "audio_waveform", "caption_batch", "edit_history", "audio_sample", "video_frame", "video_batch", "track_edit", "keyframe_edit", "wave_edit", "ripple_edit", "caption_transcribe"}

class Relay:
    def __init__(self):
        self.lock = threading.Lock()
        self.pending = {}
        self.jobs = queue.Queue(maxsize=4)
        self.last_seen = 0.0

    def poll(self):
        with self.lock:
            self.last_seen = time.monotonic()
        deadline = time.monotonic() + 15
        while time.monotonic() < deadline:
            try: job = self.jobs.get(timeout=max(.01, deadline-time.monotonic()))
            except queue.Empty: break
            with self.lock:
                if job["ticket"] in self.pending:
                    return job
        return None

    def answer(self, ticket, reply):
        with self.lock:
            slot = self.pending.get(ticket)
            if slot is None or slot["done"].is_set(): return False
            if not isinstance(reply, dict) or reply.get("jsonrpc") != "2.0" or reply.get("id") != slot["id"]:
                return False
            slot["reply"] = reply
            slot["done"].set()
            return True

    def request(self, body):
        ticket = secrets.token_hex(16)
        slot = {"done": threading.Event(), "id": body.get("id")}
        with self.lock:
            if time.monotonic()-self.last_seen > 35: raise RuntimeError("Concat device is offline")
            if len(self.pending) >= 4: raise RuntimeError("Relay busy")
            self.pending[ticket] = slot
        try:
            self.jobs.put_nowait({"ticket": ticket, "request": body})
            if not slot["done"].wait(45): raise RuntimeError("Device reply timed out")
            return slot["reply"]
        finally:
            with self.lock: self.pending.pop(ticket, None)

def handler(relay, device_token, mcp_token):
    class Handler(BaseHTTPRequestHandler):
        def setup(self):
            super().setup()
            self.connection.settimeout(20)

        def log_message(self,*args): pass

        def reply(self, code, obj=None):
            data = b"" if obj is None else json.dumps(obj, separators=(",",":"), ensure_ascii=False).encode()
            self.send_response(code)
            self.send_header("Content-Type","application/json")
            self.send_header("Cache-Control","no-store")
            self.send_header("Content-Length",str(len(data)))
            self.end_headers()
            self.wfile.write(data)

        def auth(self, token):
            actual=self.headers.get("Authorization","")
            return hmac.compare_digest(actual.encode(), ("Bearer "+token).encode())

        def read(self,limit):
            if self.headers.get("Transfer-Encoding"): raise ValueError()
            n=int(self.headers.get("Content-Length","0"))
            if not 0<n<=limit: raise ValueError()
            b=self.rfile.read(n)
            if len(b)!=n: raise ValueError()
            obj=json.loads(b)
            if not isinstance(obj,dict): raise ValueError()
            return obj

        def do_GET(self):
            if self.path=="/device/ping":
                if not self.auth(device_token): self.reply(401); return
                with relay.lock: relay.last_seen = time.monotonic()
                self.reply(200, {"ok":True}); return
            if self.path=="/device/poll":
                if not self.auth(device_token): self.reply(401); return
                job=relay.poll()
                self.reply(200, {"job":job})
            elif self.path=="/mcp":
                self.reply(405 if self.auth(mcp_token) else 401)
            else: self.reply(404)

        def do_POST(self):
            if self.path=="/device/result":
                if not self.auth(device_token): self.reply(401); return
                try:
                    obj=self.read(MAX_BODY)
                    ok=relay.answer(obj["ticket"],obj["reply"])
                    self.reply(200 if ok else 409,{"accepted":ok})
                except (ValueError,KeyError,TypeError): self.reply(400)
                return
            if self.path!="/mcp": self.reply(404); return
            if not self.auth(mcp_token): self.reply(401); return
            if self.headers.get("Origin"): self.reply(403); return
            try: body=self.read(MAX_REQUEST)
            except (ValueError,TypeError): self.reply(400); return
            if body.get("jsonrpc")!="2.0": self.reply(400); return
            method=body.get("method")
            ident=body.get("id")
            if "id" not in body:
                self.reply(202); return
            if not isinstance(ident,(str,int)) or isinstance(ident,bool): self.reply(400); return
            def err(code,message):
                self.reply(200,{"jsonrpc":"2.0","id":ident,"error":{"code":code,"message":message}})
            if method=="ping":
                self.reply(200,{"jsonrpc":"2.0","id":ident,"result":{}}); return
            if method=="initialize":
                params=body.get("params") or {}
                if not isinstance(params,dict): err(-32602,"Invalid params"); return
                asked=params.get("protocolVersion")
                version=asked if asked in ("2025-03-26","2025-06-18","2025-11-25") else "2025-03-26"
                self.reply(200,{"jsonrpc":"2.0","id":ident,"result":{"protocolVersion":version,"capabilities":{"tools":{"listChanged":False}},"serverInfo":{"name":"concat-relay","version":"0.2.42"}}}); return
            if method == "tools/list":
                def tool(name, desc, properties=None, required=None, writable=False):
                    return {"name":name,"description":desc,"inputSchema":{"type":"object","properties":properties or {},"required":required or [],"additionalProperties":False},"annotations":{"readOnlyHint":not writable,"destructiveHint":writable}}
                tools=[tool("caption_transcribe","Transcribe an unmuted clip interval for review. Start requires revision, clipId, trackId, start and end (absolute seconds); status returns non-overlapping segments and revision; cancel stops the job. Add approved segments with caption_batch. Requires caption editing and audio sharing.",{"action":{"type":"string","enum":["start","status","cancel"]},"revision":{"type":"string"},"clipId":{"type":"string"},"trackId":{"type":"string"},"start":{"type":"number"},"end":{"type":"number"},"model":{"type":"string"},"language":{"type":"string"}},["action"],True),
                    tool("concat_version","Get Android editor and engine version."),
                       tool("timeline_read","Read the open project timeline, clips, captions, tracks and existing media IDs without file paths. Concat 0.2.33+ includes track name and locked state. Concat 0.2.37+ includes rippleMode and tracks[].rippleGroup. Concat 0.2.38+ includes per-clip keyProperties, keyframes (at=normalized clip fraction, value, ease), and wave (object or null). Other effect chains are not exposed."),
                       tool("audio_waveform","Read clip-relative audio peaks, up to 60 seconds.",{"clipId":{"type":"string"},"from":{"type":"number"},"to":{"type":"number"}},["clipId","from","to"]),
                       tool("audio_sample","Return at most 5 source seconds of mono 16 kHz WAV audio from an open audio/video clip, plus 20 ms RMS levels and source/timeline timing. Requires explicit audio sharing permission on the device. RMS is energy, not speech classification.",{"clipId":{"type":"string"},"from":{"type":"number"},"to":{"type":"number"}},["clipId","from","to"]),
                       tool("caption_batch","Apply 1-100 caption operations as one undo step. Requires a fresh revision from timeline_read and explicit device permission. Operations: update {clipId,text?,start?,end?}; add {trackId,start,end,text}; delete {clipId}; split {clipId,at,leftText,rightText}; merge {clipIds,text}. Each includes action. Retiming preserves clip IDs and style; an exact text split preserves source style on supported app versions; on 0.2.40+ set leftText and rightText both to the original text to retain it on both sides; other splits and merges may use track defaults. Text-only clips (including titles) also support style {clipId or clipIds, preset?, style?, motion?, transform?} and copyStyle {sourceClipId, clipIds, style?}. Style operations must be separate from timing operations. MCP motion duration remains 0.04-10 seconds; the app slider and numeric input are independent. Wave is not a motion field; use wave_edit on Concat 0.2.38+. Caption timing operations remain non-ripple. Color format #RRGGBB or #RRGGBBAA; character runs use zero-based Unicode character ranges [start,end), sorted and non-overlapping. Read timeline again after editing.",{"revision":{"type":"string"},"operations":{"type":"array","minItems":1,"maxItems":100,"items":{"type":"object","properties":{"action":{"type":"string","enum":["update","add","delete","split","merge","style","copyStyle"]},"clipId":{"type":"string"},"clipIds":{"type":"array","items":{"type":"string"}},"trackId":{"type":"string"},"start":{"type":"number"},"end":{"type":"number"},"at":{"type":"number"},"text":{"type":"string"},"leftText":{"type":"string"},"rightText":{"type":"string"},"sourceClipId":{"type":"string"},"preset":{"type":"string","enum":["basic","emphasis"]},"style":{"type":"object","properties":{"fontFamily":{"type":"string","maxLength":100},"fontSize":{"type":"number","minimum":0.01,"maximum":0.3},"fontWeight":{"type":"number","minimum":100,"maximum":900},"color":{"type":"string","pattern":"^#[0-9a-fA-F]{6}([0-9a-fA-F]{2})?$"},"strokeColor":{"type":"string","pattern":"^#[0-9a-fA-F]{6}([0-9a-fA-F]{2})?$"},"strokeWidth":{"type":"number","minimum":0,"maximum":0.05},"background":{"type":"string","pattern":"^(|#[0-9a-fA-F]{6}([0-9a-fA-F]{2})?)$"},"backgroundPaddingX":{"type":"number","minimum":0,"maximum":0.15},"backgroundPaddingY":{"type":"number","minimum":0,"maximum":0.15},"backgroundRadius":{"type":"number","minimum":0,"maximum":0.15},"shadow":{"type":"boolean"},"italic":{"type":"boolean"},"underline":{"type":"boolean"},"strikethrough":{"type":"boolean"},"opacity":{"type":"number","minimum":0,"maximum":1},"align":{"type":"string","enum":["left","center","right"]},"runs":{"type":"array","items":{"type":"object","properties":{"start":{"type":"integer","minimum":0},"end":{"type":"integer","minimum":1},"color":{"type":"string","pattern":"^#[0-9a-fA-F]{6}([0-9a-fA-F]{2})?$"},"strokeColor":{"type":"string","pattern":"^#[0-9a-fA-F]{6}([0-9a-fA-F]{2})?$"},"fontScale":{"type":"number","minimum":0.25,"maximum":4},"fontWeight":{"type":"number","minimum":100,"maximum":900},"italic":{"type":"boolean"},"underline":{"type":"boolean"},"strikethrough":{"type":"boolean"}},"required":["start","end"],"additionalProperties":False},"maxItems":2000}},"additionalProperties":False},"motion":{"type":"object","properties":{"in":{"anyOf":[{"type":"object","properties":{"kind":{"type":"string","enum":["fade","slide-left","slide-right","slide-up","slide-down","zoom-in","zoom-out","pop","drop","rise","spin","flip","swing","squash"]},"seconds":{"type":"number","minimum":0.04,"maximum":10}},"required":["kind","seconds"],"additionalProperties":False},{"type":"null"}]},"out":{"anyOf":[{"type":"object","properties":{"kind":{"type":"string","enum":["fade","slide-left","slide-right","slide-up","slide-down","zoom-in","zoom-out","pop","drop","rise","spin","flip","swing","squash"]},"seconds":{"type":"number","minimum":0.04,"maximum":10}},"required":["kind","seconds"],"additionalProperties":False},{"type":"null"}]},"loop":{"anyOf":[{"type":"object","properties":{"kind":{"type":"string","enum":["pulse","heartbeat","float","wiggle","sway","jitter","spin","flicker","breathe"]},"seconds":{"type":"number","minimum":0.04,"maximum":10},"amount":{"type":"number","minimum":0,"maximum":2}},"required":["kind","seconds","amount"],"additionalProperties":False},{"type":"null"}]}},"additionalProperties":False},"transform":{"type":"object","properties":{"scale":{"type":"number","minimum":0.1,"maximum":8},"offsetX":{"type":"number","minimum":-2,"maximum":2},"offsetY":{"type":"number","minimum":-2,"maximum":2}},"additionalProperties":False}},"required":["action"],"additionalProperties":False}}},["revision","operations"],True),
                       tool("edit_history","Undo or redo the last native editor history step, including manual edits. Requires a fresh timeline revision and explicit device permission. Uncommitted effect-slider or title previews are not history entries; finish the current edit first. Concat 0.2.38+ can restore saved history after reopening a project (up to 64 steps, 24 MiB on disk).",{"revision":{"type":"string"},"action":{"type":"string","enum":["undo","redo"]}},["revision","action"],True)]
                tools += [
                    tool("video_frame","Read a composited timeline preview at a specified time in seconds, including overlays. Requires frame sharing permission and fresh revision. Returns a PNG image and metadata.",{"revision":{"type":"string"},"time":{"type":"number","minimum":0}},["revision","time"]),
                    tool("video_batch","Apply 1-30 edits to distinct existing media clips as one undo step (overlay is an exception). Concat 0.2.33+ supports audio split/trim/delete and static volume/mute, and image delete/trim/static picture transform/layout; image split is not supported. Animated transform or volume cannot be replaced through transform. Use keyframe_edit or wave_edit for those edits on Concat 0.2.38+. Other effect-chain edits are not exposed. This tool remains non-ripple. All times are absolute timeline seconds. split: at; trim: start/end (inward only except images may extend the end); delete: leaves gap; transform: scale, offsetX, offsetY (fractions of frame width/height), optional rotation, crop, muted, volume (Concat 0.2.26+ only). overlay (0.2.26+ only, alone): duplicate a simple source clip at the same time and source interval on a new top track, muted with volume zero, with optional crop, scale and offsets; two undo steps. Crop is null to clear, or all four normalized edges (each 0..0.9, opposite edges sum <=0.9). No automatic face detection. Concat 0.2.27+ supports layout (alone): viewport {left,top,right,bottom} absolute normalized OUTPUT coordinates, or null to clear, roundness 0..1. Overlay may also set viewport and roundness. Concat 0.2.29+ supports border on layout or overlay: null to clear, or {color,width}, color #RRGGBB or #RRGGBBAA, width 0..0.15 of the fitted picture short side. The border is drawn inside the picture and follows its rounded corners. A viewport stays fixed during transforms and is independent of source crop. Layout modifies only the selected video/image clip. Requires fresh revision and video editing permission. Check concat_version before using new actions or fields.",{"revision":{"type":"string"},"operations":{"type":"array","minItems":1,"maxItems":30,"items":{"type":"object","properties":{"action":{"type":"string","enum":["split","trim","delete","transform","overlay","layout"]},"clipId":{"type":"string"},"at":{"type":"number"},"start":{"type":"number"},"end":{"type":"number"},"scale":{"type":"number","minimum":0.1,"maximum":8},"offsetX":{"type":"number","minimum":-2,"maximum":2},"offsetY":{"type":"number","minimum":-2,"maximum":2},"rotation":{"type":"number","minimum":-360,"maximum":360},"muted":{"type":"boolean"},"volume":{"type":"number","minimum":0,"maximum":4},"crop":{"anyOf":[{"type":"null"},{"type":"object","properties":{"left":{"type":"number","minimum":0,"maximum":0.9},"top":{"type":"number","minimum":0,"maximum":0.9},"right":{"type":"number","minimum":0,"maximum":0.9},"bottom":{"type":"number","minimum":0,"maximum":0.9}},"required":["left","top","right","bottom"],"additionalProperties":False}]},"roundness":{"type":"number","minimum":0,"maximum":1},"border":{"anyOf":[{"type":"null"},{"type":"object","properties":{"color":{"type":"string","pattern":"^#[0-9a-fA-F]{6}([0-9a-fA-F]{2})?$"},"width":{"type":"number","minimum":0,"maximum":0.15}},"required":["color","width"],"additionalProperties":False}]},"viewport":{"anyOf":[{"type":"null"},{"type":"object","properties":{"left":{"type":"number","minimum":0,"maximum":1},"top":{"type":"number","minimum":0,"maximum":1},"right":{"type":"number","minimum":0,"maximum":1},"bottom":{"type":"number","minimum":0,"maximum":1}},"required":["left","top","right","bottom"],"additionalProperties":False}]}},"required":["action","clipId"],"additionalProperties":False}}},["revision","operations"],True)
                ]
                tools.append(tool("track_edit","Requires Concat 0.2.23 or later, fresh timeline revision, and both caption and video editing permissions. Track order is bottom to top. add (bottom optional); removeEmpty(trackId); cleanup; visible/muted(trackId,value); move(clipIds,targetTrackId,start optional, relative spacing kept); merge(trackId,targetTrackId); splitTrack(clipIds,bottom optional); duplicate(clipIds: video only); rippleInsert(trackId,mediaId,start: existing video at a boundary not crossed by any clip, shifts all tracks). Rejects overlapping destinations and incompatible track settings. Empty tracks only are deleted; merge first moves all clips. Each request is one undo step. Read timeline again. Concat 0.2.33+ also supports rename(trackId,name, max 80 chars), reorder(trackId,index, zero-based bottom-to-top), locked(trackId,value), duplicateTrack(trackId; linked clips/transitions may be refused), remove(trackId,confirmed:true; deletes the track and its clips, keeps at least one track), and insertMedia(trackId,mediaId,start; existing video/image/audio; image duration 5s; no shifting; reject overlap). Locked tracks cannot be edited; unlock explicitly first. New device file imports are not supported. This tool's move and insertMedia are non-ripple, and legacy rippleInsert shifts all tracks regardless of group or ripple mode. For group configuration, mode, group move and speed use ripple_edit on Concat 0.2.38+. Check concat_version before using these additions.",{"revision":{"type":"string"},"action":{"type":"string","enum":["add","removeEmpty","cleanup","visible","muted","move","merge","splitTrack","duplicate","rippleInsert","rename","reorder","locked","duplicateTrack","remove","insertMedia"]},"trackId":{"type":"string"},"targetTrackId":{"type":"string"},"clipIds":{"type":"array","items":{"type":"string"},"minItems":1,"maxItems":100,"uniqueItems":True},"bottom":{"type":"boolean"},"value":{"type":"boolean"},"mediaId":{"type":"string"},"start":{"type":"number","minimum":0,"maximum":86400},"name":{"type":"string","maxLength":80},"index":{"type":"integer","minimum":0},"confirmed":{"type":"boolean"}},["revision","action"],True))
                # New 0.2.38 commands share the device's revision and permission checks.
                num = lambda lo,hi: {"type":"number","minimum":lo,"maximum":hi}
                string = {"type":"string"}
                tools += [
                    tool("keyframe_edit","Concat 0.2.38+ only. Set, move or delete a single property keyframe; one native undo step. Read timeline first. at and to are fractions of the clip duration (0..1), not absolute seconds. Use the exact returned key coordinate for move/delete. set: optional value (defaults to existing/evaluated value) and ease (incoming Bezier x1,y1,x2,y2 in 0..1; defaults to existing/linear). move requires to, preserves value and easing, rejects occupied destination. Properties must appear in keyProperties for that clip. Requires both editing permissions and an unlocked track.",{"revision":string,"clipId":string,"action":{"type":"string","enum":["set","move","delete"]},"property":{"type":"string","enum":["scale","offsetX","offsetY","rotation","stretchX","stretchY","opacity","volume"]},"at":num(0,1),"to":num(0,1),"value":{"type":"number"},"ease":{"type":"array","minItems":4,"maxItems":4,"items":num(0,1)}},["revision","clipId","action","property","at"],True),
                    tool("wave_edit","Concat 0.2.38+ only. Update one picture/text clip Wave effect, preserving other effects and unspecified fields; one native undo step. Explicitly set enabled=true to enable a new Wave. Amplitude and wavelength are percentages, period seconds, phase degrees. direction: 0 vertical, 1 horizontal; edge: 0 mirror, 1 transparent. Requires fresh timeline revision, both editing permissions, unlocked track.",{"revision":string,"clipId":string,"enabled":{"type":"boolean"},"amplitude":num(0,15),"wavelength":num(5,200),"period":num(.05,10),"phase":num(0,360),"direction":{"type":"integer","enum":[0,1]},"edge":{"type":"integer","enum":[0,1]}},["revision","clipId"],True),
                    tool("ripple_edit","Concat 0.2.38+ only. Explicit group operations; each is one native undo step. mode requires on; group requires trackId,name (empty unsets, max 40 chars); renameGroup requires from,to (empty to removes group); move requires clipId,trackId,start (absolute timeline seconds; only same group, overlapping grouped time span moves together); speed requires clipId,speed (video/audio 0.1..10). Move/speed require rippleMode on. Locked tracks, collisions, linked clips, transitions and caption boundary splits may be refused. On 0.2.38, speed shifts subsequent group clips and refuses some overlaps. On 0.2.39+, speed proportionally retimes overlapping grouped captions, media and keyframes, shifts later clips, preserves caption text and IDs without splitting, and preserves media source intervals using piecewise linear time maps at boundaries. Unsupported nonlinear speed curves, speed limits, too-short clips, linked items and locks are refused atomically. Ungrouped tracks are unaffected. Read timeline again after edits. Requires both editing permissions and fresh revision. On 0.2.40+ delete requires clipId; trim requires clipId, edge (start/end), delta in seconds. Group insert is not offered.",{"revision":string,"action":{"type":"string","enum":["mode","group","renameGroup","move","speed","delete","trim"]},"on":{"type":"boolean"},"trackId":string,"name":{"type":"string","maxLength":40},"from":{"type":"string","maxLength":40},"to":{"type":"string","maxLength":40},"clipId":string,"start":num(0,86400),"speed":num(.1,10),"edge":{"type":"string","enum":["start","end"]},"delta":num(-86400,86400)},["revision","action"],True)
                ]
                self.reply(200,{"jsonrpc":"2.0","id":ident,"result":{"tools":tools}}); return
            if method != "tools/call": err(-32601,"Method not found"); return
            params=body.get("params") or {}
            if not isinstance(params,dict): err(-32602,"Invalid params"); return
            if method=="tools/call" and params.get("name") not in TOOLS:
                err(-32602,"Tool not permitted"); return
            try: self.reply(200,relay.request(body))
            except (RuntimeError,queue.Full): err(-32000,"Device offline, busy, or timed out")
    return Handler

class BoundedServer(ThreadingHTTPServer):
    daemon_threads=True
    def __init__(self,*args,**kwargs):
        self.slots=threading.BoundedSemaphore(8)
        super().__init__(*args,**kwargs)
    def process_request(self,request,address):
        if not self.slots.acquire(blocking=False):
            self.shutdown_request(request); return
        try: super().process_request(request,address)
        except BaseException:
            self.slots.release(); raise
    def process_request_thread(self,request,address):
        try: super().process_request_thread(request,address)
        finally: self.slots.release()

def main():
    p=argparse.ArgumentParser()
    p.add_argument("--credentials",type=Path,required=True)
    p.add_argument("--port",type=int,default=18778)
    a=p.parse_args()
    if a.credentials.stat().st_mode & 0o077: raise SystemExit("Credentials must be private")
    cfg=json.loads(a.credentials.read_text())
    d,m=cfg["device_token"],cfg["mcp_token"]
    if not isinstance(d,str) or not isinstance(m,str) or min(len(d),len(m))<43 or d==m: raise SystemExit("Invalid credentials")
    BoundedServer(("127.0.0.1",a.port),handler(Relay(),d,m)).serve_forever()
if __name__=="__main__": main()
