package app.concat.editor

import app.concat.editor.ui.editor.EditorViewModel
import app.concat.editor.ui.editor.clipWave
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom

internal data class McpState(val enabled: Boolean = false, val token: String = "", val error: String = "")

/** Local-only, opt-in, read-only MCP endpoint. No arbitrary paths or engine methods. */
internal class MobileMcp(private val app: ConcatApplication) {
    companion object { const val PORT = 8742 }
    private val state = MutableStateFlow(McpState())
    val status: StateFlow<McpState> = state
    @Volatile var activeProject: String? = null
    @Volatile var activeEditor: EditorViewModel? = null
    private val permissionPrefs = app.getSharedPreferences("concat_remote_permissions", android.content.Context.MODE_PRIVATE)
    private val writes = MutableStateFlow(false)
    val remoteWrites: StateFlow<Boolean> = writes
    private val videoWrites = MutableStateFlow(false)
    val remoteVideoWrites: StateFlow<Boolean> = videoWrites
    private val frameSharing = MutableStateFlow(false)
    val remoteFrames: StateFlow<Boolean> = frameSharing
    private val audioSharing = MutableStateFlow(false)
    val remoteAudio: StateFlow<Boolean> = audioSharing
    private data class Recognition(val job:String,val path:String,val revision:String,val trackId:String)
    @Volatile private var recognition: Recognition? = null
    private val captionEvents = java.util.concurrent.ConcurrentHashMap<String,JSONObject>()
    init {
        app.scope.launch {
            app.api.rawEvents.collect { event ->
                if(event.optString("event") in setOf("captions.done","captions.failed")) {
                    if(captionEvents.size>=32) captionEvents.clear()
                    captionEvents[event.optString("job")]=event
                }
            }
        }
    }
    // The relay grants its scoped access only after authenticated connection.
    @Synchronized fun grantRelayPermissions() {
        writes.value=true; videoWrites.value=true; frameSharing.value=true; audioSharing.value=true
    }
    @Synchronized fun clearRelayPermissions() {
        writes.value=false; videoWrites.value=false; frameSharing.value=false; audioSharing.value=false
        permissionPrefs.edit().clear().commit()
    }

    @Volatile private var server: ServerSocket? = null
    @Volatile private var peer: Socket? = null

