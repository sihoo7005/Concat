// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Jareer Abdullah

package app.concat.editor.ui.editor

import android.app.Application
import androidx.annotation.StringRes
import app.concat.editor.R
import app.concat.editor.styleEquals
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.SystemClock
import android.provider.OpenableColumns
import android.util.Log
import android.view.Surface
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.concat.editor.api.AppliedEffect
import app.concat.editor.api.Clip
import app.concat.editor.api.ClipBounds
import app.concat.editor.api.ClipKind
import app.concat.editor.api.Commands
import app.concat.editor.api.JobTracker
import app.concat.editor.api.ProjectView
import app.concat.editor.api.ShapeCard
import app.concat.editor.api.errorMessage
import app.concat.editor.api.wasCancelled
import app.concat.editor.concat
import app.concat.editor.captionRevision
import app.concat.editor.trackEdit
import app.concat.editor.createOverlay
import app.concat.editor.layoutEdit
import app.concat.editor.readRoundness
import app.concat.editor.layoutMasks
import app.concat.editor.engine.PreviewBridge
import app.concat.editor.engine.PreviewMetrics
import app.concat.editor.export.ExportChoice
import java.io.File
import java.io.IOException
import app.concat.editor.keyframeCommand
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import app.concat.editor.patchTextStyle
import app.concat.editor.FontLibrary
import app.concat.editor.ImportedFont

data class EditorUi(
    val view: ProjectView? = null,
    val selected: String? = null,
    val position: Double = 0.0,
    val playing: Boolean = false,
    val draftDuration:Double=0.0,
    /** The preview draws the slower way: the phone's graphics failed under it. */
    val previewSlower: Boolean = false,
    val previewMetrics: PreviewMetrics? = null,
    val previewBuffer: Pair<Int,Int>? = null,
    val previewFps: Int = 0,
    val busy: Boolean = false,
    val message: String? = null,
    /** The clip a reverse is being written for, and how far it is (0..1). */
    val reversing: Pair<String, Float>? = null,
    /** Each title's and shape's block as the engine painted it, for the transform box. */
    val bounds: Map<String, ClipBounds> = emptyMap(),
    /** The Stickers page's cards, once the engine has said them. */
    val stickers: List<ShapeCard> = emptyList(),
    val fontFamilies: List<String> = emptyList(),
    val libraryFonts: List<String> = emptyList(),
    val fontImportSerial: Int = 0,
    val importedFont: String? = null,
    /** The cover the project names, painted; none while it names none (the timeline shows its first frame). */
    val cover: Bitmap? = null,
)

/**
 * One open project: its state as the API last replied, the playhead, the
 * selection and the preview. Every edit is `edit.apply` (or undo/redo),
 * then `preview.refresh()`, and the reply is the new state, so the screen
 * never guesses. Engine calls run on the IO dispatcher, one edit at a time.
 */
class EditorViewModel(application: Application, val path: String) : AndroidViewModel(application) {
    private val app = application.concat
    private val api = app.api
    private val previewPrefs=application.getSharedPreferences("concat_preview",android.content.Context.MODE_PRIVATE)
    private val _ui = MutableStateFlow(EditorUi(previewFps=previewPrefs.getInt("fps",0).takeIf{it in listOf(0,30,60)}?:0))
    val ui: StateFlow<EditorUi> = _ui
    // Independently observed in the timeline's draw phase, not by the entire editor.
    private val _timelinePosition = MutableStateFlow(0.0)
    val timelinePosition: StateFlow<Double> = _timelinePosition
    val exports get() = app.exports
    val models get() = app.models

    @Volatile private var preview: PreviewBridge? = null
    /** The surface waiting for the preview, when it came first. */
    private var pending: Triple<Surface, Int, Int>? = null
    private val edits = Mutex()
    @Volatile private var importedLibrary: List<ImportedFont> = emptyList()
    private fun fontCommands(family: String): List<JSONObject> = importedLibrary.firstOrNull { family in it.families }?.let { listOf(Commands.addFont(it.families.first(),it.file.absolutePath)) } ?: emptyList()
    internal val mcpSession = java.util.UUID.randomUUID().toString()
    private val seeks = Channel<Double>(Channel.CONFLATED)
    private val transport = Mutex()
    private var attached: Triple<Surface,Int,Int>? = null
    @Volatile private var scrubbedAt = 0L
    private var closed = false
    private var textDraftActive=false
    private var draftClipId:String?=null
    private var draftStart=0.0
    private var draftSerial=0L
    private var draftBaseline:JSONObject?=null
    private data class DraftJob(val serial:Long,val command:JSONObject)
    private val draftJobs=Channel<DraftJob>(Channel.CONFLATED)

    fun beginTextDraft(clipId:String?) {
        if(textDraftActive && draftClipId==clipId) return
        cancelLookPreview()
        textDraftActive=true
        draftSerial++
        draftClipId=clipId
        val clip=_ui.value.view?.clip(clipId)
        draftBaseline=clip?.text?.let{JSONObject(it.toString())}
        draftStart=_ui.value.position
        pause()
        if(clip!=null) {
            val pos=_ui.value.position
            if(pos<clip.start || pos>=clip.end || pos-clip.start<0.08) scrubTo(clip.start+clip.duration*0.5)
        }
    }

    fun endTextDraft() {
        if(!textDraftActive) return
        textDraftActive=false
        draftSerial++
        draftClipId=null
        draftBaseline=null
        _ui.update { it.copy(draftDuration=0.0) }
        val serial=draftSerial
        viewModelScope.launch {
            edits.withLock {
                if(serial!=draftSerial || textDraftActive) return@withLock
                withContext(Dispatchers.IO) { preview?.pause(); preview?.refresh() }
                app.media.setPlaybackActive(false)
                _ui.update { it.copy(playing=false) }
            }
        }
    }

    private fun newTextCommand(style:JSONObject,start:Double,scale:Double?,x:Double?,y:Double?,motion:JSONObject?,wave:JSONObject?=null):JSONObject =
        JSONObject().put("op","addStyledTextClip")
            .put("fonts",org.json.JSONArray(fontCommands(style.optString("fontFamily"))))
            .put("add",Commands.addTextClip(start,style,offsetY=y))
            .put("scale",scale).put("offsetX",x).put("offsetY",y)
            .apply{if(motion!=null)put("motion",motion); if(wave?.optBoolean("enabled",true)==true)put("videoEffects",org.json.JSONArray(listOf(wave)))}

    fun showTextDraft(clipId:String?,style:JSONObject,scale:Double,x:Double,y:Double,motion:JSONObject?,wave:JSONObject?) {
        if(!textDraftActive || draftClipId!=clipId) beginTextDraft(clipId)
        val clip=_ui.value.view?.clip(clipId)
        val command=if(clip==null) newTextCommand(style,draftStart,scale,x,y,motion,wave) else {
            val commands=fontCommands(style.optString("fontFamily")).toMutableList()
            val patch=JSONObject().put("text",style)
            if(motion!=null)patch.put("motion",if(listOf("in","out","loop").all{motion.isNull(it)})JSONObject.NULL else motion)
            if(wave!=null && !styleEquals(clipWave(clip),wave) && (clipWave(clip)!=null || wave.optBoolean("enabled",true)))patch.put("videoEffects",org.json.JSONArray(waveChain(clip,wave)))
            commands.add(Commands.updateClip(clip.id,patch))
            if(clip.keys.keys.none{it in setOf("scale","offsetX","offsetY","rotation")}) commands.add(Commands.setClipTransform(clip.id,scale,x,y,clip.rotation))
            Commands.batch(commands)
        }
        draftJobs.trySend(DraftJob(draftSerial,command))
    }

