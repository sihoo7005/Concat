package app.concat.editor.ui.editor

import android.content.Context
import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import app.concat.editor.api.Clip
import app.concat.editor.validStyleColour
import app.concat.editor.ui.components.PanelLabel
import app.concat.editor.ui.components.ChoiceChip
import app.concat.editor.ui.components.ToolPanel
import app.concat.editor.ui.components.ValueSlider
import org.json.JSONObject

/** A manual crop and placement, with optional fixed viewport and saved presets. */
@Composable
fun VideoOverlayPanel(clip:Clip,onApply:(JSONObject)->Unit,onClose:()->Unit) {
    val context=LocalContext.current
    val prefs=remember{context.getSharedPreferences("concat_pip",Context.MODE_PRIVATE)}
    val saved=remember(clip.id){runCatching{JSONObject(prefs.getString("preset","{}")?:"{}")}.getOrDefault(JSONObject())}
    val crop=saved.optJSONObject("crop")
    var l by remember(clip.id){mutableFloatStateOf(crop?.optDouble("left",0.0)?.toFloat()?:0f)}
    var t by remember(clip.id){mutableFloatStateOf(crop?.optDouble("top",0.0)?.toFloat()?:0f)}
    var r by remember(clip.id){mutableFloatStateOf(crop?.optDouble("right",0.0)?.toFloat()?:0f)}
    var b by remember(clip.id){mutableFloatStateOf(crop?.optDouble("bottom",0.0)?.toFloat()?:0f)}
    var scale by remember(clip.id){mutableFloatStateOf(saved.optDouble("scale",0.3).toFloat())}
    var x by remember(clip.id){mutableFloatStateOf(saved.optDouble("offsetX",0.30).toFloat())}
    var y by remember(clip.id){mutableFloatStateOf(saved.optDouble("offsetY",0.10).toFloat())}
    var roundness by remember(clip.id){mutableFloatStateOf(saved.optDouble("roundness",0.0).toFloat())}
    val border=saved.optJSONObject("border")
    var borderWidth by remember(clip.id){mutableFloatStateOf(border?.optDouble("width",0.0)?.toFloat()?:0f)}
    var borderColor by remember(clip.id){mutableStateOf(border?.optString("color","#ffffffff")?:"#ffffffff")}
    val rect=saved.optJSONObject("viewport")
    var fixed by remember(clip.id){mutableStateOf(rect!=null)}
    var vl by remember(clip.id){mutableFloatStateOf(rect?.optDouble("left",0.0)?.toFloat()?:0f)}
    var vt by remember(clip.id){mutableFloatStateOf(rect?.optDouble("top",0.25)?.toFloat()?:0.25f)}
    var vr by remember(clip.id){mutableFloatStateOf(rect?.optDouble("right",1.0)?.toFloat()?:1f)}
    var vb by remember(clip.id){mutableFloatStateOf(rect?.optDouble("bottom",0.75)?.toFloat()?:0.75f)}
    val colorValid=borderWidth==0f || validStyleColour(borderColor)
    fun settings()=JSONObject().put("roundness",roundness.toDouble()).put("scale",scale.toDouble()).put("offsetX",x.toDouble()).put("offsetY",y.toDouble())
        .put("border",if(borderWidth==0f)JSONObject.NULL else JSONObject().put("color",borderColor).put("width",borderWidth.toDouble()))
        .put("viewport",if(fixed)JSONObject().put("left",vl.toDouble()).put("top",vt.toDouble()).put("right",vr.toDouble()).put("bottom",vb.toDouble())else JSONObject.NULL)
        .put("crop",if(l==0f&&t==0f&&r==0f&&b==0f)JSONObject.NULL else JSONObject().put("left",l.toDouble()).put("top",t.toDouble()).put("right",r.toDouble()).put("bottom",b.toDouble()))
    fun percent(v:Float)="%.0f%%".format(v*100)
    fun room(v:Float)=0f..(0.9f-v).coerceAtLeast(0f)
    ToolPanel("PIP / Video overlay",onClose=onClose,onConfirm=if(colorValid){{onApply(settings())}}else null,actions={
        Row {
            ChoiceChip("Save preset",false,onClick={if(colorValid)prefs.edit().putString("preset",settings().toString()).apply()})
            ChoiceChip("Reset",false,onClick={l=0f;t=0f;r=0f;b=0f;scale=0.3f;x=0.3f;y=0.1f;roundness=0f;borderWidth=0f;borderColor="#ffffffff";fixed=false;vl=0f;vt=0.25f;vr=1f;vb=0.75f})
        }
    }) {
        PanelLabel("Placement presets")
        Row {
            ChoiceChip("Top left",false,onClick={fixed=false;scale=0.3f;x=-0.3f;y=-0.3f})
            ChoiceChip("Top right",false,onClick={fixed=false;scale=0.3f;x=0.3f;y=-0.3f})
        }
        Row {
            ChoiceChip("Bottom left",false,onClick={fixed=false;scale=0.3f;x=-0.3f;y=0.3f})
            ChoiceChip("Bottom right",false,onClick={fixed=false;scale=0.3f;x=0.3f;y=0.3f})
        }
        Row {
            ChoiceChip("Game middle",false,onClick={fixed=true;scale=1f;x=0f;y=0f;vl=0f;vt=0.25f;vr=1f;vb=0.75f})
            ChoiceChip("Face bottom",false,onClick={fixed=true;scale=0.35f;x=0f;y=0.3f;vl=0f;vt=0.75f;vr=1f;vb=1f})
        }
        ValueSlider("Crop left",l,room(r),::percent,onChange={l=it})
        ValueSlider("Crop right",r,room(l),::percent,onChange={r=it})
        ValueSlider("Crop top",t,room(b),::percent,onChange={t=it})
        ValueSlider("Crop bottom",b,room(t),::percent,onChange={b=it})
        ValueSlider("Round corners",roundness,0f..1f,::percent,onChange={roundness=it})
        ValueSlider("Inside border",borderWidth,0f..0.15f,::percent,onChange={borderWidth=it})
        if(borderWidth>0f) {
            StyleField("Border #RRGGBBAA",borderColor){borderColor=it}
            if(!colorValid)PanelLabel("Use #RRGGBB or #RRGGBBAA")
        }
        ChoiceChip(if(fixed)"Fixed viewport on" else "Fixed viewport off",fixed,onClick={fixed=!fixed})
        if(fixed){
            ValueSlider("Viewport left",vl,0f..(vr-0.05f).coerceAtLeast(0f),::percent,onChange={vl=it})
            ValueSlider("Viewport right",vr,(vl+0.05f).coerceAtMost(1f)..1f,::percent,onChange={vr=it})
            ValueSlider("Viewport top",vt,0f..(vb-0.05f).coerceAtLeast(0f),::percent,onChange={vt=it})
            ValueSlider("Viewport bottom",vb,(vt+0.05f).coerceAtMost(1f)..1f,::percent,onChange={vb=it})
        }
        ValueSlider("Size",scale,0.1f..2f,::percent,onChange={scale=it})
        ValueSlider("X",x,-0.75f..0.75f,::percent,onChange={x=it})
        ValueSlider("Y",y,-0.75f..0.75f,::percent,onChange={y=it})
    }
}
