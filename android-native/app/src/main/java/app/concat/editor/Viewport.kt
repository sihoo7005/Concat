package app.concat.editor

import app.concat.editor.api.Clip
import app.concat.editor.api.ProjectView
import app.concat.editor.api.Commands
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs

internal const val VIEWPORT_MARKER = "concat.viewport.v1"
internal const val ROUND_MARKER = "concat.rounded.v1"
internal const val BORDER_MARKER = "concat.border.v1:"
internal fun isBorderMask(mask:JSONObject)=mask.optString("name").startsWith(BORDER_MARKER) && mask.optString("mode")=="none"
internal fun isLayoutMask(mask:JSONObject)=isViewportMask(mask)||isBorderMask(mask)||mask.optString("name")==ROUND_MARKER
internal fun readBorder(c:Clip):JSONObject? {
    val m=c.masks.firstOrNull(::isBorderMask)?:return null
    return JSONObject().put("color",m.optString("name").removePrefix(BORDER_MARKER)).put("width",m.optJSONObject("source")?.optDouble("width",0.0)?:0.0)
}
internal fun isViewportMask(mask:JSONObject)=mask.optString("name")==VIEWPORT_MARKER && mask.optString("mode")=="none"
internal fun readViewport(c:Clip):JSONObject? {
    val m=c.masks.firstOrNull(::isViewportMask)?:return null
    val s=m.optJSONObject("source")?:return null
    val w=s.optDouble("width",1.0);val h=s.optDouble("height",1.0)
    val x=0.5+m.optDouble("x",0.0);val y=0.5+m.optDouble("y",0.0)
    return JSONObject().put("left",(x-w/2).coerceIn(0.0,1.0)).put("top",(y-h/2).coerceIn(0.0,1.0))
        .put("right",(x+w/2).coerceIn(0.0,1.0)).put("bottom",(y+h/2).coerceIn(0.0,1.0))
}
internal fun validateViewport(raw:JSONObject):JSONObject {
    val keys=listOf("left","top","right","bottom")
    require(raw.keys().asSequence().all{it in keys} && keys.all{raw.has(it)}){"Use normalized left/top/right/bottom output coordinates"}
    val out=JSONObject()
    keys.forEach{k->out.put(k,layoutNumber(raw,k,0.0,0.0,1.0))}
    require(out.getDouble("right")-out.getDouble("left")>=0.049999 &&
        out.getDouble("bottom")-out.getDouble("top")>=0.049999){"Viewport must be at least 5% in both dimensions"}
    return out
}
internal fun viewportMask(rect:JSONObject,old:JSONObject?):JSONObject {
    val l=rect.getDouble("left");val t=rect.getDouble("top");val r=rect.getDouble("right");val b=rect.getDouble("bottom")
    return JSONObject().apply {
        old?.optString("id")?.takeIf{it.isNotBlank()}?.let{put("id",it)}
    }.put("name",VIEWPORT_MARKER).put("mode","none").put("x",(l+r)/2-0.5).put("y",(t+b)/2-0.5)
        .put("source",JSONObject().put("kind","shape").put("shape","rectangle").put("width",r-l).put("height",b-t).put("roundness",0.0))
}
internal fun readRoundness(c:Clip)=c.masks.firstOrNull{it.optString("name")==ROUND_MARKER}?.optJSONObject("source")?.optDouble("roundness",0.0)?:0.0

