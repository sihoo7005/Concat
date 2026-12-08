package app.concat.editor.ui.editor

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.concat.editor.api.Clip
import app.concat.editor.ui.components.ValueSlider
import kotlin.math.abs

@Composable
internal fun KeyframeDetailDialog(clip:Clip,position:Double,fps:Double,close:()->Unit,
    applyEase:(String?,List<Double>)->Unit,applyValue:(String,Double)->Unit,editKey:(String,String,Double?)->Unit,navigate:(Double)->Unit) {
    val at=clip.atFraction(position)
    val tolerance=0.5/(fps*clip.duration.coerceAtLeast(1e-6))
    val props=clip.keyProperties()
    val current=clip.keyValues.mapNotNull{(p,keys)->keys.minByOrNull{abs(it.at-at)}?.takeIf{abs(it.at-at)<=tolerance}?.let{p to it}}.toMap()
    val labels=mapOf("scale" to "Scale","offsetX" to "Position X","offsetY" to "Position Y","rotation" to "Rotation","stretchX" to "Stretch X","stretchY" to "Stretch Y","opacity" to "Opacity","volume" to "Volume")
    var prop by remember{mutableStateOf(props.keys.firstOrNull()?:"scale")}
    val times=clip.keyValues.values.flatten().map{clip.start+it.at*clip.duration}.distinct().sorted()
    val before=times.lastOrNull{it<position-0.5/fps}
    val after=times.firstOrNull{it>position+0.5/fps}
    var target by remember(prop,position){mutableStateOf("%.6f".format(java.util.Locale.US,position))}
    val to=target.toDoubleOrNull()?.takeIf{it.isFinite()&&it in clip.start..clip.end}
    var all by remember{mutableStateOf(true)}
    val sampled=clip.evaluated(prop,at,props[prop]?:1.0)
    var value by remember(prop,position){mutableFloatStateOf(sampled.toFloat())}
    val selectedKeys=if(all)current.values.toList() else listOfNotNull(current[prop])
    val initial=selectedKeys.firstOrNull()?.ease?:listOf(0.0,0.0,1.0,1.0)
    var raw by remember(prop,all,position){mutableStateOf(initial.joinToString(", "))}
    val parsed=raw.split(",").map{it.trim().toDoubleOrNull()}
    val ease=parsed.filterNotNull().takeIf{it.size==4&&parsed.size==4&&it.all{v->v.isFinite()&&v in 0.0..1.0}}
    val range=when(prop){"scale"->0.05f..8f;"stretchX","stretchY"->0.1f..10f;"offsetX","offsetY"->-3f..3f;"rotation"->-180f..180f;"opacity"->0f..1f;else->0f..2f}
    AlertDialog(onDismissRequest=close,title={Text("Keyframe details")},text={
        Column(Modifier.heightIn(max=480.dp).verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(6.dp)){
            Text("Property at %.3fs".format(position))
            Row{TextButton(enabled=before!=null,onClick={before?.let(navigate)}){Text("Previous key")}
                TextButton(enabled=after!=null,onClick={after?.let(navigate)}){Text("Next key")}}
            props.keys.chunked(2).forEach{row->Row{row.forEach{p->
                TextButton(onClick={prop=p}){Text((if(prop==p)"• " else "")+(labels[p]?:p))}
            }}}
            ValueSlider(labels[prop]?:prop,value,range,{"%.3f".format(it)},onChange={value=it})
            TextButton(onClick={applyValue(prop,value.toDouble())}){Text("Apply value")}
            Row{
                TextButton(enabled=current[prop]==null,onClick={editKey(prop,"set",null)}){Text("Add key")}
                TextButton(enabled=current[prop]!=null,onClick={editKey(prop,"delete",null)}){Text("Delete key")}
            }
            OutlinedTextField(target,{target=it},label={Text("Move to timeline seconds")},singleLine=true,isError=to==null)
            TextButton(enabled=current[prop]!=null&&to!=null,onClick={editKey(prop,"move",to)}){Text("Move key")}
            HorizontalDivider()
            Text("Incoming easing (from previous key)")
            Row{TextButton(onClick={all=true}){Text(if(all)"• All keys here" else "All keys here")}
                TextButton(onClick={all=false}){Text(if(!all)"• Selected property" else "Selected property")}}
            listOf("Linear" to "0, 0, 1, 1","Ease In" to "0.42, 0, 1, 1","Ease Out" to "0, 0, 0.58, 1","Ease In-Out" to "0.42, 0, 0.58, 1").chunked(2).forEach{r->
                Row{r.forEach{(name,v)->TextButton(onClick={raw=v}){Text(name)}}}
            }
            OutlinedTextField(raw,{raw=it},label={Text("Bezier x1, y1, x2, y2")},singleLine=true,isError=ease==null)
            if(selectedKeys.isEmpty())Text("Add a keyframe here before setting easing.")
        }
    },confirmButton={TextButton(enabled=ease!=null&&selectedKeys.isNotEmpty(),onClick={ease?.let{applyEase(if(all)null else prop,it)}}){Text("Apply easing")}},
        dismissButton={TextButton(onClick=close){Text("Close")}})
}
