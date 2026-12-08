package app.concat.editor.ui.components

import kotlin.math.roundToInt

/** Piecewise linear rail, snapped in value space, with a separate numeric range. */
data class RailStop(val end:Float,val step:Float,val fraction:Float)
class SliderRail(val start:Float,val stops:List<RailStop>) {
    init {
        require(stops.isNotEmpty() && stops.last().fraction==1f)
        require(stops.first().end>start && stops.first().fraction>0f)
        require(stops.all{it.step>0f} && stops.zipWithNext().all{(a,b)->b.end>a.end && b.fraction>a.fraction})
    }
    val range get()=start..stops.last().end
    fun value(position:Float):Float {
        val p=position.coerceIn(0f,1f)
        var lo=start; var left=0f
        for(s in stops) {
            if(p<=s.fraction) {
                val raw=lo+(s.end-lo)*(p-left)/(s.fraction-left)
                return (lo+((raw-lo)/s.step).roundToInt()*s.step).coerceIn(lo,s.end)
            }
            lo=s.end;left=s.fraction
        }
        return stops.last().end
    }
    fun position(value:Float):Float {
        val v=value.coerceIn(range)
        var lo=start;var left=0f
        for(s in stops) {
            if(v<=s.end)return left+(s.fraction-left)*(v-lo)/(s.end-lo)
            lo=s.end;left=s.fraction
        }
        return 1f
    }
}

fun timeRail(loop:Boolean)=SliderRail(if(loop)0.05f else 0.01f,listOf(
    RailStop(.2f,.01f,.4f),RailStop(.5f,.02f,.6f),RailStop(1f,.05f,.75f),
    RailStop(2f,.1f,.9f),RailStop(5f,.2f,1f)))
fun waveRail(key:String):SliderRail?=when(key) {
    "amplitude" -> SliderRail(0f,listOf(RailStop(.5f,.01f,.5f),RailStop(1f,.05f,.75f),RailStop(3f,.1f,1f)))
    "wavelength" -> SliderRail(5f,listOf(RailStop(15f,.1f,.5f),RailStop(25f,.5f,.8f),RailStop(50f,1f,1f)))
    "period" -> SliderRail(.05f,listOf(RailStop(.5f,.01f,.5f),RailStop(1f,.02f,.7f),RailStop(2f,.1f,.9f),RailStop(5f,.2f,1f)))
    else -> null
}
