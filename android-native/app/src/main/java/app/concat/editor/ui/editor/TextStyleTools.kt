package app.concat.editor.ui.editor

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.clickable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import app.concat.editor.ui.theme.ConcatColors
import app.concat.editor.ui.theme.ConcatType
import app.concat.editor.ui.components.PanelLabel
import androidx.compose.ui.unit.dp
import app.concat.editor.api.Clip
import app.concat.editor.styleEquals
import app.concat.editor.validStyleColour
import app.concat.editor.ui.components.ValueSlider
import app.concat.editor.ui.components.ChoiceChip
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

internal data class TextStyleClipboard(val style:JSONObject,val scale:Double,val x:Double,val y:Double,val motion:JSONObject?)

/** Preserve properties outside and inside the chosen range; merge adjacent equal styles. */
internal fun editTextRuns(runs:JSONArray,start:Int,end:Int,patch:JSONObject?):JSONArray {
    val old=(0 until runs.length()).map { runs.getJSONObject(it) }
    val boundaries=(listOf(start,end)+old.flatMap { listOf(it.getInt("start"),it.getInt("end")) }).distinct().sorted()
    val result=mutableListOf<JSONObject>()
    for((a,b) in boundaries.zipWithNext()) {
        if(a>=b) continue
        val prior=old.firstOrNull{it.getInt("start")<=a && it.getInt("end")>=b}
        val r=JSONObject(prior?.toString()?:"{}").apply{remove("start");remove("end")}
        if(a>=start && b<=end) {
            if(patch==null) continue
            for(k in patch.keys()) r.put(k,patch.get(k))
        }
        if(r.length()==0)continue
        val prev=result.lastOrNull()
        val props=prev?.let{JSONObject(it.toString()).apply{remove("start");remove("end")}}
        if(prev!=null && prev.getInt("end")==a && styleEquals(props,r)) prev.put("end",b)
        else result.add(r.put("start",a).put("end",b))
    }
    return JSONArray().apply{result.forEach{put(it)}}
}

@Composable internal fun RgbaField(label:String,value:String,onChange:(String)->Unit,allowEmpty:Boolean=false) {
    StyleField("$label (#RRGGBB or #RRGGBBAA)",value,onChange)
    val valid=validStyleColour(value)
    if(valid) {
        val a=if(value.length==9)value.takeLast(2).toInt(16) else 255
        ValueSlider("Alpha",a.toFloat(),0f..255f,{"%d%%".format((it/255*100).toInt())},onChange={
            onChange(value.take(7)+String.format(Locale.ROOT,"%02x",it.toInt().coerceIn(0,255)))
        })
    }
    if(allowEmpty) ChoiceChip("No background",value.isEmpty(),{onChange("")})
}

@Composable internal fun NumberStyleField(label:String,value:Float,min:Float,max:Float,onChange:(Float)->Unit) {
    var raw by remember { mutableStateOf(String.format(Locale.ROOT,"%.3f",value)) }
    var focused by remember { mutableStateOf(false) }
    LaunchedEffect(value,focused) {
        if(!focused) raw=String.format(Locale.ROOT,"%.3f",value)
    }
    PanelLabel("$label ($min to $max)")
    BasicTextField(value=raw,onValueChange={s->
        raw=s
        s.toFloatOrNull()?.takeIf{it.isFinite()&&it in min..max}?.let(onChange)
    },singleLine=true,keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Decimal),
        textStyle=ConcatType.title.copy(color=ConcatColors.fg),cursorBrush=SolidColor(ConcatColors.accent),
        modifier=Modifier.fillMaxWidth().onFocusChanged{focused=it.isFocused}
            .background(ConcatColors.launchField,RoundedCornerShape(8.dp)).padding(10.dp))
}