/** The rectangle follows the cropped picture; sizing is in fitted short-side units. */
internal fun roundMask(view:ProjectView,c:Clip,crop:JSONObject?,amount:Double,old:JSONObject?):JSONObject {
    val media=view.mediaOf(c)?:error("Missing source")
    require(media.width>0&&media.height>0){"Source resolution unavailable"}
    val w=media.width*(1-(crop?.optDouble("left",0.0)?:0.0)-(crop?.optDouble("right",0.0)?:0.0))
    val h=media.height*(1-(crop?.optDouble("top",0.0)?:0.0)-(crop?.optDouble("bottom",0.0)?:0.0))
    val fit=minOf(view.width/w,view.height/h)
    val fw=kotlin.math.round(w*fit).coerceAtLeast(1.0);val fh=kotlin.math.round(h*fit).coerceAtLeast(1.0)
    val short=minOf(fw,fh)
    return JSONObject().apply{old?.optString("id")?.takeIf{it.isNotBlank()}?.let{put("id",it)}}
        .put("name",ROUND_MARKER).put("mode","intersect")
        .put("source",JSONObject().put("kind","shape").put("shape","rectangle")
            .put("width",fw/short).put("height",fh/short).put("roundness",amount))
}
internal fun layoutMasks(view:ProjectView,c:Clip,op:JSONObject,crop:JSONObject?=c.crop):List<JSONObject> {
    var masks=c.masks.toMutableList()
    if(op.has("viewport")){
        val old=masks.firstOrNull(::isViewportMask)
        masks.removeAll(::isViewportMask)
        if(!op.isNull("viewport"))masks.add(viewportMask(validateViewport(op.getJSONObject("viewport")),old))
    }
    if(op.has("roundness") || (op.has("crop") && masks.any{it.optString("name")==ROUND_MARKER})){
        val amount=layoutNumber(op,"roundness",readRoundness(c),0.0,1.0)
        val old=masks.firstOrNull{it.optString("name")==ROUND_MARKER}
        masks.removeAll{it.optString("name")==ROUND_MARKER}
        if(amount>0)masks.add(roundMask(view,c,crop,amount,old))
    }
    if(op.has("border")) {
        val old=masks.firstOrNull(::isBorderMask)
        masks.removeAll(::isBorderMask)
        if(!op.isNull("border")) {
            val border=op.getJSONObject("border")
            val raw=border.getString("color")
            require(validStyleColour(raw)){"Use #RRGGBB or #RRGGBBAA"}
            val color=(if(raw.length==7)raw+"ff" else raw).lowercase()
            val width=layoutNumber(border,"width",0.0,0.0,0.15)
            if(width>0) masks.add(JSONObject().apply{old?.optString("id")?.takeIf{it.isNotBlank()}?.let{put("id",it)}}
                .put("name",BORDER_MARKER+color).put("mode","none")
                .put("source",JSONObject().put("kind","shape").put("shape","rectangle").put("width",width).put("height",1.0).put("roundness",0.0)))
        }
    }
    return masks
}
internal fun maskMatches(actual:List<JSONObject>,expected:List<JSONObject>):Boolean {
    if(actual.size!=expected.size)return false
    return actual.zip(expected).all{(a,b)->
        if(isLayoutMask(b)) {
            a.optString("name")==b.optString("name") && a.optString("mode")==b.optString("mode") &&
                styleEquals(a.optJSONObject("source"),b.optJSONObject("source")) &&
                abs(a.optDouble("x",0.0)-b.optDouble("x",0.0))<0.000002 &&
                abs(a.optDouble("y",0.0)-b.optDouble("y",0.0))<0.000002
        } else styleEquals(a,b)
    }
}
internal fun layoutEdit(view:ProjectView,op:JSONObject):CaptionPlan {
    val c=view.clip(op.getString("clipId"))?:error("Unknown clip")
    require(c.kind==app.concat.editor.api.ClipKind.Video || c.kind==app.concat.editor.api.ClipKind.Image)
    require(op.has("viewport")||op.has("roundness")||op.has("border"))
    val masks=layoutMasks(view,c,op)
    return CaptionPlan(Commands.updateClip(c.id,JSONObject().put("masks",JSONArray(masks)))) {after->
        val changed=after.clip(c.id)
        changed!=null && maskMatches(changed.masks,masks) &&
            changed.copy(masks=c.masks).toString()==c.toString() &&
            after.clips.size==view.clips.size &&
            view.clips.filter{it.id!=c.id}.all{old->after.clip(old.id)?.toString()==old.toString()} &&
            after.tracks.toString()==view.tracks.toString()
    }
}
