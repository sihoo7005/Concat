package app.concat.editor

import app.concat.editor.api.Commands
import app.concat.editor.api.ClipKind
import app.concat.editor.api.ProjectView
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs

private val colourPattern = Regex("#[0-9a-fA-F]{6}([0-9a-fA-F]{2})?")
internal fun validStyleColour(value: String) = colourPattern.matches(value)
private fun checkColour(value: String, allowEmpty: Boolean = false) {
    require(validStyleColour(value) || (allowEmpty && value.isEmpty())) { "Use #RRGGBB or #RRGGBBAA" }
}
private fun num(o: JSONObject, key: String, lo: Double, hi: Double): Double {
    val n = o.getDouble(key)
    require(n.isFinite() && n in lo..hi) { "$key must be in $lo..$hi" }
    return n
}
internal fun styleEquals(a: Any?, b: Any?): Boolean {
    if (a == null || a == JSONObject.NULL) return b == null || b == JSONObject.NULL
    if (b == null || b == JSONObject.NULL) return false
    return when {
        a is Number && b is Number -> abs(a.toDouble()-b.toDouble()) < 0.000001
        a is JSONObject && b is JSONObject -> (a.keys().asSequence().toSet()+b.keys().asSequence().toSet()).all { styleEquals(a.opt(it),b.opt(it)) }
        a is JSONArray && b is JSONArray -> a.length()==b.length() && (0 until a.length()).all { styleEquals(a.opt(it),b.opt(it)) }
        a is String && b is String && validStyleColour(a) && validStyleColour(b) ->
            a.lowercase().removeSuffix(if(a.length==9) "ff" else "!")==b.lowercase().removeSuffix(if(b.length==9) "ff" else "!")
        else -> a==b
    }
}
private fun validateRuns(runs: JSONArray, text: String) {
    val count=text.codePointCount(0,text.length)
    require(runs.length()<=minOf(2000,count)) { "Too many text ranges" }
    var previous=0
    for(i in 0 until runs.length()) {
        val r=runs.getJSONObject(i)
        val start=num(r,"start",0.0,count.toDouble())
        val end=num(r,"end",0.0,count.toDouble())
        require(start==start.toInt().toDouble() && end==end.toInt().toDouble() && start>=previous && end>start) { "Use sorted non-overlapping Unicode character ranges [start,end)" }
        previous=end.toInt()
        for(k in r.keys()) if(k!="start" && k!="end" && !r.isNull(k)) when(k) {
            "color","strokeColor" -> checkColour(r.getString(k))
            "fontScale" -> num(r,k,0.25,4.0)
            "fontWeight" -> num(r,k,100.0,900.0)
            "italic","underline","strikethrough" -> r.getBoolean(k)
            else -> error("Unsupported text range property: $k")
        }
    }
}
internal fun patchTextStyle(base: JSONObject, patch: JSONObject): JSONObject {
    val result=JSONObject(base.toString())
    for(k in patch.keys()) {
        when(k) {
            "fontFamily" -> require(patch.getString(k).length in 1..100)
            "fontSize" -> num(patch,k,0.01,0.3)
            "fontWeight" -> num(patch,k,100.0,900.0)
            "color","strokeColor" -> checkColour(patch.getString(k))
            "background" -> checkColour(patch.getString(k),true)
            "strokeWidth" -> num(patch,k,0.0,0.05)
            "backgroundPaddingX","backgroundPaddingY","backgroundRadius" -> num(patch,k,0.0,0.15)
            "shadow","italic","underline","strikethrough" -> patch.getBoolean(k)
            "opacity" -> num(patch,k,0.0,1.0)
            "align" -> require(patch.getString(k) in listOf("left","center","right"))
            "runs" -> validateRuns(patch.getJSONArray(k),base.getString("content"))
            else -> error("Unsupported text style property: $k")
        }
        result.put(k,patch.get(k))
    }
    return result
}
private val moves=setOf("fade","slide-left","slide-right","slide-up","slide-down","zoom-in","zoom-out","pop","drop","rise","spin","flip","swing","squash")
private val loops=setOf("pulse","heartbeat","float","wiggle","sway","jitter","spin","flicker","breathe")
private fun patchMotion(base: JSONObject?, patch: JSONObject): JSONObject? {
    val result=JSONObject(base?.toString() ?: "{}")
    for(k in patch.keys()) {
        require(k in setOf("in","out","loop"))
        if(!patch.isNull(k)) {
            val m=patch.getJSONObject(k)
            require(m.getString("kind") in if(k=="loop") loops else moves) { "Unsupported motion" }
            num(m,"seconds",0.04,10.0)
            if(k=="loop") num(m,"amount",0.0,2.0)
        }
        result.put(k,patch.get(k))
    }
    return result.takeUnless { value -> listOf("in","out","loop").all { value.isNull(it) } }
}

