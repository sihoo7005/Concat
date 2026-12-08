package app.concat.editor.ui.editor

import androidx.compose.runtime.Composable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Arrangement
import app.concat.editor.api.Clip
import app.concat.editor.api.AppliedEffect
import app.concat.editor.ui.components.ChoiceChip
import app.concat.editor.ui.components.PanelLabel
import app.concat.editor.ui.components.ValueSlider
import app.concat.editor.ui.components.waveRail
import app.concat.editor.ui.theme.Spacing
import org.json.JSONObject

internal const val WAVE_ID="concat.wave"
internal fun clipWave(clip:Clip?):JSONObject?=clip?.videoEffects?.firstOrNull{it.id==WAVE_ID}?.raw
internal fun freshWave(text:Boolean)=AppliedEffect.fresh(WAVE_ID).put("params",JSONObject()
    .put("amplitude",.4).put("wavelength",10.0).put("period",.35)
    .put("direction",0).put("phase",0).put("edge",if(text)1 else 0))
internal fun waveChain(clip:Clip?,wave:JSONObject):List<JSONObject> {
    val chain=clip?.videoEffects?.map{it.raw}?.toMutableList()?:mutableListOf()
    val i=chain.indexOfFirst{it.optString("id")==WAVE_ID}
    if(i<0)chain.add(wave) else chain[i]=wave
    return chain
}
@Composable
internal fun WaveControls(wave:JSONObject?,text:Boolean,onChange:(JSONObject,Boolean)->Unit) {
    val current=wave?:freshWave(text).put("enabled",false)
    val enabled=current.optBoolean("enabled",true)
    val params=current.optJSONObject("params")?:JSONObject()
    fun update(key:String,value:Double,commit:Boolean) {
        val next=JSONObject(current.toString())
        next.put("params",JSONObject(params.toString()).put(key,value))
        onChange(next,commit)
    }
    PanelLabel("Wave")
    Row(horizontalArrangement=Arrangement.spacedBy(Spacing.xs)){
        ChoiceChip("Off",!enabled,{onChange(JSONObject(current.toString()).put("enabled",false),true)})
        ChoiceChip("On",enabled,{onChange(JSONObject(current.toString()).put("enabled",true),true)})
    }
    if(!enabled)return
    fun value(key:String,default:Double)=params.optDouble(key,default)
    ChoiceChips(listOf(0,1),value("direction",0.0).toInt(),{if(it==0)"Vertical" else "Horizontal"}){update("direction",it.toDouble(),true)}
    for((key,label,default,limit,unit) in listOf(
        WaveKnob("amplitude","Amplitude",.4,0f..15f,"%"),
        WaveKnob("wavelength","Wavelength",10.0,5f..200f,"%"),
        WaveKnob("period","Period",.35,.05f..10f,"s"),
        WaveKnob("phase","Phase",0.0,0f..360f,"°")
    )){
        val rail=waveRail(key)
        // Keep the last event synchronously: Compose may not have recomposed on release.
        val local=androidx.compose.runtime.remember(current.optString("id"),key){androidx.compose.runtime.mutableStateOf(current)}
        androidx.compose.runtime.LaunchedEffect(current.toString()){local.value=current}
        ValueSlider(label,value(key,default).toFloat(),rail?.range?:limit,
            {"%.2f%s".format(it,unit)},onChange={v->
                val next=JSONObject(local.value.toString())
                next.put("params",JSONObject(next.optJSONObject("params")?.toString()?:"{}").put(key,v.toDouble()))
                local.value=next
                onChange(next,false)
            },rail=rail,numericRange=limit,dragSnap={v->if(key=="phase")kotlin.math.round(v) else v},onDone={onChange(local.value,true)})
    }
    ChoiceChips(listOf(0,1),value("edge",if(text)1.0 else 0.0).toInt(),{if(it==0)"Mirror" else "Transparent"}){update("edge",it.toDouble(),true)}
}
private data class WaveKnob(val key:String,val label:String,val default:Double,val limit:ClosedFloatingPointRange<Float>,val unit:String)