    init {
        viewModelScope.launch {
            for(job in draftJobs) {
                edits.withLock {
                    if(!textDraftActive || job.serial!=draftSerial || closed) return@withLock
                    try {
                        val duration=withContext(Dispatchers.IO) { preview?.let { it.showTextDraft(job.command.toString());it.duration() } }
                        if(duration!=null && textDraftActive && job.serial==draftSerial) _ui.update{it.copy(draftDuration=duration)}
                    }
                    catch(e:CancellationException) { throw e }
                    catch(e:Exception) { Log.w(TAG,"Text draft preview failed",e) }
                }
            }
        }
        viewModelScope.launch {
            try {
                val view = api.open(path)
                _ui.update { it.copy(view = view) }
                val made = withContext(Dispatchers.IO) { api.engine.preview(path) }
                preview = made
                made.setPreviewFps(_ui.value.previewFps)
                made.setProxyPolicy(previewPrefs.getInt("proxy_policy",1).coerceIn(0,2))
                pending?.let { (surface, width, height) -> attachIfChanged(surface,width,height) }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Log.e(TAG, "could not open $path", error)
                say(error.message ?: t(R.string.phoneEditor_wouldNotOpen))
            }
        }
        // The painted blocks of the titles and shapes, again whenever the
        // project changes, so the transform box sits on what is drawn.
        viewModelScope.launch {
            ui.map { it.view }.distinctUntilChanged().collectLatest { view ->
                if (view == null) return@collectLatest
                try {
                    val bounds = api.bounds(path)
                    _ui.update { it.copy(bounds = bounds) }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    Log.w(TAG, "clips.bounds failed", error)
                }
            }
        }
        // The cover, painted again when the document names another.
        viewModelScope.launch {
            ui.map { it.view?.cover?.toString() }.distinctUntilChanged().collectLatest { named ->
                if (named == null) {
                    _ui.update { it.copy(cover = null) }
                    return@collectLatest
                }
                try {
                    val file = File(getApplication<Application>().cacheDir, "cover-${path.hashCode()}.png")
                    api.projectCover(path, file.absolutePath, COVER_SIDE, COVER_SIDE)
                    val painted = withContext(Dispatchers.IO) { BitmapFactory.decodeFile(file.absolutePath) }
                    _ui.update { it.copy(cover = painted) }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    Log.w(TAG, "project.cover failed", error)
                }
            }
        }
        viewModelScope.launch {
            try {
                val cards = api.shapes()
                _ui.update { it.copy(stickers = cards) }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Log.w(TAG, "shapes.list failed", error)
            }
        }
        // Scrubs, the latest one only: a drag sends far more than a frame can show.
        viewModelScope.launch(Dispatchers.IO) {
            for (seconds in seeks) preview?.seek(seconds)
        }
        // Native playback has its own clock. Limit UI polling, and sample diagnostics once a second.
        viewModelScope.launch {
            var lastStats=0L
            var lastFrameCount: Long?=null
            var lastSamplePlaying=false
            var lastUiAt=0L
            while (true) {
                val shown=preview
                val now=SystemClock.uptimeMillis()
                val scrubStamp=scrubbedAt
                if(shown!=null && now-scrubStamp>300) {
                    val sample=now-lastStats>=1000
                    val state=withContext(Dispatchers.IO) {
                        Triple(shown.position(),shown.isPlaying(),if(sample)shown.metrics() else null)
                    }
                    if(preview===shown && scrubbedAt==scrubStamp) {
                        val (at,playing,metrics)=state
                        val measured=metrics?.let { m ->
                            val prev=lastFrameCount
                            val fps=if(playing && lastSamplePlaying && prev!=null && m.frames>=prev && now>lastStats && _ui.value.previewMetrics!=null)
                                (m.frames-prev)*1000.0/(now-lastStats) else 0.0
                            lastFrameCount=m.frames
                            lastSamplePlaying=playing
                            m.copy(fps=fps)
                        }
                        if(sample)lastStats=now
                        if(!transport.isLocked) {
                            app.media.setPlaybackActive(playing)
                            val position=at.coerceIn(0.0,maxOf(_ui.value.view?.duration?:0.0,_ui.value.draftDuration))
                            _timelinePosition.value=position
                            if(now-lastUiAt>=33 || measured!=null || _ui.value.playing!=playing || !playing) {
                                lastUiAt=now
                                _ui.update { it.copy(position=position,playing=playing,previewSlower=measured?.let{m->m.fallbacks>0}?:it.previewSlower,previewMetrics=measured?:it.previewMetrics) }
                            }
                        }
                    }
                }
                val interval=if(_ui.value.playing) 16L else 250L
                delay((interval-(SystemClock.uptimeMillis()-now)).coerceAtLeast(1L))
            }
        }
    }

    // Surface callbacks must wait for the native renderer to release a surface.
    private fun attachIfChanged(surface: Surface,width: Int,height: Int) {
        if(!surface.isValid || width<=0 || height<=0 || closed) return
        val shown=preview ?: return
        val next=Triple(surface,width,height)
        if(attached==next) return
        shown.attachSurface(surface,width,height,MODE)
        attached=next
        _ui.update { it.copy(previewBuffer=width to height,previewMetrics=null,previewSlower=false) }
    }

    fun surfaceChanged(surface: Surface,width: Int,height: Int) {
        pending=Triple(surface,width,height)
        attachIfChanged(surface,width,height)
    }

    fun surfaceDestroyed() {
        pending=null
        attached=null
        preview?.detachSurface()
    }

    fun setPreviewFps(fps:Int) {
        if(fps !in listOf(0,30,60) || _ui.value.playing) return
        previewPrefs.edit().putInt("fps",fps).apply()
        preview?.setPreviewFps(fps)
        _ui.update{it.copy(previewFps=fps,previewMetrics=null)}
    }

    fun togglePlay() {
        val shown=preview ?: return
        viewModelScope.launch {
            transport.withLock {
                if(preview!==shown || closed) return@withLock
                app.media.setPlaybackActive(true)
                val (playing,position)=withContext(Dispatchers.IO) {
                    if(shown.isPlaying()) shown.pause() else shown.play()
                    shown.isPlaying() to shown.position()
                }
                app.media.setPlaybackActive(playing)
                if(SystemClock.uptimeMillis()-scrubbedAt>300) {
                    _timelinePosition.value=position
                    _ui.update { it.copy(playing=playing,position=position) }
                } else _ui.update { it.copy(playing=playing) }
            }
        }
    }

    fun pause() {
        val shown=preview ?: return
        viewModelScope.launch {
            transport.withLock {
                if(preview!==shown) return@withLock
                withContext(Dispatchers.IO) { if(shown.isPlaying()) shown.pause() }
                app.media.setPlaybackActive(false)
                _ui.update { it.copy(playing=false) }
            }
        }
    }

    /** Moves the playhead to [seconds] at once, the frame as soon as the engine can. */
    fun scrubTo(seconds: Double) {
        val duration = maxOf(_ui.value.view?.duration ?: 0.0,_ui.value.draftDuration)
        val at = seconds.coerceIn(0.0, duration)
        scrubbedAt = SystemClock.uptimeMillis()
        if (_ui.value.playing) pause()
        _timelinePosition.value=at
        _ui.update { it.copy(position = at) }
        seeks.trySend(at)
    }

    fun select(clipId: String?) {
        if(_ui.value.selected!=clipId) cancelLookPreview()
        _ui.update { it.copy(selected = clipId) }
    }