    @Synchronized fun start() {
        if (server != null) return
        try {
            val listener = ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), PORT), 4)
            }
            val token = ByteArray(32).also { SecureRandom().nextBytes(it) }
                .joinToString("") { "%02x".format(it.toInt() and 255) }
            server = listener
            state.value = McpState(true, token)
            app.scope.launch(Dispatchers.IO) {
                try {
                    while (!listener.isClosed) {
                        val socket = listener.accept()
                        synchronized(this@MobileMcp) {
                            if (server !== listener) socket.close() else peer = socket
                        }
                        try { socket.use { handle(it, token) } } catch (_: Exception) { }
                        synchronized(this@MobileMcp) { if (peer === socket) peer = null }
                    }
                } catch (_: Exception) {
                } finally {
                    synchronized(this@MobileMcp) {
                        if (server === listener) {
                            server = null
                            state.value = McpState(error = "Local MCP stopped")
                        }
                    }
                    runCatching { listener.close() }
                }
            }
        } catch (e: Exception) { state.value = McpState(error = e.message ?: "Cannot start MCP") }
    }

    @Synchronized fun stop() {
        runCatching { peer?.close() }
        runCatching { server?.close() }
        peer = null
        server = null
        state.value = McpState()
    }

    private fun line(input: DataInputStream): String {
        val bytes = java.io.ByteArrayOutputStream()
        while (bytes.size() < 8192) {
            val n = input.read()
            if (n < 0) error("Incomplete HTTP header")
            if (n == 10) return bytes.toString("US-ASCII").trimEnd('\r')
            bytes.write(n)
        }
        error("Header too long")
    }

    private fun respond(socket: Socket, status: String, body: String = "") {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val out = socket.getOutputStream()
        out.write(("HTTP/1.1 " + status + "\r\nContent-Type: application/json\r\n" +
            "Content-Length: " + bytes.size + "\r\nConnection: close\r\nCache-Control: no-store\r\n\r\n").toByteArray(Charsets.US_ASCII))
        out.write(bytes)
        out.flush()
    }

    private suspend fun handle(socket: Socket, token: String) {
        socket.soTimeout = 5000
        val input = DataInputStream(BufferedInputStream(socket.getInputStream()))
        val first = line(input).split(" ")
        val headers = mutableMapOf<String, String>()
        var ended = false
        repeat(32) {
            if (!ended) {
                val l = line(input)
                if (l.isEmpty()) ended = true
                else {
                    val i = l.indexOf(':')
                    require(i > 0)
                    val k = l.substring(0, i).trim().lowercase()
                    require(k !in headers)
                    headers[k] = l.substring(i + 1).trim()
                }
            }
        }
        if (!ended || first.size != 3 || first[1] != "/mcp") { respond(socket, "400 Bad Request"); return }
        if (headers["host"] !in listOf("127.0.0.1:$PORT", "localhost:$PORT") || headers.containsKey("origin")) {
            respond(socket, "403 Forbidden"); return
        }
        val supplied = headers["authorization"] ?: ""
        if (!MessageDigest.isEqual(supplied.toByteArray(), ("Bearer " + token).toByteArray())) {
            respond(socket, "401 Unauthorized"); return
        }
        if (first[0] != "POST") { respond(socket, "405 Method Not Allowed"); return }
        val length = headers["content-length"]?.toIntOrNull() ?: -1
        if (length !in 1..131072 || headers.containsKey("transfer-encoding")) {
            respond(socket, "400 Bad Request"); return
        }
        val bytes = ByteArray(length)
        input.readFully(bytes)
        val request = try { JSONObject(String(bytes, Charsets.UTF_8)) }
            catch (_: Exception) { respond(socket, "400 Bad Request"); return }
        if (request.optString("jsonrpc") != "2.0") { respond(socket, "400 Bad Request"); return }
        if (!request.has("id")) { respond(socket, "202 Accepted"); return }
        val id = request.opt("id") ?: JSONObject.NULL
        val reply = JSONObject().put("jsonrpc", "2.0").put("id", id)
        val params = request.optJSONObject("params") ?: JSONObject()
        try {
            val result = when (request.optString("method")) {
                "initialize" -> {
                    val asked = params.optString("protocolVersion")
                    val version = if (asked in listOf("2025-03-26", "2025-06-18", "2025-11-25")) asked else "2025-03-26"
                    JSONObject().put("protocolVersion", version)
                        .put("capabilities", JSONObject().put("tools", JSONObject().put("listChanged", false)))
                        .put("serverInfo", JSONObject().put("name", "concat-android").put("version", BuildConfig.VERSION_NAME))
                }
                "ping" -> JSONObject()
                "tools/list" -> JSONObject().put("tools", tools())
                "tools/call" -> {
                    try {
                        val value = callTool(params.optString("name"), params.optJSONObject("arguments") ?: JSONObject(), false)
                        content(value.toString(), false)
                    } catch (e: Exception) { content(e.message ?: "Tool failed", true) }
                }
                else -> {
                    reply.put("error", JSONObject().put("code", -32601).put("message", "Method not found"))
                    null
                }
            }
            if (result != null) reply.put("result", result)
        } catch (_: Exception) {
            reply.put("error", JSONObject().put("code", -32603).put("message", "Internal error"))
        }
        respond(socket, "200 OK", reply.toString())
    }

    internal suspend fun relayRequest(request: JSONObject): JSONObject {
        val result = JSONObject().put("jsonrpc", "2.0").put("id", request.get("id"))
        val params = request.optJSONObject("params") ?: JSONObject()
        val answer = when (request.optString("method")) {
            "tools/list" -> JSONObject().put("tools", tools())
            "tools/call" -> try {
                val arguments = params.optJSONObject("arguments") ?: JSONObject()
                if (params.optString("name") == "audio_sample") audioSample(arguments)
                else if (params.optString("name") == "video_frame") videoFrame(arguments)
                else content(callTool(params.optString("name"), arguments, true).toString(), false)
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { content(e.message ?: "Tool failed", true) }
            else -> return result.put("error", JSONObject().put("code", -32601).put("message", "Method not permitted"))
        }
        return result.put("result", answer)
    }

    private suspend fun videoFrame(args: JSONObject): JSONObject {
        require(frameSharing.value) { "Enable remote frame sharing first" }
        val editor = activeEditor ?: error("Open a project first")
        val view = app.api.get(editor.path)
        val revision = captionRevision(editor.mcpSession,view)
        require(args.getString("revision")==revision) { "Project changed; read timeline again" }
        val at = args.getDouble("time")
        require(at.isFinite() && at>=0 && at<view.duration && view.width>0 && view.height>0)
        val ratio = minOf(1.0, 640.0/maxOf(view.width,view.height))
        val w = (view.width*ratio).toInt().coerceAtLeast(2)
        val h = (view.height*ratio).toInt().coerceAtLeast(2)
        val file = java.io.File.createTempFile("mcp-frame-", ".png", app.cacheDir)
        try {
            require(frameSharing.value && activeEditor===editor)
            kotlinx.coroutines.withContext(Dispatchers.IO) {
                app.api.previewFrameTo(editor.path, at, file.absolutePath,w,h)
            }
            require(frameSharing.value && activeEditor===editor && captionRevision(editor.mcpSession, app.api.get(editor.path))==revision) { "Project or permission changed" }
            require(file.length() in 1L..1200000L) { "Frame missing or too large" }
            val encoded = android.util.Base64.encodeToString(file.readBytes(),android.util.Base64.NO_WRAP)
            return content(JSONObject().put("time",at).put("width",w).put("height",h).put("revision",revision).put("mode","composited timeline preview").toString(),false).apply {
                getJSONArray("content").put(JSONObject().put("type","image").put("mimeType","image/png").put("data",encoded))
            }
        } finally { file.delete() }
    }

    private suspend fun audioSample(args: JSONObject): JSONObject {
        require(audioSharing.value) { "Enable remote audio sharing in Concat settings first" }
        val editor = activeEditor ?: error("Open a project in Concat first")
        val view = app.api.get(editor.path)
        val clip = view.clip(args.getString("clipId")) ?: error("Unknown clip")
        require(clip.kind.hasSound && clip.speed.isFinite() && clip.speed > 0) { "Clip has no supported audio" }
        val media = view.mediaOf(clip) ?: error("Missing media")
        val from = args.getDouble("from")
        val to = args.getDouble("to")
        require(from.isFinite() && to.isFinite() && from >= 0 && to > from && to <= clip.duration && to-from <= 5.0)
        val sourceA=clip.sourceTime(from); val sourceB=clip.sourceTime(to)
        val sourceStart=minOf(sourceA,sourceB); val sourceEnd=maxOf(sourceA,sourceB)
        require(sourceStart >= 0 && sourceEnd-sourceStart <= 5.000001)
        require(audioSharing.value && activeEditor === editor) { "Project or permission changed" }
        val sample = kotlinx.coroutines.withContext(Dispatchers.IO) {
            readMcpAudio(media.path, sourceStart, sourceEnd, to-from) { clip.sourceTime(from+it) }
        }
        require(audioSharing.value && activeEditor === editor) { "Project or permission changed" }
        val encoded = sample.remove("data") as String
        sample.put("clipId",clip.id).put("timelineStart",clip.start+from).put("timelineEnd",clip.start+to)
            .put("speed",1.0).put("levelMeaning","RMS energy; not speech or laughter classification")
        return content(sample.toString(),false).apply {
            getJSONArray("content").put(JSONObject().put("type","audio").put("mimeType","audio/wav").put("data",encoded))
        }
    }

    private fun content(text: String, error: Boolean) = JSONObject().put("isError", error)
        .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", text)))

    private fun tool(name: String, description: String, props: JSONObject = JSONObject(), required: JSONArray = JSONArray()) =
        JSONObject().put("name", name).put("description", description)
            .put("inputSchema", JSONObject().put("type", "object").put("properties", props)
                .put("required", required).put("additionalProperties", false))
            .put("annotations", JSONObject().put("readOnlyHint", true).put("destructiveHint", false))

    private fun field(type: String, description: String) = JSONObject().put("type", type).put("description", description)
    private fun tools() = JSONArray()
        .put(tool("concat_version", "Get Android editor and engine version."))
        .put(tool("timeline_read", "Read the currently open project, clips, caption text and timeline seconds."))
        .put(tool("caption_transcribe", "Transcribe a selected timeline range for review. Results have absolute timeline seconds; add approved non-overlapping cues with caption_batch.",
            JSONObject().put("action",field("string","start, status or cancel"))
                .put("revision",field("string","Current timeline revision, required for start"))
                .put("clipId",field("string","Unmuted audio or video clip"))
                .put("trackId",field("string","Unlocked destination caption track"))
                .put("start",field("number","Absolute timeline start"))
                .put("end",field("number","Absolute timeline end"))
                .put("model",field("string","Installed transcription model, optional"))
                .put("language",field("string","Language code, optional")),JSONArray().put("action")))
        .put(tool("audio_waveform", "Read audio amplitude peaks from one existing clip. Times are seconds relative to the clip on the timeline, max 60 seconds per call.",
            JSONObject().put("clipId", field("string", "ID from timeline_read"))
                .put("from", field("number", "Clip-relative timeline start in seconds"))
                .put("to", field("number", "Clip-relative timeline end in seconds")),
            JSONArray().put("clipId").put("from").put("to")))

    private suspend fun callTool(name: String, args: JSONObject, remote: Boolean): JSONObject {
        if (name == "concat_version") {
            val v = app.api.version()
            return JSONObject().put("appVersion", BuildConfig.VERSION_NAME).put("engineVersion", v.concat)
                .put("apiVersion", v.apiVersion).put("mode", if (remote && writes.value) "remote-caption-edit" else "read-only")
        }
        if(name=="caption_transcribe") {
            require(remote && writes.value && audioSharing.value) { "Enable caption editing and remote audio sharing" }
            val editor=activeEditor ?: error("Open a project first")
            when(args.getString("action")) {
                "start" -> {
                    val before=app.api.get(editor.path)
                    val revision=captionRevision(editor.mcpSession,before)
                    require(args.getString("revision")==revision && activeEditor===editor) { "Project changed; read timeline again" }
                    val clip=before.clip(args.getString("clipId")) ?: error("Unknown clip")
                    require(clip.kind.hasSound && !clip.muted && before.tracks.any { it.id==clip.trackId && !it.muted }) { "Choose an unmuted audio clip" }
                    val track=args.getString("trackId")
                    require(before.tracks.any { it.id==track && it.captions!=null && !it.locked }) { "Choose an unlocked caption track" }
                    val start=args.getDouble("start");val end=args.getDouble("end")
                    require(start.isFinite()&&end.isFinite()&&start>=clip.start&&end<=clip.end&&end>start) { "Range must be inside the selected clip" }
                    val model=if(args.has("model")) args.getString("model") else {
                        val models=app.api.models().transcribers
                        models.lastOrNull { it.downloaded && it.id.startsWith("large-v3-turbo") }?.id
                            ?: models.firstOrNull { it.downloaded }?.id ?: error("Install a transcription model first")
                    }
                    require(activeEditor===editor && writes.value && audioSharing.value && captionRevision(editor.mcpSession,app.api.get(editor.path))==revision) { "Project or permission changed" }
                    val job=app.api.captionsTranscribe(editor.path,clip.id,model,args.optString("language").ifBlank { null },start,end)
                    recognition=Recognition(job,editor.path,revision,track)
                    return JSONObject().put("job",job).put("status","started")
                }
                "status","cancel" -> {
                    val current=recognition ?: error("No transcription started by MCP")
                    require(current.path==editor.path && activeEditor===editor) { "Project changed" }
                    if(args.getString("action")=="cancel") { app.api.captionsCancel(current.job);return JSONObject().put("status","cancelling") }
                    val event=captionEvents[current.job] ?: return JSONObject().put("status","running")
                    if(event.optString("event")=="captions.failed") return JSONObject().put("status","failed").put("error",event.optJSONObject("error")?:JSONObject())
                    val view=app.api.get(editor.path)
                    require(captionRevision(editor.mcpSession,view)==current.revision) { "Project changed; transcribe again" }
                    require(view.tracks.any { it.id==current.trackId && !it.locked && it.captions!=null }) { "Caption track unavailable" }
                    val existing=view.clips.filter { it.trackId==current.trackId }
                    val input=event.optJSONArray("segments")?:JSONArray();val available=JSONArray()
                    for(i in 0 until input.length()) {
                        val s=input.getJSONObject(i);val a=s.optDouble("start");val b=s.optDouble("end")
                        if(a.isFinite()&&b.isFinite()&&b-a>=0.04&&s.optString("text").isNotBlank()&&existing.none { it.start<b && it.end>a }) available.put(s)
                    }
                    return JSONObject().put("status","ready").put("revision",current.revision).put("trackId",current.trackId).put("segments",available).put("skipped",input.length()-available.length())
                        .apply { event.optJSONObject("diagnostics")?.let { put("diagnostics", it) } }
                }
                else -> error("Use start, status or cancel")
            }
        }
        if (name in setOf("caption_batch","video_batch","track_edit","edit_history","keyframe_edit","wave_edit","ripple_edit")) {
            fun permitted() = remote && when(name) {
                "caption_batch" -> writes.value
                "video_batch" -> videoWrites.value
                "track_edit", "ripple_edit", "keyframe_edit", "wave_edit" -> videoWrites.value && writes.value
                else -> writes.value || videoWrites.value
            }
            require(permitted()) { "Enable the corresponding remote editing permission in Concat settings first" }
            val editor = activeEditor ?: error("Open a project in Concat first")
            val view = editor.remoteEdit({ permitted() && activeEditor === editor }, args.getString("revision")) { before ->
                when (name) {
                    "keyframe_edit","wave_edit","ripple_edit" -> {
                        val command=when(name){
                            "keyframe_edit"->keyframeCommand(before,args)
                            "wave_edit"->waveCommand(before,args)
                            else->rippleCommand(before,args)
                        }
                        app.api.apply(editor.path,command)
                    }
                    "caption_batch", "video_batch", "track_edit" -> {
                        if(name=="video_batch") {
                            val ops=args.getJSONArray("operations")
                            if((0 until ops.length()).any{ops.getJSONObject(it).optString("action")=="layout"}) {
                                require(ops.length()==1){"Layout must be a separate request"}
                                val plan=layoutEdit(before,ops.getJSONObject(0))
                                val after=app.api.apply(editor.path,plan.command)
                                if(!plan.verify(after)){
                                    if(captionRevision(editor.mcpSession,before)!=captionRevision(editor.mcpSession,after))app.api.undo(editor.path)
                                    error("Layout verification failed; reverted")
                                }
                                return@remoteEdit after
                            }
                            if((0 until ops.length()).any{ops.getJSONObject(it).optString("action")=="overlay"}) {
                                require(ops.length()==1){"Overlay must be a separate request"}
                                return@remoteEdit createOverlay(app.api,editor.path,before,ops.getJSONObject(0))
                            }
                        }
                        val plan = when(name) {
                            "track_edit" -> trackEdit(before,args)
                            "video_batch" -> videoBatch(before,args.getJSONArray("operations"))
                            else -> captionBatch(before,args.getJSONArray("operations"))
                        }
                        val after = app.api.apply(editor.path, plan.command)
                        if (!plan.verify(after)) {
                            if (captionRevision(editor.mcpSession,before) != captionRevision(editor.mcpSession,after)) app.api.undo(editor.path)
                            error("Edit verification failed; reverted. Read timeline again.")
                        }
                        after
                    }
                    else -> when (args.getString("action")) {
                        "undo" -> { require(before.canUndo); app.api.undo(editor.path) }
                        "redo" -> { require(before.canRedo); app.api.redo(editor.path) }
                        else -> error("Use undo or redo")
                    }
                }
            }
            return JSONObject().put("revision", captionRevision(editor.mcpSession, view)).put("clipCount", view.clips.size)
                .put("canUndo",view.canUndo).put("canRedo",view.canRedo).put("status","applied; read timeline again for current IDs")
        }
        require(name == "timeline_read" || name == "audio_waveform") { "Unknown tool" }
        val path = activeProject ?: error("Open a project in Concat first")
        val view = app.api.get(path)
        require(activeProject == path) { "Project changed" }
        if (name == "timeline_read") {
            val captions = view.tracks.filter { it.captions != null }.map { it.id }.toSet()
            val clips = JSONArray()
            for (c in view.clips.take(2000)) {
                clips.put(JSONObject().put("id", c.id).put("trackId", c.trackId).put("kind", c.kind.name)
                    .put("name", c.name).put("start", c.start).put("end", c.end).put("sourceStart", c.sourceStart)
                    .put("viewport",readViewport(c)?:JSONObject.NULL).put("roundness",readRoundness(c)).put("border",readBorder(c)?:JSONObject.NULL).put("mediaId",c.mediaId).put("muted",c.muted).put("volume",c.volume).put("crop",c.crop ?: JSONObject.NULL).put("speed", c.speed).put("scale",c.scale).put("offsetX",c.offsetX).put("offsetY",c.offsetY).put("rotation",c.rotation).put("isCaption", c.trackId in captions)
                    .put("text", c.text?.optString("content") ?: "").apply { if(c.text!=null) put("textStyle",c.text).put("motion",c.motion ?: JSONObject.NULL) }
                    .put("keyframes",JSONObject().apply{c.keyValues.forEach{(property,keys)->put(property,JSONArray(keys.map{k->JSONObject().put("at",k.at).put("value",k.value).put("ease",JSONArray(k.ease))}))}})
                    .put("keyProperties",JSONObject(c.keyProperties()))
                    .put("wave",clipWave(c)?:JSONObject.NULL))
            }
            val editor = activeEditor?.takeIf { it.path == path } ?: error("Project changed")
            val previewUi=editor.ui.value
            val previewStats=JSONObject().put("playing",previewUi.playing).put("targetFps",previewUi.previewFps.takeIf{it>0}?.toDouble()?:view.fps).apply {
                previewUi.previewBuffer?.let { put("width",it.first);put("height",it.second) }
                previewUi.previewMetrics?.let { m ->
                    put("renderer",m.renderer).put("fps",m.fps).put("decodeMs",m.decodeMs)
                        .put("drawMs",m.drawMs).put("lateFrames",m.lateFrames).put("fallbacks",m.fallbacks)
                }
            }
            return JSONObject().put("preview",previewStats).put("revision",captionRevision(editor.mcpSession,view)).put("canUndo",view.canUndo).put("canRedo",view.canRedo)
                .put("remoteEditingEnabled",writes.value).put("remoteVideoEditingEnabled",videoWrites.value).put("remoteFrameSharingEnabled",frameSharing.value).put("remoteAudioEnabled",audioSharing.value).put("captionTracks",JSONArray(captions.toList())).put("name", view.name).put("duration", view.duration).put("fps", view.fps)
                .put("width", view.width).put("height", view.height).put("clipCount", view.clips.size).put("clips", clips)
                .put("rippleMode",view.rippleMode)
                .put("tracks", JSONArray().apply { view.tracks.forEach { t -> put(JSONObject().put("id",t.id).put("visible",t.visible).put("muted",t.muted).put("isCaption",t.captions!=null).put("name",t.name).put("locked",t.locked).put("rippleGroup",t.rippleGroup)) } })
                .put("media", JSONArray().apply { view.media.take(2000).forEach { m -> put(JSONObject().put("id",m.id).put("name",m.name).put("kind",m.kind).put("duration",m.duration ?: JSONObject.NULL)) } })
        }
        val clip = view.clip(args.getString("clipId")) ?: error("Unknown clip")
        require(clip.kind.hasSound) { "Clip has no audio" }
        val media = view.mediaOf(clip) ?: error("Missing media")
        val from = args.getDouble("from")
        val to = args.getDouble("to")
        require(from.isFinite() && to.isFinite() && from >= 0 && to > from && to <= clip.duration && to-from <= 60)
        require((media.duration ?: 0.0) in 0.0..14400.0) { "Media is too long for this tool" }
        val peaks = app.api.mediaPeaks(path, media.path, 20)
        require(activeProject == path) { "Project changed" }
        val rate = peaks.perSecond.toDouble()
        require(rate.isFinite() && rate > 0 && clip.speed > 0)
        val count = kotlin.math.ceil((to-from)*rate).toInt()
        val size = minOf(peaks.min.size, peaks.max.size)
        require(count in 1..12000 && size > 0) { "No samples or too many samples" }
        val min = JSONArray()
        val max = JSONArray()
        for (i in 0 until count) {
            val a=clip.sourceTime(from+i/rate); val b=clip.sourceTime(minOf(to,from+(i+1)/rate))
            val start=kotlin.math.floor(minOf(a,b)*rate).toInt().coerceAtLeast(0)
            val end=kotlin.math.ceil(maxOf(a,b)*rate).toInt().coerceAtMost(size)
            require(start < end && start < size) { "No samples for requested interval" }
            min.put((start until end).minOf { peaks.min[it].toDouble() })
            max.put((start until end).maxOf { peaks.max[it].toDouble() })
        }
        return JSONObject().put("clipId", clip.id).put("timelineStart", clip.start+from)
            .put("secondsPerSample", 1.0/rate).put("min", min).put("max", max)
    }
}
