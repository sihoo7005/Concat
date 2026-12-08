package app.concat.editor

import app.concat.editor.api.Commands
import app.concat.editor.api.ProjectView
import app.concat.editor.api.ClipKind
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import kotlin.math.abs

internal fun captionRevision(session: String, view: ProjectView): String =
    MessageDigest.getInstance("SHA-256").digest((session + view.copy(createdId = null).toString()).toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it.toInt() and 255) }

private data class Cue(val track: String, val start: Double, val end: Double, val text: String)

/** Plan against one snapshot; engine commits the entire batch as one undo step. */
internal data class CaptionPlan(val command: JSONObject, val verify: (ProjectView) -> Boolean)

internal fun captionBatch(view: ProjectView, operations: JSONArray): CaptionPlan {
    require(operations.length() in 1..100) { "Use 1-100 operations" }
    if ((0 until operations.length()).any { operations.getJSONObject(it).optString("action") in setOf("style","copyStyle") }) return captionStyleBatch(view,operations)
    // Exact text partitions use the native split command, so both pieces keep their look.
    if ((0 until operations.length()).all { operations.getJSONObject(it).optString("action") == "split" }) {
        val copies=(0 until operations.length()).all {
            val op=operations.getJSONObject(it)
            val original=view.clip(op.getString("clipId"))?.text?.optString("content")
            original!=null && op.optString("leftText")==original && op.optString("rightText")==original
        }
        if(copies) {
            val splits=(0 until operations.length()).map { operations.getJSONObject(it) }
            val clips=splits.map { op ->
                val c=view.clip(op.getString("clipId")) ?: error("Unknown text clip")
                val at=op.getDouble("at")
                require(c.kind==ClipKind.Text && at.isFinite() && at>c.start+1.0/60 && at<c.end-1.0/60)
                c to at
            }
            require(clips.map { it.first.id }.toSet().size==clips.size)
            return CaptionPlan(Commands.batch(clips.map { (c,at)->Commands.splitClips(listOf(c.id),at) })) { after ->
                val added=after.clips.filter { view.clip(it.id)==null }
                after.clips.size==view.clips.size+clips.size && added.size==clips.size &&
                    clips.all { (old,at)->
                        val head=after.clip(old.id)
                        head!=null && abs(head.start-old.start)<0.002 && abs(head.end-at)<0.002 && styleEquals(head.text,old.text) &&
                            added.count { it.trackId==old.trackId && abs(it.start-at)<0.002 && abs(it.end-old.end)<0.002 && styleEquals(it.text,old.text) }==1
                    } && view.clips.filter { old->clips.none { it.first.id==old.id } }.all { old->after.clip(old.id)?.toString()==old.toString() } && after.tracks.toString()==view.tracks.toString()
            }
        }
        val exact=(0 until operations.length()).all {
            val op=operations.getJSONObject(it)
            val original=view.clip(op.getString("clipId"))?.text?.optString("content")
            original!=null && op.getString("leftText")+op.getString("rightText")==original
        }
        if(exact) return nativeTextSplitBatch(view,operations)
    }
    val retimed=mutableMapOf<String,Pair<Double,Double>>()
    val lanes = view.tracks.filter { it.captions != null }.associateBy { it.id }
    val removed = linkedSetOf<String>()
    val touched = linkedSetOf<String>()
    val added = mutableListOf<Cue>()
    val changes = mutableListOf<JSONObject>()
    val updated = mutableMapOf<String,String>()
    val limit = view.clips.filter { it.kind != ClipKind.Text }.maxOfOrNull { it.end } ?: view.duration
    fun caption(id: String): app.concat.editor.api.Clip {
        val c = view.clip(id) ?: error("Unknown caption: $id")
        require(c.trackId in lanes && c.kind == ClipKind.Text && c.text != null) { "Not a caption: $id" }
        require(touched.add(id)) { "Repeated caption ID: $id" }
        return c
    }
    fun words(text: String): String {
        require(text.isNotBlank() && text.length <= 2000) { "Invalid caption text" }
        return text
    }
    fun cue(track: String, start: Double, end: Double, text: String) {
        require(track in lanes) { "Not an existing caption track" }
        require(start.isFinite() && end.isFinite() && start >= 0 && end <= limit+0.000001 && end-start >= 0.04) { "Invalid caption interval" }
        added.add(Cue(track,start,end,words(text)))
    }
    for (i in 0 until operations.length()) {
        val op = operations.getJSONObject(i)
        when (op.getString("action")) {
            "add" -> cue(op.getString("trackId"),op.getDouble("start"),op.getDouble("end"),op.getString("text"))
            "delete" -> removed.add(caption(op.getString("clipId")).id)
            "update" -> {
                val c = caption(op.getString("clipId"))
                val text = words(if (op.has("text")) op.getString("text") else c.text!!.getString("content"))
                val start = if (op.has("start")) op.getDouble("start") else c.start
                val end = if (op.has("end")) op.getDouble("end") else c.end
                require(start.isFinite() && end.isFinite() && start>=0 && end<=limit+0.000001 && end-start>=0.04) { "Invalid caption interval" }
                if(start!=c.start || end!=c.end) retimed[c.id]=start to end
                if(text!=c.text!!.getString("content")) {
                    val style=JSONObject(c.text.toString()).put("content",text).put("runs",JSONArray())
                    updated[c.id]=text
                    changes.add(Commands.updateClip(c.id,JSONObject().put("text",style)))
                }
            }
            "split" -> {
                val c = caption(op.getString("clipId"))
                val at = op.getDouble("at")
                removed.add(c.id)
                cue(c.trackId,c.start,at,op.getString("leftText"))
                cue(c.trackId,at,c.end,op.getString("rightText"))
            }
            "merge" -> {
                val ids = op.getJSONArray("clipIds")
                require(ids.length() in 2..100)
                val clips = (0 until ids.length()).map { caption(ids.getString(it)) }.sortedBy { it.start }
                val track = clips.first().trackId
                require(clips.all { it.trackId == track }) { "Merge requires one caption track" }
                clips.forEach { removed.add(it.id) }
                cue(track,clips.first().start,clips.maxOf { it.end },op.getString("text"))
            }
            else -> error("Unknown caption action")
        }
    }
    // Reject overlap before the engine can silently shift a cue or create a different lane.
    for (track in (added.map { it.track } + retimed.keys.map { view.clip(it)!!.trackId }).toSet()) {
        val cues=added.filter { it.track==track }
        val held = view.clips.filter { it.trackId == track && it.id !in removed }
            .map { retimed[it.id] ?: (it.start to it.end) }
        val spans = (held + cues.map { it.start to it.end }).sortedBy { it.first }
        require(spans.zipWithNext().none { (a,b) -> a.second > b.first+0.000001 }) { "Caption intervals overlap on track $track" }
    }
    // Shrink before moving; grow only after all moves land. IDs, styling and motion stay intact.
    val timing=mutableListOf<JSONObject>()
    if(removed.isNotEmpty()) timing.add(Commands.removeClips(removed.toList(),ripple=false))
    for((id,span) in retimed) {
        val old=view.clip(id)!!
        val delta=span.second-span.first-old.duration
        if(delta < -0.000001) timing.add(Commands.trimClip(id,"end",delta,false))
    }
    val moves=retimed.mapNotNull { (id,span) -> view.clip(id)!!.let { old -> if(abs(old.start-span.first)>0.000001) Triple(id,span.first,old.trackId) else null } }
    if(moves.isNotEmpty()) timing.add(Commands.moveClips(moves))
    for((id,span) in retimed) {
        val old=view.clip(id)!!
        val delta=span.second-span.first-old.duration
        if(delta > 0.000001) timing.add(Commands.trimClip(id,"end",delta,false))
    }
    changes.addAll(0,timing)
    for ((track,cues) in added.groupBy { it.track }) {
        val list = JSONArray()
        cues.sortedBy { it.start }.forEach { c ->
            list.put(JSONObject().put("start",c.start).put("duration",c.end-c.start).put("text",c.text))
        }
        changes.add(JSONObject().put("op","placeCaptions").put("trackId",track).put("look",lanes.getValue(track).captions).put("cues",list))
    }
    require(changes.isNotEmpty()) { "No changes" }
    return CaptionPlan(Commands.batch(changes)) { after ->
        val beforeIds = view.clips.map { it.id }.toSet()
        val actualNew = after.clips.filter { it.id !in beforeIds }
        after.clips.size == view.clips.size - removed.size + added.size &&
            removed.none { after.clip(it) != null } &&
            view.clips.filter { it.id !in removed }.all { old ->
                val c = after.clip(old.id)
                c != null && c.trackId == old.trackId && kotlin.math.abs(c.start-(retimed[old.id]?.first ?: old.start)) < 0.002 &&
                    kotlin.math.abs(c.end-(retimed[old.id]?.second ?: old.end)) < 0.002 &&
                    styleEquals(c.text,if(old.id in updated) JSONObject(old.text!!.toString()).put("content",updated[old.id]).put("runs",JSONArray()) else old.text) &&
                    styleEquals(c.motion,old.motion) && c.scale==old.scale && c.offsetX==old.offsetX && c.offsetY==old.offsetY
            } && actualNew.size == added.size && added.all { wanted ->
                actualNew.count { c -> c.trackId == wanted.track && kotlin.math.abs(c.start-wanted.start) < 0.002 &&
                    kotlin.math.abs(c.end-wanted.end) < 0.002 && c.text?.optString("content") == wanted.text } == 1
            }
    }
}