    fun toggleRipple() {
        val before=_ui.value.view?:return
        change("Ripple mode"){apply(Commands.setRippleMode(before.timelineId,!before.rippleMode))}
    }
    fun editTrack(args: JSONObject) {
        change("Tracks") {
            val before=api.get(path)
            when(args.optString("action")){
                "rippleGroup" -> return@change apply(Commands.setRippleGroup(args.getString("trackId"),args.getString("name")))
                "renameRippleGroup" -> return@change apply(Commands.renameRippleGroup(before.timelineId,args.getString("from"),args.getString("to")))
                "insertMedia" -> if(before.rippleMode)return@change apply(Commands.groupRippleInsert(args.getString("mediaId"),args.getString("trackId"),args.getDouble("start")))
            }
            val plan=trackEdit(before,args)
            val after=apply(plan.command)
            if(!plan.verify(after)) {
                if(captionRevision(mcpSession,before)!=captionRevision(mcpSession,after)) api.undo(path)
                error("Track verification failed; reverted")
            }
            after
        }
    }

    // -- edits --

    private var autosaveJob:kotlinx.coroutines.Job?=null
    private fun scheduleAutosave() {
        autosaveJob?.cancel()
        autosaveJob=viewModelScope.launch {
            delay(2000)
            edits.withLock {
                if(!closed)try { api.save(path) }catch(e:CancellationException){throw e}catch(e:Exception){Log.w(TAG,"Autosave failed",e);say("Autosave failed: "+(e.message?:"storage error"))}
            }
        }
    }
    private fun change(label: String, completion: ((Boolean)->Unit)? = null, body: suspend () -> ProjectView?) {
        lookSerial++
        val hadLook=lookActive
        lookActive=false
        viewModelScope.launch {
            edits.withLock {
                _ui.update { it.copy(busy = true) }
                try {
                    val view = body()
                    if (view != null) {
                        _ui.update { ui ->
                            ui.copy(
                                view = view,
                                selected = ui.selected?.takeIf { view.clip(it) != null },
                                position = ui.position.coerceAtMost(view.duration),
                            )
                        }
                        try { withContext(Dispatchers.IO) { preview?.refresh() } }
                        catch(e: CancellationException) { throw e }
                        catch(e: Exception) { Log.w(TAG, "Committed edit preview refresh failed", e) }
                        scheduleAutosave()
                    }
                    completion?.invoke(true)
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    if(hadLook) try { withContext(Dispatchers.IO) { preview?.refresh() } } catch(e:Exception) { Log.w(TAG,"Draft restore failed",e) }
                    completion?.invoke(false)
                    Log.w(TAG, "$label failed", error)
                    say(error.message ?: t(R.string.phoneEditor_didNotWork, label))
                } finally {
                    _ui.update { it.copy(busy = false) }
                }
            }
        }
    }

    internal suspend fun remoteEdit(allowed: () -> Boolean, revision: String, body: suspend (ProjectView) -> ProjectView): ProjectView =
        withContext(Dispatchers.Main) {
            edits.withLock {
                require(!closed && !textDraftActive && !lookActive && allowed() && _ui.value.view != null) { "Remote editing is disabled or project closed" }
                val before = api.get(path)
                require(!closed && allowed() && captionRevision(mcpSession, before) == revision) { "Project changed; read timeline again" }
                _ui.update { it.copy(busy = true) }
                try {
                    withContext(NonCancellable) {
                        val after = body(before)
                        _ui.update { ui -> ui.copy(view = after, selected = ui.selected?.takeIf { after.clip(it) != null }, position = ui.position.coerceAtMost(after.duration)) }
                        try { withContext(Dispatchers.IO) { preview?.refresh() } }
                        catch (e: Exception) { Log.w(TAG, "Remote edit preview refresh failed", e) }
                        scheduleAutosave()
                        after
                    }
                } catch (e: Exception) {
                    withContext(NonCancellable) {
                        runCatching { api.get(path) }.onSuccess { current ->
                            _ui.update { ui -> ui.copy(view = current, selected = ui.selected?.takeIf { current.clip(it) != null }) }
                        }
                        withContext(Dispatchers.IO) { runCatching { preview?.refresh() } }
                    }
                    throw e
                } finally { _ui.update { it.copy(busy = false) } }
            }
        }

    private suspend fun apply(command: JSONObject) = api.apply(path, command)

    /**
     * An edit another screen's model makes (captions placed, a file read
     * aloud): run in turn with every other edit, its reply shown and the
     * preview refreshed, as [change] does.
     */
    fun edit(label: String, completion: ((Boolean)->Unit)? = null, body: suspend () -> ProjectView?) = change(label, completion=completion, body=body)

    /**
     * A clip dragged to [start] on [target]: `moveClips`, or onto a new lane
     * `moveClipsToNewTrack`, which makes the lane and moves the clip in one
     * undo step.
     */
    fun move(clipId: String, start: Double, target: LaneTarget) {
        val at = start.coerceAtLeast(0.0)
        change(t(R.string.phoneEditor_move)) {
            val before=api.get(path)
            if(before.rippleMode){
                val clip=before.clip(clipId)?:error("Clip removed")
                if(target is LaneTarget.Existing){
                    if(before.tracks.firstOrNull{it.id==clip.trackId}?.rippleGroup.isNullOrBlank()&&clip.trackId!=target.trackId){
                        return@change apply(Commands.moveClips(listOf(Triple(clipId,at,target.trackId))))
                    }
                    return@change apply(Commands.groupRippleMove(clipId,target.trackId,at))
                }
                require(before.tracks.firstOrNull{it.id==clip.trackId}?.rippleGroup.isNullOrBlank()){"Turn Ripple off before moving a grouped clip to a new track"}
            }
            when (target) {
                is LaneTarget.Existing -> apply(Commands.moveClips(listOf(Triple(clipId, at, target.trackId))))
                LaneTarget.NewTop, LaneTarget.NewBottom ->
                    apply(Commands.moveClipsToNewTrack(listOf(clipId to at), bottom = target == LaneTarget.NewBottom))
            }
        }
    }

    /** One end of a clip dragged by [delta] seconds: `trimClip`, the lane left as it is. */
    fun trim(clipId: String, edge: String, delta: Double) {
        change(t(R.string.phoneEditor_trim)) {
            val before=api.get(path)
            apply(if(before.rippleMode)Commands.groupRippleTrim(clipId,edge,delta) else Commands.trimClip(clipId,edge,delta,ripple=false))
        }
    }

    /** A sound file (read aloud, recorded) into the bin and onto the timeline at [at]. */
    fun placeSound(file: String, at: Double, label: String) {
        change(label) {
            val after = api.import(path, file)
            val id = after.createdId ?: after.media.firstOrNull { it.path == file || File(it.path).name == File(file).name }?.id
                ?: return@change after
            val view = apply(Commands.addClipsInSequence(listOf(id), at))
            view.createdId?.let { created -> _ui.update { it.copy(selected = created) } }
            view
        }
    }

    // -- effects, filters, transitions --