@Composable internal fun FontChoiceDialog(fonts:List<String>,imported:List<String>,current:String,onClose:()->Unit,onChoose:(String)->Unit) {
    var query by remember { mutableStateOf("") }
    val shown=fonts.filter{it.contains(query,true)}.sortedWith(compareByDescending<String>{it.contains("Korean",true)||it.contains("CJK KR",true)||it.contains("Hangul",true)}.thenBy{it.lowercase()})
    AlertDialog(onDismissRequest=onClose,title={Text("Font family")},text={
        Column(Modifier.heightIn(max=400.dp)) {
            OutlinedTextField(query,{query=it},label={Text("Search fonts")},singleLine=true)
            LazyColumn(Modifier.weight(1f,fill=false)) {
                val user=shown.filter { it in imported }
                val built=shown.filter { it !in imported }
                if(user.isNotEmpty()) item { Text("Imported fonts") }
                items(user,key={it}) { font -> TextButton(onClick={onChoose(font)},modifier=Modifier.fillMaxWidth()){Text((if(font==current)"✓ " else "")+font)} }
                if(built.isNotEmpty()) item { Text("Built-in and project fonts") }
                items(built,key={it}) { font -> TextButton(onClick={onChoose(font)},modifier=Modifier.fillMaxWidth()){Text((if(font==current)"✓ " else "")+font)} }
            }
        }
    },confirmButton={TextButton(onClick=onClose){Text("Close")}})
}

@Composable internal fun CaptionTargetsDialog(captions:List<Clip>,selected:Set<String>,onClose:()->Unit,onApply:(Set<String>)->Unit) {
    var ids by remember { mutableStateOf(selected.intersect(captions.map{it.id}.toSet())) }
    AlertDialog(onDismissRequest=onClose,title={Text("Apply style to captions")},text={
        Column(Modifier.heightIn(max=420.dp)) {
            Row(verticalAlignment=Alignment.CenterVertically) {
                Checkbox(checked=ids.size==captions.size,onCheckedChange={ids=if(it) captions.map{c->c.id}.toSet() else emptySet()})
                Text("Select all (${ids.size}/${captions.size})")
            }
            LazyColumn(Modifier.weight(1f,fill=false)) {
                items(captions.sortedBy{it.start},key={it.id}) { c -> Row(Modifier.fillMaxWidth().clickable{ids=if(c.id in ids) ids-c.id else ids+c.id},verticalAlignment=Alignment.CenterVertically) {
                    Checkbox(checked=c.id in ids,onCheckedChange={ids=if(it)ids+c.id else ids-c.id})
                    Text("%.2fs  %s".format(c.start,c.text?.optString("content")?:c.name),maxLines=2)
                } }
            }
        }
    },confirmButton={TextButton(onClick={onApply(ids)}){Text("Select (${ids.size})")}},dismissButton={TextButton(onClick=onClose){Text("Cancel")}})
}

/** Preserve unchanged prefix/suffix styles across a contiguous text edit.
 * New characters inherit the base style, not unrelated character overrides. */
internal fun remapTextRuns(oldText:String,newText:String,runs:JSONArray):JSONArray {
    if(oldText==newText) return runs
    val old=oldText.codePoints().toArray()
    val new=newText.codePoints().toArray()
    var prefix=0
    while(prefix<minOf(old.size,new.size)&&old[prefix]==new[prefix]) prefix++
    var suffix=0
    while(suffix<minOf(old.size,new.size)-prefix && old[old.lastIndex-suffix]==new[new.lastIndex-suffix]) suffix++
    val result=JSONArray()
    val shift=new.size-old.size
    fun add(r:JSONObject,a:Int,b:Int,delta:Int) {
        if(a<b) result.put(JSONObject(r.toString()).put("start",a+delta).put("end",b+delta))
    }
    for(i in 0 until runs.length()) {
        val r=runs.getJSONObject(i)
        val a=r.getInt("start"); val b=r.getInt("end")
        add(r,a,minOf(b,prefix),0)
        add(r,maxOf(a,old.size-suffix),b,shift)
    }
    return result
}
