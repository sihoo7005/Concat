package app.concat.editor.ui.editor

import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.*
import app.concat.editor.api.Clip
import app.concat.editor.readViewport
import app.concat.editor.readRoundness
import app.concat.editor.readBorder
import app.concat.editor.validStyleColour
import app.concat.editor.ui.components.PanelLabel
import app.concat.editor.ui.components.ChoiceChip
import app.concat.editor.ui.components.ToolPanel
import app.concat.editor.ui.components.ValueSlider
import org.json.JSONObject

@Composable
fun ViewportPanel(clip:Clip,onApply:(JSONObject)->Unit,onClose:()->Unit) {
    val rect=readViewport(clip)
    var enabled by remember(clip.id){mutableStateOf(rect!=null)}
    var l by remember(clip.id){mutableFloatStateOf(rect?.optDouble("left",0.0)?.toFloat()?:0f)}
    var t by remember(clip.id){mutableFloatStateOf(rect?.optDouble("top",0.25)?.toFloat()?:0.25f)}
    var r by remember(clip.id){mutableFloatStateOf(rect?.optDouble("right",1.0)?.toFloat()?:1f)}
    var b by remember(clip.id){mutableFloatStateOf(rect?.optDouble("bottom",0.75)?.toFloat()?:0.75f)}
    var roundness by remember(clip.id){mutableFloatStateOf(readRoundness(clip).toFloat())}
    val border=readBorder(clip)
    var borderWidth by remember(clip.id){mutableFloatStateOf(border?.optDouble("width",0.0)?.toFloat()?:0f)}
    var borderColor by remember(clip.id){mutableStateOf(border?.optString("color","#ffffffff")?:"#ffffffff")}
    val colorValid=borderWidth==0f || validStyleColour(borderColor)
    fun settings()=JSONObject().put("viewport",if(enabled)JSONObject().put("left",l.toDouble()).put("top",t.toDouble()).put("right",r.toDouble()).put("bottom",b.toDouble())else JSONObject.NULL)
        .put("roundness",roundness.toDouble()).put("border",if(borderWidth==0f)JSONObject.NULL else JSONObject().put("color",borderColor).put("width",borderWidth.toDouble()))
    fun pct(v:Float)="%.0f%%".format(v*100)
    ToolPanel("Fixed viewport",onClose=onClose,onConfirm=if(colorValid){{onApply(settings())}}else null,actions={
        Row {
            ChoiceChip(if(enabled)"On" else "Off",enabled,onClick={enabled=!enabled})
            ChoiceChip("Middle 50%",false,onClick={enabled=true;l=0f;t=0.25f;r=1f;b=0.75f})
        }
    }){
        if(enabled){
            ValueSlider("Left",l,0f..(r-0.05f).coerceAtLeast(0f),::pct,onChange={l=it})
            ValueSlider("Top",t,0f..(b-0.05f).coerceAtLeast(0f),::pct,onChange={t=it})
            ValueSlider("Right",r,(l+0.05f).coerceAtMost(1f)..1f,::pct,onChange={r=it})
            ValueSlider("Bottom",b,(t+0.05f).coerceAtMost(1f)..1f,::pct,onChange={b=it})
        }
        ValueSlider("Round picture corners",roundness,0f..1f,::pct,onChange={roundness=it})
        ValueSlider("Inside border",borderWidth,0f..0.15f,::pct,onChange={borderWidth=it})
        if(borderWidth>0f) {
            StyleField("Border #RRGGBBAA",borderColor){borderColor=it}
            if(!colorValid)PanelLabel("Use #RRGGBB or #RRGGBBAA")
        }
    }
}