    /**
     * A package from the catalogue onto the selected clip: an effect or a
     * filter at the end of its picture chain (`updateClip` with the whole
     * `videoEffects`), a sound effect at the end of its sound chain
     * (`filters`). A transition is a clip of its own, centred on the cut
     * into the selected clip, or at the playhead with nothing selected.
     */
    fun applyPackage(kind: String, packageId: String, name: String) {
        if (kind == "transition") {
            val clip = selectedClip()
            if (clip?.kind == ClipKind.Transition) {
                // A transition clip selected: this one in its place, at its
                // defaults, one undo step. A transition's package is the clip.
                change(t(R.string.clipInspector_transition)) {
                    val view = apply(
                        Commands.batch(
                            listOf(
                                Commands.removeClips(listOf(clip.id), ripple = false),
                                Commands.addTransitionClip(packageId, name, clip.start, clip.duration, clip.trackId),
                            ),
                        ),
                    )
                    view.createdId?.let { id -> _ui.update { it.copy(selected = id) } }
                    view
                }
                return
            }
            val at = clip?.start ?: _ui.value.position
            val start = (at - 0.5).coerceAtLeast(0.0)
            change(t(R.string.clipInspector_transition)) {
                val view = apply(Commands.addTransitionClip(packageId, name, start, duration = 1.0))
                view.createdId?.let { id -> _ui.update { it.copy(selected = id) } }
                view
            }
            return
        }
        val clip = selectedClip() ?: return say(t(R.string.phoneEditor_selectClipFirst))
        val field = if (kind == "audio") "filters" else "videoEffects"
        val chain = (if (kind == "audio") clip.filters else clip.videoEffects).map { it.raw }
        if(packageId==WAVE_ID && clipWave(clip)!=null) {
            val wave=JSONObject(clipWave(clip)!!.toString()).put("enabled",true)
            setWave(clip.id,wave,true)
            return
        }
        val link=if(packageId==WAVE_ID) freshWave(clip.kind==ClipKind.Text) else AppliedEffect.fresh(packageId)
        change(name) { apply(Commands.setChain(clip.id, field, chain + link)) }
    }

    // A draft renders a private document snapshot. Never apply each drag
    // event to the persistent session or clear its Redo history.
    private var lookSerial=0L
    private var lookActive=false
    private data class LookJob(val serial:Long,val command:JSONObject)
    private val liveLooks=Channel<LookJob>(Channel.CONFLATED)
    init {
        viewModelScope.launch {
            for(job in liveLooks) {
                edits.withLock {
                    if(closed || textDraftActive || !lookActive || job.serial!=lookSerial)return@withLock
                    try { withContext(Dispatchers.IO) { preview?.showTextDraft(job.command.toString()) } }
                    catch(e:CancellationException){throw e}
                    catch(e:Exception){Log.w(TAG,"Effect draft preview failed",e)}
                }
            }
        }
    }
    fun cancelLookPreview() {
        val active=lookActive
        lookActive=false
        val serial=++lookSerial
        if(!active)return
        viewModelScope.launch {
            edits.withLock {
                if(!closed && !textDraftActive && serial==lookSerial && !lookActive)
                    try { withContext(Dispatchers.IO){preview?.refresh()} }
                    catch(e:CancellationException){throw e}
                    catch(e:Exception){Log.w(TAG,"Effect draft restore failed",e)}
            }
        }
    }
    private fun previewLook(clipId:String,command:JSONObject) {
        if(closed||textDraftActive||_ui.value.selected!=clipId)return
        if(_ui.value.view?.tracks?.any{it.id==_ui.value.view?.clip(clipId)?.trackId && it.locked}==true)return
        lookActive=true
        liveLooks.trySend(LookJob(++lookSerial,command))
    }
    private fun replacedLink(clip:Clip,field:String,index:Int,link:JSONObject):List<JSONObject> {
        require(field=="filters"||field=="videoEffects")
        val chain=(if(field=="filters")clip.filters else clip.videoEffects).map{it.raw}.toMutableList()
        require(index in chain.indices && chain[index].optString("id")==link.optString("id")) {"Effect changed; reopen adjustments"}
        chain[index]=link
        return chain
    }
    fun setLink(clipId:String,field:String,index:Int,link:JSONObject,commit:Boolean=true) {
        val clip=_ui.value.view?.clip(clipId)?:return
        if(clip.kind==ClipKind.Transition)return
        if(!commit) {
            val chain=try{replacedLink(clip,field,index,link)}catch(_:Exception){return}
            // The audio preview's mix is committed-only; picture effects
            // can be rendered as an uncommitted snapshot.
            if(field=="videoEffects")previewLook(clipId,Commands.setChain(clipId,field,chain))
            return
        }
        change("Adjust") {
            val before=api.get(path)
            val current=before.clip(clipId)?:error("Effect clip removed")
            val chain=replacedLink(current,field,index,link)
            val previous=if(field=="filters")current.filters else current.videoEffects
            if(styleEquals(previous[index].raw,link))before
            else apply(Commands.setChain(clipId,field,chain))
        }
    }
    fun setWave(clipId:String,wave:JSONObject,commit:Boolean) {
        val clip=_ui.value.view?.clip(clipId)?:return
        if(!commit){previewLook(clipId,Commands.setChain(clipId,"videoEffects",waveChain(clip,wave)));return}
        change("Wave") {
            val before=api.get(path)
            val current=before.clip(clipId)?:error("Wave clip removed")
            if(styleEquals(clipWave(current),wave) || (clipWave(current)==null && !wave.optBoolean("enabled",true)))before
            else apply(Commands.setChain(clipId,"videoEffects",waveChain(current,wave)))
        }
    }

    fun removeLink(clipId: String, field: String, index: Int) {
        val clip = _ui.value.view?.clip(clipId) ?: return
        val chain = (if (field == "filters") clip.filters else clip.videoEffects).map { it.raw }.toMutableList()
        if (index !in chain.indices) return
        chain.removeAt(index)
        change(t(R.string.common_remove)) { apply(Commands.setChain(clipId, field, chain)) }
    }

    /** Several links off one clip at once, (field, index) each: one undo step. */
    fun removeLinks(clipId: String, links: List<Pair<String, Int>>) {
        val clip = _ui.value.view?.clip(clipId) ?: return
        if (links.isEmpty()) return
        val commands = listOf("videoEffects", "filters").mapNotNull { field ->
            val gone = links.filter { it.first == field }.map { it.second }.toSet()
            if (gone.isEmpty()) return@mapNotNull null
            val chain = (if (field == "filters") clip.filters else clip.videoEffects).map { it.raw }
            Commands.setChain(clipId, field, chain.filterIndexed { i, _ -> i !in gone })
        }
        change(t(R.string.common_remove)) { apply(if (commands.size == 1) commands[0] else Commands.batch(commands)) }
    }

    fun undo() = change(t(R.string.studio_undo)) { api.undo(path) }
    fun redo() = change(t(R.string.studio_redo)) { api.redo(path) }

    fun split() {
        val clip = selectedClip() ?: return
        change(t(R.string.phoneEditor_split)) { apply(Commands.splitClips(listOf(clip.id), _ui.value.position)) }
    }

    fun splitText(clipId: String, at: Double, character: Int?, original: String) {
        change(t(R.string.phoneEditor_split)) {
            val before = api.get(path)
            val clip = before.clip(clipId) ?: error("Caption was removed")
            require(clip.text?.optString("content") == original && at > clip.start && at < clip.end) {
                "Caption changed; open split again"
            }
            val after = apply(if(character==null) Commands.splitClips(listOf(clipId),at) else Commands.splitTextClip(clipId, at, character))
            after.createdId?.let { id -> _ui.update { it.copy(selected=id) } }
            after
        }
    }

    fun delete() {
        val clip = selectedClip() ?: return
        _ui.update { it.copy(selected = null) }
        change(t(R.string.common_delete)) {
            val before=api.get(path)
            apply(if(before.rippleMode)Commands.groupRippleDelete(clip.id) else Commands.removeClips(listOf(clip.id),ripple=false))
        }
    }