private fun nativeTextSplitBatch(view:ProjectView,operations:JSONArray):CaptionPlan {
    data class Split(val old:app.concat.editor.api.Clip,val at:Double,val left:JSONObject,val right:JSONObject)
    val splits=linkedMapOf<String,Split>()
    val commands=mutableListOf<JSONObject>()
    fun part(style:JSONObject,words:String,from:Int,to:Int):JSONObject {
        val ranges=JSONArray()
        val original=style.optJSONArray("runs") ?: JSONArray()
        for(i in 0 until original.length()) {
            val run=original.getJSONObject(i)
            val a=maxOf(from,run.getInt("start"))
            val b=minOf(to,run.getInt("end"))
            if(a<b) ranges.put(JSONObject(run.toString()).put("start",a-from).put("end",b-from))
        }
        return JSONObject(style.toString()).put("content",words).put("runs",ranges)
    }
    for(i in 0 until operations.length()) {
        val op=operations.getJSONObject(i)
        val id=op.getString("clipId")
        val c=view.clip(id) ?: error("Unknown text clip: $id")
        val style=c.text ?: error("Not a text clip")
        require(c.kind==ClipKind.Text && id !in splits) { "Invalid or repeated text clip" }
        val left=op.getString("leftText")
        val right=op.getString("rightText")
        require(left.isNotBlank() && right.isNotBlank() && left+right==style.getString("content")) { "Split must preserve the original text" }
        val boundary=left.codePointCount(0,left.length)
        val all=style.getString("content")
        require(all.offsetByCodePoints(0,boundary)==left.length) { "Invalid Unicode character boundary" }
        val graphemes=android.icu.text.BreakIterator.getCharacterInstance().apply { setText(all) }
        require(graphemes.isBoundary(left.length)) { "Choose a whole character boundary" }
        val at=op.getDouble("at")
        require(at.isFinite() && at>c.start+1.0/60 && at<c.end-1.0/60) { "Split must be inside the clip" }
        splits[id]=Split(c,at,part(style,left,0,boundary),part(style,right,boundary,all.codePointCount(0,all.length)))
        commands.add(Commands.splitTextClip(id,at,boundary))
    }
    return CaptionPlan(Commands.batch(commands)) { after ->
        val new=after.clips.filter { c -> view.clip(c.id)==null }
        fun matches(c:app.concat.editor.api.Clip,old:app.concat.editor.api.Clip,start:Double,end:Double,style:JSONObject):Boolean =
            c.kind==old.kind && c.trackId==old.trackId && abs(c.start-start)<0.002 && abs(c.end-end)<0.002 &&
                styleEquals(c.text,style) && styleEquals(c.motion,old.motion) &&
                abs(c.scale-old.scale)<0.000001 && abs(c.offsetX-old.offsetX)<0.000001 &&
                abs(c.offsetY-old.offsetY)<0.000001 && abs(c.rotation-old.rotation)<0.000001
        after.clips.size==view.clips.size+splits.size && new.size==splits.size &&
            after.tracks.toString()==view.tracks.toString() &&
            view.clips.all { old ->
                val c=after.clip(old.id)
                val split=splits[old.id]
                if(c==null) false else if(split==null) c.toString()==old.toString()
                else matches(c,old,old.start,split.at,split.left) &&
                    new.count { matches(it,old,split.at,old.end,split.right) }==1
            }
    }
}
