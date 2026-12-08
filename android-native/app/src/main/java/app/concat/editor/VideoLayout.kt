package app.concat.editor

import app.concat.editor.api.*
import org.json.JSONObject
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlin.math.abs

internal fun layoutCrop(raw:JSONObject):JSONObject {
    val sides=listOf("left","top","right","bottom")
    require(raw.keys().asSequence().all{it in sides} && sides.all{raw.has(it)}){"Supply all four crop edges"}
    val crop=JSONObject()
    for(side in sides) {
        val v=raw.getDouble(side)
        require(v.isFinite() && v in 0.0..0.9){"Invalid crop edge"}
        crop.put(side,v)
    }
    require(crop.getDouble("left")+crop.getDouble("right")<=0.900001 &&
        crop.getDouble("top")+crop.getDouble("bottom")<=0.900001){"Leave at least 10% of each source dimension"}
    return crop
}
internal fun layoutNumber(o:JSONObject,k:String,default:Double,lo:Double,hi:Double):Double {
    val n=if(o.has(k))o.getDouble(k) else default
    require(n.isFinite() && n in lo..hi){"Invalid $k"}
    return n
}

/** Existing engine has no atomic clone-at-time command. Two verified history steps.
 * On failure undo only steps this operation actually committed.
 * No source media copy, no caption/other clip changes.
 */
internal suspend fun createOverlay(api:ConcatApi,path:String,before:ProjectView,op:JSONObject):ProjectView = withContext(NonCancellable) {
    val c=before.clip(op.getString("clipId"))?:error("Unknown source clip")
    require(c.kind==ClipKind.Video && c.duration>0.04 && c.speed>0)
    require(before.tracks.any{it.id==c.trackId && it.visible && it.captions==null})
    // Copying nested effects creates new IDs. Until the native command supports
    // independent copies in one transaction, refuse complex animated sources.
    require(c.keys.isEmpty() && c.masks.all(::isLayoutMask) && c.videoEffects.isEmpty() && c.filters.isEmpty() && c.motion==null){"Choose a video without effects, masks or animation"}
    val crop=if(op.has("crop")) { if(op.isNull("crop"))null else layoutCrop(op.getJSONObject("crop")) } else c.crop
    val scale=layoutNumber(op,"scale",0.3,0.1,8.0)
    val x=layoutNumber(op,"offsetX",0.30,-2.0,2.0)
    val y=layoutNumber(op,"offsetY",0.10,-2.0,2.0)
    var steps=0
    val ids=before.clips.map{it.id}.toSet()
    fun near(a:Double,b:Double)=abs(a-b)<0.000002
    fun sameOriginals(v:ProjectView)=before.clips.all{old->v.clip(old.id)?.toString()==old.toString()}
    try {
        val copied=api.apply(path,Commands.duplicateClips(listOf(c.id)))
        steps++
        val duplicate=copied.clips.filter{it.id !in ids}.singleOrNull()?:error("Expected one copied clip")
        require(copied.tracks.toString()==before.tracks.toString() && sameOriginals(copied))
        require(duplicate.kind==c.kind && duplicate.mediaId==c.mediaId && near(duplicate.sourceStart,c.sourceStart) &&
            near(duplicate.duration,c.duration) && near(duplicate.speed,c.speed)){"Copy did not preserve source timing"}
        val maskOp=JSONObject(op.toString()).put("crop",crop?:JSONObject.NULL)
        val masks=layoutMasks(copied,duplicate,maskOp,crop)
        val patch=JSONObject().put("muted",true).put("volume",0.0).put("crop",crop?:JSONObject.NULL)
            .put("masks",org.json.JSONArray(masks))
        val after=api.apply(path,Commands.batch(listOf(
            Commands.moveClipsToNewTrack(listOf(duplicate.id to c.start),false),
            Commands.updateClip(duplicate.id,patch),
            Commands.setClipTransform(duplicate.id,scale,x,y,0.0)
        )))
        steps++
        val lane=after.tracks.lastOrNull()?:error("Missing overlay track")
        val overlay=after.clip(duplicate.id)?:error("Missing overlay")
        require(after.clips.size==before.clips.size+1 && sameOriginals(after) &&
            after.tracks.dropLast(1).toString()==before.tracks.toString() &&
            lane.id !in before.tracks.map{it.id} && lane.visible && lane.captions==null &&
            overlay.trackId==lane.id && overlay.kind==c.kind && overlay.mediaId==c.mediaId &&
            near(overlay.start,c.start) && near(overlay.sourceStart,c.sourceStart) && near(overlay.duration,c.duration) &&
            near(overlay.speed,c.speed) && overlay.muted && near(overlay.volume,0.0) &&
            styleEquals(overlay.crop,crop) && maskMatches(overlay.masks,masks) && near(overlay.scale,scale) && near(overlay.offsetX,x) && near(overlay.offsetY,y) && near(overlay.rotation,0.0)){"Overlay verification failed"}
        after.copy(createdId=overlay.id)
    } catch(e:Exception) {
        repeat(steps){api.undo(path)}
        val restored=api.get(path)
        require(restored.clips.toString()==before.clips.toString() && restored.tracks.toString()==before.tracks.toString()){"Overlay failed and rollback could not be verified"}
        throw e
    }
}