    /**
     * A copy of the whole clip right after it, on its lane, in one undo
     * step: the edit model's own `duplicateClips`.
     */
    fun setViewport(clipId:String,settings:JSONObject) {
        change("Viewport") {
            val before=api.get(path)
            val plan=layoutEdit(before,JSONObject(settings.toString()).put("clipId",clipId))
            val after=apply(plan.command)
            if(!plan.verify(after)){
                if(captionRevision(mcpSession,before)!=captionRevision(mcpSession,after))api.undo(path)
                error("Viewport verification failed; reverted")
            }
            after
        }
    }

    fun addOverlay(clipId:String,settings:JSONObject) {
        change("Video overlay") {
            val before=api.get(path)
            val after=createOverlay(api,path,before,JSONObject(settings.toString()).put("clipId",clipId))
            _ui.update{it.copy(selected=after.createdId)}
            after
        }
    }

    fun duplicate() {
        val clip = selectedClip() ?: return
        change(t(R.string.studio_duplicate)) {
            val view = apply(Commands.duplicateClips(listOf(clip.id)))
            view.createdId?.let { id -> _ui.update { it.copy(selected = id) } }
            view
        }
    }

    /**
     * The picture under the playhead held for a second: `clips.freeze`, the
     * hold left selected. The playhead has to be inside the clip.
     */
    fun freeze() {
        val clip = selectedClip() ?: return
        val at = _ui.value.position
        val edge = 1.0 / (_ui.value.view?.fps ?: 30.0)
        if (at <= clip.start + edge || at >= clip.end - edge) return say(t(R.string.phoneEditor_moveInsideToFreeze))
        change(t(R.string.timelinePane_freeze)) {
            val view = api.clipsFreeze(path, clip.id, at)
            view.clips.firstOrNull { it.trackId == clip.trackId && kotlin.math.abs(it.start - at) < 1e-6 }
                ?.let { hold -> _ui.update { it.copy(selected = hold.id) } }
            view
        }
    }

    /** A picked file in place of the selected clip's, its place, length and look kept. */
    fun replace(uri: Uri?) {
        val clip = selectedClip() ?: return
        if (uri == null) return
        change(t(R.string.export_replace)) {
            val file = withContext(Dispatchers.IO) { copyIn(uri) }
            api.clipsReplace(path, clip.id, file.absolutePath)
        }
    }

    private val reverses = JobTracker("reverse", ::onReverse)

    init {
        viewModelScope.launch { api.rawEvents.collect { reverses.offer(it) } }
    }

    /**
     * The selected clip's span written backwards (`clips.reverse`, a job),
     * then shown from the copy (`clips.useReversed`) as one undo step.
     */
    fun reverse() {
        val clip = selectedClip() ?: return
        if (_ui.value.reversing != null) return say(t(R.string.phoneEditor_reverseRunning))
        _ui.update { it.copy(reversing = clip.id to 0f) }
        reverses.expect()
        viewModelScope.launch {
            try {
                reverses.start(api.clipsReverse(path, clip.id))
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                reverses.stop()
                _ui.update { it.copy(reversing = null) }
                say(error.message ?: t(R.string.phoneEditor_reverseNotStarted))
            }
        }
    }

    fun cancelReverse() {
        val job = reverses.job ?: return
        viewModelScope.launch {
            try {
                api.reverseCancel(job)
            } catch (error: Exception) {
                Log.w(TAG, "reverse cancel failed", error)
            }
        }
    }

    private fun onReverse(event: JSONObject) {
        when (event.optString("event")) {
            "reverse.progress" -> _ui.update { ui ->
                ui.copy(reversing = ui.reversing?.copy(second = event.optDouble("fraction", 0.0).toFloat()))
            }
            "reverse.done" -> {
                reverses.stop()
                _ui.update { it.copy(reversing = null) }
                change(t(R.string.common_reverse)) { api.clipsUseReversed(path, event) }
            }
            "reverse.failed" -> {
                reverses.stop()
                _ui.update { it.copy(reversing = null) }
                if (!event.wasCancelled()) say(event.errorMessage(t(R.string.phoneJobs_didNotWork)))
            }
        }
    }

    fun setSpeed(speed: Double) {
        val clip = selectedClip() ?: return
        change(t(R.string.common_speed)) {
            val before=api.get(path)
            val current=before.clip(clip.id)?:error("Clip removed")
            if(before.rippleMode) apply(Commands.groupRippleSpeed(clip.id,speed))
            else {
                require(speed.isFinite()&&speed>0)
                val end=current.start+current.duration*kotlin.math.abs(current.speed)/speed
                require(before.clips.none{it.id!=current.id&&it.trackId==current.trackId&&it.start>=current.end-1e-6&&it.start<end-1e-6}){"Not enough space. Enable Ripple or move the next clip."}
                apply(Commands.setClipSpeed(clip.id,speed,ripple=false))
            }
        }
    }

    // All animated scalar edits use one path. Capture the playhead before queuing.
    private fun keyEdit(clip:Clip, property:String, value:Double, position:Double):List<JSONObject> {
        val base=clip.keyProperties()[property] ?: error("Unsupported animated property")
        val at=clip.atFraction(position)
        val tolerance=0.5 / ((_ui.value.view?.fps?:30.0)*clip.duration.coerceAtLeast(1e-6))
        val keys=clip.keyValues[property].orEmpty()
        if(keys.isNotEmpty()) {
            val old=keys.minByOrNull{kotlin.math.abs(it.at-at)}?.takeIf{kotlin.math.abs(it.at-at)<=tolerance}
            require(position>=clip.start-1e-6 && position<=clip.end+1e-6){"Move the playhead into the selected clip"}
            return listOf(Commands.setClipKey(clip.id,property,old?.at?:at,value).apply {
                if(old!=null) put("ease",org.json.JSONArray(old.ease))
            })
        }
        // Old projects may have picture keys but no volume/stretch keys.
        // Seed the missing property at the old key times with its existing constant.
        val existingTimes=clip.keys.values.flatten().distinct().sorted()
        if(existingTimes.isNotEmpty()&&position>=clip.start-1e-6&&position<=clip.end+1e-6) {
            val target=existingTimes.minByOrNull{kotlin.math.abs(it-at)}?.takeIf{kotlin.math.abs(it-at)<=tolerance}?:at
            return (existingTimes.filter{kotlin.math.abs(it-target)>tolerance}+target).distinct().sorted().map{time->
                Commands.setClipKey(clip.id,property,time,if(time==target)value else base)
            }
        }
        return listOf(if(property in setOf("opacity","volume"))
            Commands.updateClip(clip.id,JSONObject().put(property,value))
        else JSONObject().put("op","setClipTransform").put("clipId",clip.id).put(property,value))
    }
    fun setAnimatedProperty(clipId:String,property:String,value:Double,position:Double=_ui.value.position) {
        change("Keyframe · "+property) {
            val view=api.get(path)
            val clip=view.clip(clipId)?:error("Clip removed")
            require(view.tracks.none{it.id==clip.trackId&&it.locked}){"Track is locked"}
            apply(Commands.batch(keyEdit(clip,property,value,position)))
        }
    }
    fun setVolume(volume:Double) { selectedClip()?.let{setAnimatedProperty(it.id,"volume",volume)} }
    fun setOpacity(opacity:Double) { selectedClip()?.let{setAnimatedProperty(it.id,"opacity",opacity.coerceIn(0.0,1.0))} }

    fun setFades(fadeIn: Double, fadeOut: Double) {
        val clip = selectedClip() ?: return
        change(t(R.string.motion_fade)) { apply(Commands.updateClip(clip.id, JSONObject().put("fadeIn", fadeIn).put("fadeOut", fadeOut))) }
    }

