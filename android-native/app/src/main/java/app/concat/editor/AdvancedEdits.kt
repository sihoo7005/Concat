package app.concat.editor

import app.concat.editor.api.*
import app.concat.editor.ui.editor.clipWave
import app.concat.editor.ui.editor.freshWave
import app.concat.editor.ui.editor.waveChain
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs

private fun validKeys(args:JSONObject,allowed:Set<String>){
    require(args.keys().asSequence().all{it in allowed}){"Unknown edit field"}
}
private fun openClip(view:ProjectView,args:JSONObject):Clip{
    val clip=view.clip(args.getString("clipId"))?:error("Unknown clip")
    require(view.tracks.none{it.id==clip.trackId&&it.locked}){"Track is locked"}
    return clip
}
private fun number(args:JSONObject,key:String,range:ClosedFloatingPointRange<Double>):Double{
    val n=args.getDouble(key);require(n.isFinite()&&n in range){"Invalid "+key};return n
}
internal fun keyframeCommand(view:ProjectView,args:JSONObject):JSONObject{
    validKeys(args,setOf("revision","action","clipId","property","at","to","value","ease"))
    val clip=openClip(view,args)
    val property=args.getString("property")
    val base=clip.keyProperties()[property]?:error("Unsupported key property")
    val at=number(args,"at",0.0..1.0)
    // Fraction -> native tick rounding: use the exact previously returned coordinate.
    val tolerance=0.51/(705600000.0*clip.duration.coerceAtLeast(1e-9))
    val keys=clip.keyValues[property].orEmpty()
    val old=keys.minByOrNull{abs(it.at-at)}?.takeIf{abs(it.at-at)<=tolerance}
    val action=args.getString("action")
    fun easing(default:List<Double>):JSONArray {
        if(!args.has("ease"))return JSONArray(default)
        val e=args.getJSONArray("ease");require(e.length()==4)
        for(i in 0..3){require(e.getDouble(i).isFinite()&&e.getDouble(i) in 0.0..1.0)}
        return e
    }
    fun set(pos:Double,value:Double,ease:JSONArray)=Commands.setClipKey(clip.id,property,pos,value).put("ease",ease)
    return when(action){
        "set"->{
            val range=when(property){"scale"->.05..8.0;"stretchX","stretchY"->.1..10.0;"offsetX","offsetY"->-3.0..3.0;"opacity"->0.0..1.0;"volume"->0.0..4.0;else->-36000.0..36000.0}
            val value=if(args.has("value"))number(args,"value",range)else old?.value?:clip.evaluated(property,at,base)
            set(old?.at?:at,value,easing(old?.ease?:listOf(0.0,0.0,1.0,1.0)))
        }
        "delete"->{require(old!=null){"No key at that time"};Commands.clearClipKey(clip.id,property,old.at)}
        "move"->{
            require(old!=null){"No key at that time"}
            val to=number(args,"to",0.0..1.0)
            require(keys.none{it!==old&&abs(it.at-to)<=tolerance}){"Destination already has a key"}
            if(abs(to-old.at)<=tolerance)set(old.at,old.value,JSONArray(old.ease))
            else Commands.batch(listOf(Commands.clearClipKey(clip.id,property,old.at),set(to,old.value,JSONArray(old.ease))))
        }
        else->error("Use set, move or delete")
    }
}
internal fun waveCommand(view:ProjectView,args:JSONObject):JSONObject{
    validKeys(args,setOf("revision","clipId","enabled","amplitude","wavelength","period","phase","direction","edge"))
    val clip=openClip(view,args)
    require(clip.placeable){"Wave requires picture or text"}
    val wave=JSONObject((clipWave(clip)?:freshWave(clip.kind==ClipKind.Text).put("enabled",false)).toString())
    if(args.has("enabled"))wave.put("enabled",args.getBoolean("enabled"))
    val params=JSONObject(wave.optJSONObject("params")?.toString()?:"{}")
    for((k,r) in mapOf("amplitude" to 0.0..15.0,"wavelength" to 5.0..200.0,"period" to .05..10.0,"phase" to 0.0..360.0)){
        if(args.has(k))params.put(k,number(args,k,r))
    }
    for(k in listOf("direction","edge"))if(args.has(k)){
        val v=args.getDouble(k);require(v==0.0||v==1.0);params.put(k,v.toInt())
    }
    wave.put("params",params)
    return Commands.updateClip(clip.id,JSONObject().put("videoEffects",JSONArray(waveChain(clip,wave))))
}
internal fun rippleCommand(view:ProjectView,args:JSONObject):JSONObject{
    validKeys(args,setOf("revision","action","trackId","clipId","name","from","to","on","start","speed","edge","delta"))
    return when(args.getString("action")){
        "mode"->Commands.setRippleMode(view.timelineId,args.getBoolean("on"))
        "group"->{val id=args.getString("trackId");require(view.tracks.any{it.id==id&&!it.locked});Commands.setRippleGroup(id,args.getString("name"))}
        "renameGroup"->Commands.renameRippleGroup(view.timelineId,args.getString("from"),args.getString("to"))
        "move"->{val c=openClip(view,args);Commands.groupRippleMove(c.id,args.getString("trackId"),number(args,"start",0.0..86400.0))}
        "speed"->{val c=openClip(view,args);require(c.kind.hasSound);Commands.groupRippleSpeed(c.id,number(args,"speed",0.1..10.0))}
        "delete"->{val c=openClip(view,args);Commands.groupRippleDelete(c.id)}
        "trim"->{val c=openClip(view,args);val edge=args.getString("edge");require(edge in setOf("start","end"));Commands.groupRippleTrim(c.id,edge,number(args,"delta",-86400.0..86400.0))}
        else->error("Unsupported group ripple action")
    }
}
