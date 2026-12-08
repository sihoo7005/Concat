package app.concat.editor

import app.concat.editor.api.*
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs

/** Conservative non-ripple edits; never change caption or unrelated clip timing. */
internal fun videoBatch(view: ProjectView, operations: JSONArray): CaptionPlan {
    require(operations.length() in 1..30) { "Use 1-30 operations" }
    val touched = mutableSetOf<String>()
    val maskEdits = mutableSetOf<String>()
    val commands = mutableListOf<JSONObject>()
    val expected = mutableListOf<Clip>()
    val tails = mutableListOf<Clip>()
    val deleted = mutableSetOf<String>()
    val margin = maxOf(0.12, 2.0 / view.fps.coerceAtLeast(1.0))
    for (i in 0 until operations.length()) {
        val op = operations.getJSONObject(i)
        val c = view.clip(op.getString("clipId")) ?: error("Unknown clip")
        require(c.kind in setOf(ClipKind.Video,ClipKind.Image,ClipKind.Audio) && touched.add(c.id)) { "Use one operation per existing media clip" }
        require(c.trackId !in view.tracks.filter { it.captions != null }.map { it.id })
        require(c.speed.isFinite() && c.speed > 0)
        when (op.getString("action")) {
            "split" -> {
                require(c.kind!=ClipKind.Image) { "Use image duration/trim editing in app" }
                val at = op.getDouble("at")
                require(at.isFinite() && at-c.start >= margin && c.end-at >= margin) { "Split must be inside clip" }
                commands.add(Commands.splitClips(listOf(c.id),at))
                expected.add(c.copy(duration=at-c.start))
                tails.add(c.copy(start=at,duration=c.end-at,sourceStart=c.sourceStart+(at-c.start)*c.speed))
            }
            "trim" -> {
                val start = if(op.has("start")) op.getDouble("start") else c.start
                val end = if(op.has("end")) op.getDouble("end") else c.end
                require(start.isFinite() && end.isFinite() && start>=c.start && start<=c.end-margin && end<=86400 && (c.kind==ClipKind.Image || end<=c.end) && end-start>=margin && (start!=c.start || end!=c.end)) { "Invalid trim interval" }
                require(view.clips.none { it.id!=c.id && it.trackId==c.trackId && it.start<end-0.000001 && it.end>start+0.000001 }) { "Trim overlaps another clip" }
                if(start>c.start) commands.add(Commands.trimClip(c.id,"start",start-c.start,false))
                if(end!=c.end) commands.add(Commands.trimClip(c.id,"end",end-c.end,false))
                expected.add(c.copy(start=start,duration=end-start,sourceStart=c.sourceStart+(start-c.start)*c.speed))
            }
            "delete" -> {
                commands.add(Commands.removeClips(listOf(c.id),false))
                deleted.add(c.id)
            }
            "transform" -> {
                require(c.kind!=ClipKind.Audio || listOf("scale","offsetX","offsetY","rotation","crop").none{op.has(it)}) { "Audio has no picture transform" }
                require(c.kind!=ClipKind.Image || listOf("volume","muted").none{op.has(it)}) { "Image has no audio" }
                require(c.keys.keys.none { it in setOf("scale","offsetX","offsetY","rotation") }) { "Animated transform not supported yet" }
                val scale = if(op.has("scale")) op.getDouble("scale") else c.scale
                val x = if(op.has("offsetX")) op.getDouble("offsetX") else c.offsetX
                val y = if(op.has("offsetY")) op.getDouble("offsetY") else c.offsetY
                require(scale in 0.1..8.0 && x in -2.0..2.0 && y in -2.0..2.0)
                val rotation=layoutNumber(op,"rotation",c.rotation,-360.0,360.0)
                val crop=if(op.has("crop")) { if(op.isNull("crop"))null else layoutCrop(op.getJSONObject("crop")) } else c.crop
                val muted=if(op.has("muted"))op.getBoolean("muted") else c.muted
                val volume=layoutNumber(op,"volume",c.volume,0.0,4.0)
                require(!op.has("volume") || "volume" !in c.keys){"Cannot replace animated volume"}
                val patch=JSONObject()
                val masks=if(op.has("crop"))layoutMasks(view,c,op,crop)else c.masks
                if(op.has("crop")) {
                    maskEdits.add(c.id)
                    patch.put("crop",crop?:JSONObject.NULL)
                    if(readRoundness(c)>0)patch.put("masks",JSONArray(masks))
                }
                if(op.has("muted"))patch.put("muted",muted)
                if(op.has("volume"))patch.put("volume",volume)
                if(patch.length()>0)commands.add(Commands.updateClip(c.id,patch))
                if(c.kind!=ClipKind.Audio) commands.add(Commands.setClipTransform(c.id,scale,x,y,rotation))
                expected.add(c.copy(scale=scale,offsetX=x,offsetY=y,rotation=rotation,crop=crop,muted=muted,volume=volume,masks=masks))
            }
            else -> error("Unknown video action")
        }
    }
    fun close(a: Double,b: Double) = abs(a-b)<0.002
    fun matches(a: Clip,b: Clip) = a.kind==b.kind && a.trackId==b.trackId && a.mediaId==b.mediaId &&
        close(a.start,b.start) && close(a.end,b.end) && close(a.sourceStart,b.sourceStart) &&
        close(a.scale,b.scale) && close(a.offsetX,b.offsetX) && close(a.offsetY,b.offsetY) &&
        close(a.rotation,b.rotation) && close(a.speed,b.speed) && styleEquals(a.crop,b.crop) && (b.id !in maskEdits || maskMatches(a.masks,b.masks)) && a.muted==b.muted && close(a.volume,b.volume)
    return CaptionPlan(Commands.batch(commands)) { after ->
        val oldIds = view.clips.map { it.id }.toSet()
        val newClips = after.clips.filter { it.id !in oldIds }
        after.clips.size == view.clips.size-deleted.size+tails.size &&
            deleted.none { after.clip(it)!=null } &&
            expected.all { want -> after.clip(want.id)?.let { matches(it,want) } == true } &&
            newClips.size==tails.size && tails.all { want -> newClips.count { matches(it,want) }==1 } &&
            view.clips.filter { it.id !in touched }.all { old -> after.clip(old.id)?.toString()==old.toString() } &&
            after.tracks.toString()==view.tracks.toString()
    }
}