    /** A crop, mask or animation patch ([ClipLook.kt]) onto the selected clip: one undo step. */
    fun setLook(@StringRes label: Int, patch: JSONObject) {
        val clip = selectedClip() ?: return
        change(t(label)) {
            val before=api.get(path)
            val current=before.clip(clip.id)?:error("Missing clip")
            val adjusted=JSONObject(patch.toString())
            if(adjusted.has("crop") && readRoundness(current)>0) {
                val crop=if(adjusted.isNull("crop"))null else adjusted.getJSONObject("crop")
                adjusted.put("masks",org.json.JSONArray(layoutMasks(before,current,adjusted,crop)))
            }
            apply(Commands.updateClip(clip.id, adjusted))
        }
    }

    fun toggleMute() {
        val clip = selectedClip() ?: return
        change(t(if (clip.muted) R.string.phoneEditor_unmute else R.string.studio_mute)) { apply(Commands.updateClip(clip.id, JSONObject().put("muted", !clip.muted))) }
    }

    /** The main track's own sound off or on, every clip on it in one undo step. */
    fun setTrackSoundMuted(trackId: String, muted: Boolean) {
        val clips = _ui.value.view?.clips?.filter { it.trackId == trackId && it.kind == ClipKind.Video }.orEmpty()
        if (clips.isEmpty()) return
        change(t(if (muted) R.string.studio_mute else R.string.phoneEditor_unmute)) {
            apply(Commands.batch(clips.map { Commands.updateClip(it.id, JSONObject().put("muted", muted)) }))
        }
    }

    fun flip() {
        val clip = selectedClip() ?: return
        change(t(R.string.motion_flip)) { apply(Commands.updateClip(clip.id, JSONObject().put("flipH", !clip.flipH))) }
    }

    /**
     * A picture placed on the preview: `setClipTransform`, one undo step
     * at the end of the gesture. Scale over the fitted size, offsets as
     * fractions of the frame, clockwise degrees.
     */
    fun setTransform(clipId: String, scale: Double, offsetX: Double, offsetY: Double, rotation: Double) {
        val position=_ui.value.position
        change(t(R.string.phoneEditor_move)) {
            val view=api.get(path)
            val clip=view.clip(clipId) ?: error("Clip removed")
            require(view.tracks.none{it.id==clip.trackId&&it.locked}){"Track is locked"}
            val at=clip.atFraction(position)
            val properties=mapOf("scale" to scale,"offsetX" to offsetX,"offsetY" to offsetY,"rotation" to rotation)
            val commands=properties.flatMap { (name,value) ->
                val base=clip.keyProperties().getValue(name)
                if(kotlin.math.abs(value-clip.evaluated(name,at,base))<1e-7) emptyList<JSONObject>()
                else keyEdit(clip,name,value,position)
            }
            if(commands.isEmpty()) null else apply(Commands.batch(commands))
        }
    }

    fun resetTransform() {
        val clip = selectedClip() ?: return
        setTransform(clip.id, 1.0, 0.0, 0.0, 0.0)
    }

    /**
     * The keyframe diamond: the selected clip's placement and opacity keyed
     * where the playhead is, or those keys taken off when it already sits
     * on one.
     */
    fun toggleKeyframe() {
        val selected=selectedClip()?:return
        val position=_ui.value.position
        change(t(R.string.phoneEditor_keyframe)) {
            val view=api.get(path)
            val clip=view.clip(selected.id)?:error("Clip removed")
            require(view.tracks.none{it.id==clip.trackId&&it.locked}){"Track is locked"}
            require(position>=clip.start-1e-6 && position<=clip.end+1e-6){"Move the playhead into the selected clip"}
            val at=clip.atFraction(position)
            val tolerance=0.5/(view.fps*clip.duration.coerceAtLeast(1e-6))
            val commands=if(clip.keyedAt(at,tolerance)) clip.keys.flatMap{(property,ats)->
                ats.filter{kotlin.math.abs(it-at)<=tolerance}.map{Commands.clearClipKey(clip.id,property,it)}
            } else clip.keyProperties().map{(name,value)->Commands.setClipKey(clip.id,name,at,clip.evaluated(name,at,value))}
            if(commands.isEmpty()) null else apply(Commands.batch(commands))
        }
    }

    fun editKey(clipId:String,position:Double,property:String,action:String,to:Double?=null) {
        change("Keyframe "+action) {
            val view=api.get(path)
            val clip=view.clip(clipId)?:error("Clip removed")
            val at=clip.atFraction(position)
            val nearest=clip.keyValues[property].orEmpty().minByOrNull{kotlin.math.abs(it.at-at)}?.takeIf{kotlin.math.abs(it.at-at)<=0.5/(view.fps*clip.duration.coerceAtLeast(1e-6))}
            val args=JSONObject().put("clipId",clipId).put("property",property).put("action",action).put("at",nearest?.at?:at)
            if(to!=null){
                require(to.isFinite()&&to>=clip.start&&to<=clip.end){"Time must be within the clip"}
                args.put("to",clip.atFraction(to))
            }
            if(action=="set"&&nearest!=null){return@change null}
            val command=keyframeCommand(view,args)
            apply(command)
        }
    }

    fun setKeyEase(clipId:String,position:Double,property:String?,ease:List<Double>) {
        change("Keyframe easing") {
            require(ease.size==4&&ease.all{it.isFinite()&&it in 0.0..1.0}){"Invalid easing"}
            val view=api.get(path)
            val clip=view.clip(clipId)?:error("Clip removed")
            require(view.tracks.none{it.id==clip.trackId&&it.locked}){"Track is locked"}
            val at=clip.atFraction(position)
            val tolerance=0.5/(view.fps*clip.duration.coerceAtLeast(1e-6))
            val commands=clip.keyValues.filterKeys{property==null||it==property}.flatMap{(name,keys)->
                keys.filter{kotlin.math.abs(it.at-at)<=tolerance}.map{key->
                    Commands.setClipKey(clip.id,name,key.at,key.value).put("ease",org.json.JSONArray(ease))
                }
            }
            require(commands.isNotEmpty()){"Move the playhead to a keyframe"}
            apply(Commands.batch(commands))
        }
    }

    /** The frame's shape: `project.setVideo`, the rate kept. */
    fun setAspect(width: Int, height: Int) {
        val view = _ui.value.view ?: return
        if (view.width == width && view.height == height) return
        change(t(R.string.phoneEditor_aspect)) { api.setVideo(path, width, height, view.rateNum, view.rateDen) }
    }

    fun setBackground(background: JSONObject) {
        val view = _ui.value.view ?: return
        change(t(R.string.clipInspector_background)) { apply(Commands.setTimelineBackground(view.timelineId, background)) }
    }

    fun rename(name: String) {
        val clean = name.trim()
        if (clean.isEmpty()) return
        change(t(R.string.phoneCommon_rename)) {
            api.rename(path, clean)
            api.get(path)
        }
    }

    /** The clip under the playhead on [trackId], selected: the Edit tool. */
    fun selectAtPlayhead(trackId: String?) {
        val view = _ui.value.view ?: return
        val at = _ui.value.position
        val clip = view.clips.firstOrNull { (trackId == null || it.trackId == trackId) && at >= it.start && at < it.end }
            ?: view.clips.filter { trackId == null || it.trackId == trackId }.minByOrNull { kotlin.math.abs(it.start - at) }
        select(clip?.id)
    }