/** Restyle text clips without changing their words, IDs, lane or timing. */
internal fun captionStyleBatch(view: ProjectView, operations: JSONArray): CaptionPlan {
    val changes=mutableListOf<JSONObject>()
    val expected=mutableMapOf<String,Triple<JSONObject,JSONObject?,Triple<Double,Double,Double>>>()
    for(i in 0 until operations.length()) {
        val op=operations.getJSONObject(i)
        val action=op.getString("action")
        require(action=="style" || action=="copyStyle") { "Style operations must be separate from timing edits" }
        val ids=if(op.has("clipIds")) op.getJSONArray("clipIds") else JSONArray().put(op.getString("clipId"))
        require(ids.length() in 1..100)
        val source=if(action=="copyStyle") view.clip(op.getString("sourceClipId"))?.takeIf { it.kind==ClipKind.Text && it.text!=null } ?: error("Invalid source text clip") else null
        for(j in 0 until ids.length()) {
            val id=ids.getString(j)
            val c=view.clip(id) ?: error("Unknown text clip: $id")
            require(c.kind==ClipKind.Text && c.text!=null && id !in expected && expected.size<100) { "Invalid or repeated text clip" }
            val base=JSONObject((source?.text ?: c.text).toString()).put("content",c.text.getString("content"))
            if(source!=null) base.put("runs",c.text.optJSONArray("runs") ?: JSONArray())
            val preset=when(op.optString("preset","")) {
                "" -> JSONObject()
                "basic" -> JSONObject().put("color","#ffffff").put("fontWeight",600).put("fontSize",0.038456).put("background","#000000b3").put("backgroundPaddingX",0.018).put("backgroundPaddingY",0.004).put("backgroundRadius",0).put("strokeWidth",0)
                "emphasis" -> JSONObject().put("background","").put("color","#ff8a00").put("fontWeight",800).put("fontSize",0.052).put("strokeColor","#ffffff").put("strokeWidth",0.004)
                else -> error("Unknown text preset")
            }
            val style=patchTextStyle(patchTextStyle(base,preset),op.optJSONObject("style") ?: JSONObject())
            val presetMotion=when(op.optString("preset","")) {
                "basic" -> JSONObject().put("in",JSONObject().put("kind","zoom-in").put("seconds",0.05)).put("out",JSONObject.NULL).put("loop",JSONObject.NULL)
                else -> if(source!=null) source.motion else c.motion
            }
            val motion=if(op.has("motion")) patchMotion(presetMotion,op.getJSONObject("motion")) else presetMotion
            val transform=op.optJSONObject("transform")
            val scale=if(transform?.has("scale")==true) num(transform,"scale",0.1,8.0) else c.scale
            val x=if(transform?.has("offsetX")==true) num(transform,"offsetX",-2.0,2.0) else c.offsetX
            val y=if(transform?.has("offsetY")==true) num(transform,"offsetY",-2.0,2.0) else c.offsetY
            if(transform!=null) {
                require(c.keys.keys.none { it in setOf("scale","offsetX","offsetY","rotation") }) { "Cannot replace animated transform" }
                require(transform.keys().asSequence().all { it in setOf("scale","offsetX","offsetY") })
                changes.add(Commands.setClipTransform(id,scale,x,y,c.rotation))
            }
            val patch=JSONObject().put("text",style)
            if(op.has("motion") || source!=null || op.optString("preset")=="basic") patch.put("motion",motion ?: JSONObject.NULL)
            changes.add(Commands.updateClip(id,patch))
            expected[id]=Triple(style,motion,Triple(scale,x,y))
        }
    }
    require(changes.isNotEmpty())
    return CaptionPlan(Commands.batch(changes)) { after ->
        after.clips.size==view.clips.size && after.tracks.map{it.toString()}==view.tracks.map{it.toString()} &&
        view.clips.all { old ->
            val c=after.clip(old.id)
            val e=expected[old.id]
            if(c==null) false else if(e==null) c.toString()==old.toString()
            else c.copy(text=old.text,motion=old.motion,scale=old.scale,offsetX=old.offsetX,offsetY=old.offsetY).toString()==old.toString() &&
                styleEquals(c.text,e.first) && styleEquals(c.motion,e.second) &&
                abs(c.scale-e.third.first)<0.000001 && abs(c.offsetX-e.third.second)<0.000001 && abs(c.offsetY-e.third.third)<0.000001
        }
    }
}