    /** A new title at the playhead, or the selected one restyled when [clipId] names it. */
    fun saveText(clipId: String?, content: String, fontSize: Double, color: String, fontWeight: Double? = null, extra: JSONObject = JSONObject(), scale: Double? = null, x: Double? = null, y: Double? = null, targets: List<String> = emptyList(), motion: JSONObject? = null, wave:JSONObject?=null, applyPlacement: Boolean = false, completion: ((Boolean)->Unit)? = null) {
        if(content.isBlank()) { completion?.invoke(false); return }
        val existing=_ui.value.view?.clip(clipId)
        val baseline=if(textDraftActive && draftClipId==clipId)draftBaseline else existing?.text
        val start=if(textDraftActive && draftClipId==null)draftStart else _ui.value.position
        change(t(R.string.common_text), completion) {
            val base=Commands.textStyle(content,fontSize,color,existing?.text,fontWeight)
            if(existing?.text?.optString("content")!=content && !extra.has("runs")) {
                base.put("runs",remapTextRuns(existing?.text?.optString("content") ?: "",content,existing?.text?.optJSONArray("runs") ?: org.json.JSONArray()))
            }
            val style=patchTextStyle(base,extra)
            require(clipId==null || existing!=null) { "Text clip was removed" }
            if(existing!=null) {
                val before=api.get(path)
                val current=before.clip(existing.id) ?: error("Text clip was removed")
                require(styleEquals(current.text,baseline)) { "Text changed; reopen editor" }
                val ids=(listOf(existing.id)+targets).distinct()
                val commands=fontCommands(style.optString("fontFamily")).toMutableList()
                for(id in ids) {
                    val c=before.clip(id) ?: error("Target caption was removed")
                    require(c.kind==ClipKind.Text && c.text!=null)
                    val styled=if(id==existing.id) style else JSONObject(style.toString())
                        .put("content",c.text.getString("content"))
                        .put("runs",c.text.optJSONArray("runs")?:org.json.JSONArray())
                    val patch=JSONObject().put("text",styled)
                    if(motion!=null) patch.put("motion",if(listOf("in","out","loop").all { motion.isNull(it) }) JSONObject.NULL else motion)
                    if(id==existing.id && wave!=null && !styleEquals(clipWave(c),wave) && (clipWave(c)!=null || wave.optBoolean("enabled",true))) patch.put("videoEffects",org.json.JSONArray(waveChain(c,wave)))
                    commands.add(Commands.updateClip(id,patch))
                    if((id==existing.id || applyPlacement) && scale!=null && x!=null && y!=null && c.keys.keys.none { it in setOf("scale","offsetX","offsetY","rotation") } && (kotlin.math.abs(scale-c.scale)>0.000001 || kotlin.math.abs(x-c.offsetX)>0.000001 || kotlin.math.abs(y-c.offsetY)>0.000001)) commands.add(Commands.setClipTransform(id,scale,x,y,c.rotation))
                }
                apply(Commands.batch(commands))
            } else {
                val view=api.commitTextDraft(path,newTextCommand(style,start,scale,x,y,motion,wave))
                view.createdId?.let{id -> _ui.update{it.copy(selected=id)}}
                view
            }
        }
    }

    suspend fun textSample(style:JSONObject):android.graphics.Bitmap? = withContext(Dispatchers.IO) {
        val bytes=api.textSample(path,style)
        val bitmap=android.graphics.BitmapFactory.decodeByteArray(bytes,0,bytes.size) ?: return@withContext null
        // Tight sample of the actual glyphs, plate, outline and shadow.
        val w=bitmap.width; val h=bitmap.height
        val pixels=IntArray(w*h)
        bitmap.getPixels(pixels,0,w,0,0,w,h)
        var left=w; var top=h; var right=-1; var bottom=-1
        for(y in 0 until h) for(x in 0 until w) if((pixels[y*w+x] ushr 24)>0) {
            left=minOf(left,x); right=maxOf(right,x); top=minOf(top,y); bottom=maxOf(bottom,y)
        }
        if(right<left || bottom<top) bitmap else android.graphics.Bitmap.createBitmap(bitmap,left,top,right-left+1,bottom-top+1)
    }

    fun loadFonts() {
        viewModelScope.launch {
            try {
                importedLibrary=FontLibrary.list(app)
                val names=api.fontFamilies(path)
                val imported=importedLibrary.flatMap { it.families }.distinct().sorted()
                _ui.update { it.copy(fontFamilies=(imported+names).distinct(),libraryFonts=imported) }
            } catch(e: CancellationException) { throw e }
            catch(e: Exception) { say(e.message ?: "Could not load fonts") }
        }
    }

    fun importFont(uri: Uri) {
        viewModelScope.launch {
            try {
                val font=FontLibrary.import(app,uri)
                importedLibrary=FontLibrary.list(app)
                val imported=importedLibrary.flatMap { it.families }.distinct().sorted()
                _ui.update { it.copy(fontFamilies=(imported+it.fontFamilies).distinct(),libraryFonts=imported,importedFont=font.families.first(),fontImportSerial=it.fontImportSerial+1) }
                say("Imported "+font.families.joinToString())
            } catch(e: CancellationException) { throw e }
            catch(e: Exception) { say(e.message ?: "Could not import font") }
        }
    }

    // -- cover --

    /** The frame under the playhead as the cover. */
    fun setCoverFrame() {
        val at = _ui.value.position
        change(t(R.string.phoneCover_title)) { apply(Commands.setCover(time = at)) }
    }

    /** A picture from the phone as the cover, copied in so the project keeps it. */
    fun setCoverPicture(uri: Uri?) {
        if (uri == null) return
        change(t(R.string.phoneCover_title)) {
            val file = withContext(Dispatchers.IO) { copyIn(uri) }
            apply(Commands.setCover(picture = file.absolutePath))
        }
    }

    /** Back to a frame early in the edit. */
    fun resetCover() {
        if (_ui.value.view?.cover == null) return
        change(t(R.string.phoneCover_title)) { apply(Commands.setCover()) }
    }

    /** A sticker from the Stickers page at the playhead, over the picture, and selected. */
    fun addSticker(card: ShapeCard, name: String) {
        change(t(R.string.phoneEditor_sticker)) {
            val view = apply(Commands.addShapeClip(_ui.value.position, card.style, name))
            view.createdId?.let { id -> _ui.update { it.copy(selected = id) } }
            view
        }
    }

    /**
     * Picked files copied into the app's storage (the engine reads paths),
     * imported one by one in the order picked, then laid down as one run:
     * pictures after the last picture, sound at the playhead.
     */
    fun import(uris: List<Uri>, audio: Boolean) {
        if (uris.isEmpty()) return
        change(t(R.string.mediaPane_import)) {
            var view: ProjectView? = null
            val ids = mutableListOf<String>()
            for (uri in uris) {
                val file = withContext(Dispatchers.IO) { copyIn(uri) }
                val after = api.import(path, file.absolutePath)
                view = after
                val id = after.createdId ?: after.media.firstOrNull { it.path == file.absolutePath || File(it.path).name == file.name }?.id
                if (id != null) ids += id
            }
            if (ids.isEmpty()) return@change view
            val start = if (audio) _ui.value.position else view?.pictureEnd ?: 0.0
            apply(Commands.addClipsInSequence(ids, start))
        }
    }

    /**
     * Picked pictures over the main track: each onto a new lane on top, at
     * the playhead.
     */
    fun importIntoTrack(uris:List<Uri>,trackId:String,start:Double) {
        if(uris.isEmpty()) return
        change(t(R.string.mediaPane_import)) {
            var view=api.get(path)
            require(view.tracks.any{it.id==trackId&&!it.locked&&it.captions==null}){"Track is unavailable"}
            val ids=mutableListOf<String>()
            for(uri in uris) {
                val file=withContext(Dispatchers.IO){copyIn(uri)}
                view=api.import(path,file.absolutePath)
                val id=view.createdId?:view.media.firstOrNull{it.path==file.absolutePath||File(it.path).name==file.name}?.id
                    ?:error("Media import failed")
                ids.add(id)
                _ui.update{it.copy(view=view)}
            }
            var at=start
            if(view.rippleMode) {
                val commands=ids.map{id->
                    val media=view.media.first{it.id==id}
                    val duration=if(media.kind.equals("image",true))5.0 else media.duration?:error("Unknown media duration")
                    Commands.groupRippleInsert(id,trackId,at).also{at+=duration}
                }
                return@change apply(Commands.batch(commands))
            }
            val expected=mutableListOf<Triple<String,Double,Double>>()
            val commands=ids.map{id->
                val media=view.media.firstOrNull{it.id==id}?:error("Imported media missing")
                val kind=media.kind.lowercase()
                require(kind in setOf("video","audio","image")){"Unsupported media"}
                val duration=if(kind=="image")5.0 else media.duration?:error("Unknown media duration")
                require(at.isFinite()&&at>=0&&duration.isFinite()&&duration>0){"Invalid media time"}
                require(view.clips.none{it.trackId==trackId&&it.start<at+duration-1e-6&&it.end>at+1e-6}){"Destination overlaps an existing clip. Imported files are in project media."}
                expected.add(Triple(id,at,duration))
                Commands.addClip(id,trackId,at,false).also{at+=duration}
            }
            val before=view
            val after=apply(Commands.batch(commands))
            val known=before.clips.map{it.id}.toSet()
            val added=after.clips.filter{it.id !in known}.sortedBy{it.start}
            val valid=after.tracks.toString()==before.tracks.toString() && added.size==expected.size &&
                before.clips.all{c->after.clip(c.id)?.toString()==c.toString()} &&
                added.zip(expected).all{(c,e)->c.mediaId==e.first && c.trackId==trackId &&
                    kotlin.math.abs(c.start-e.second)<1e-5 && kotlin.math.abs(c.duration-e.third)<1e-5}
            if(!valid) {
                api.undo(path)
                error("Media placement did not fit the selected track; reverted. Imported files remain in project media.")
            }
            after
        }
    }

    fun importOverlay(uris: List<Uri>) {
        if (uris.isEmpty()) return
        change(t(R.string.phoneEditor_overlay)) {
            var view: ProjectView? = null
            for (uri in uris) {
                val file = withContext(Dispatchers.IO) { copyIn(uri) }
                val after = api.import(path, file.absolutePath)
                val id = after.createdId ?: after.media.firstOrNull { it.path == file.absolutePath || File(it.path).name == file.name }?.id
                    ?: continue
                val lane = apply(Commands.addTrack(bottom = false))
                val trackId = lane.createdId ?: lane.tracks.last().id
                view = apply(Commands.addClip(id, trackId, _ui.value.position, ripple = false))
                view.createdId?.let { created -> _ui.update { it.copy(selected = created) } }
            }
            view
        }
    }

    /** A picked SubRip file's subtitles as captions where it times them, one undo step (#918). */
    fun importSubtitles(uri: Uri, placement: String, size: String) {
        change(t(R.string.captions_captions)) {
            val file = withContext(Dispatchers.IO) { copyIn(uri) }
            try {
                api.captionsImport(path, file.absolutePath, placement, size)
            } finally {
                file.delete()
            }
        }
    }

    private fun copyIn(uri: Uri): File {
        val resolver = getApplication<Application>().contentResolver
        var name = "picked-${System.currentTimeMillis()}"
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) name = it.getString(0) ?: name
        }
        // Each pick its own file: two picks of one name are two files.
        val target = File(app.mediaDir, "${System.currentTimeMillis()}-${name.replace('/', '_')}")
        val input = resolver.openInputStream(uri) ?: throw IOException("The provider would not open $uri")
        input.use { stream -> target.outputStream().use { stream.copyTo(it, 1 shl 20) } }
        return target
    }

    // -- export --

    fun export(choice: ExportChoice) {
        val view = _ui.value.view ?: return
        pause()
        viewModelScope.launch {
            // The document on disk first: what renders is what was saved.
            try {
                api.save(path)
            } catch (error: Exception) {
                Log.w(TAG, "save before export failed", error)
            }
            exports.start(path, view.name.ifBlank { "Concat" }, view.width, view.height, choice)
                .onFailure { say(it.message ?: t(R.string.phoneEditor_exportNotStarted)) }
        }
    }

    // -- lifecycle --

    fun save() {
        if (closed) return
        app.scope.launch {
            try {
                api.save(path)
            } catch (error: Exception) {
                Log.w(TAG, "save failed", error)
            }
        }
    }

    /** Back: save, close the project, let the preview go, then [done]. */
    fun close(done: () -> Unit) {
        if (closed) return done()
        closed = true
        autosaveJob?.cancel()
        app.media.setPlaybackActive(false)
        val shown = preview
        preview = null
        viewModelScope.launch {
            edits.withLock {
            withContext(NonCancellable + Dispatchers.IO) {
                try {
                    shown?.pause()
                    shown?.release()
                    writeCard()
                    api.close(path, save = true)
                } catch (error: Exception) {
                    Log.w(TAG, "close failed", error)
                }
            }
            }
            done()
        }
    }

    /**
     * The projects screen's card for this project: a frame from the edit
     * (`preview.frame` to a PNG in the folder) and its length, written as
     * the editor closes.
     */
    private suspend fun writeCard() {
        val view = _ui.value.view ?: return
        val folder = File(path)
        try {
            File(folder, CARD).writeText(
                JSONObject().put("duration", view.duration).put("clips", view.clips.size)
                    .put("savedAt", System.currentTimeMillis()).toString(),
            )
        } catch (error: Exception) {
            Log.w(TAG, "no card for $path", error)
        }
        if (view.clips.isEmpty()) {
            File(folder, THUMBNAIL).delete()
            return
        }
        val tall = view.height >= view.width
        val width = if (tall) 270 else 480
        val height = (width * view.height.toDouble() / view.width.coerceAtLeast(1)).toInt()
        try {
            api.projectCover(path, File(folder, THUMBNAIL).absolutePath, width, height)
        } catch (error: Exception) {
            Log.w(TAG, "no thumbnail for $path: ${error.message}")
        }
    }

    override fun onCleared() {
        app.media.setPlaybackActive(false)
        val shown = preview
        preview = null
        if (shown != null) app.scope.launch(Dispatchers.IO) { shown.release() }
    }

    fun dismissMessage() = _ui.update { it.copy(message = null) }
    private fun t(@StringRes id: Int, vararg args: Any): String = getApplication<Application>().getString(id, *args)
    private fun say(message: String) = _ui.update { it.copy(message = message) }
    private fun selectedClip() = _ui.value.view?.clip(_ui.value.selected)

    companion object {
        private const val TAG = "concat-editor"
        /** Vulkan, falling back to OpenGL ES inside the engine. */
        private const val MODE = "vulkan"
        /** The projects screen's card for a project: its frame and its facts, in its folder. */
        const val THUMBNAIL = ".concat-thumb.png"
        const val CARD = ".concat-card.json"
        /** The timeline's cover square, painted at this many pixels a side. */
        private const val COVER_SIDE = 160
    }
}
