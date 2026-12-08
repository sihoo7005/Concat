package app.concat.editor.ui.editor

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.concat.editor.api.ClipKind
import app.concat.editor.api.ProjectView
import app.concat.editor.ui.components.ChoiceChip
import app.concat.editor.ui.components.ToolPanel
import app.concat.editor.ui.theme.ConcatColors
import org.json.JSONArray
import org.json.JSONObject

@Composable
internal fun TrackPanel(view: ProjectView, selectedId: String?, position: Double, apply: (JSONObject)->Unit, close: ()->Unit, importNew:(String,Double,Boolean)->Unit) {
    val selected=view.clip(selectedId)
    var trackId by remember { mutableStateOf(selected?.trackId ?: view.tracks.firstOrNull()?.id.orEmpty()) }
    val track=view.tracks.firstOrNull{it.id==trackId} ?: view.tracks.firstOrNull()
    var directMenu by remember { mutableStateOf(false) }
    var targetId by remember { mutableStateOf("") }
    val target=view.tracks.firstOrNull{it.id==targetId && it.id!=track?.id}
    var mediaId by remember { mutableStateOf("") }
    val media=view.media.filter{it.kind.equals("video",true)&&it.duration!=null}
    fun command(action:String)=JSONObject().put("action",action)
    fun fromTrack(action:String)=command(action).put("trackId",track?.id)
    ToolPanel("Tracks",onClose=close,onConfirm=close) {
        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
            OutlinedButton(onClick={apply(command("add"))}) {Text("Add top")}
            OutlinedButton(onClick={apply(command("add").put("bottom",true))}) {Text("Add bottom")}
            OutlinedButton(onClick={apply(command("cleanup"))},enabled=view.tracks.size>1&&view.tracks.any{t->view.clips.none{it.trackId==t.id}}) {Text("Clean empty")}
        }
        Text("Track (bottom to top)",color=ConcatColors.fg)
        Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
            view.tracks.forEachIndexed { i,t ->
                val count=view.clips.count{it.trackId==t.id}
                ChoiceChip("${i+1}: ${trackLabel(view,t)} ($count)",selected=t.id==track?.id,onClick={trackId=t.id;directMenu=true})
            }
        }
        if(track!=null) {
            if(directMenu) TrackHeaderMenu(view,track,position,apply,{directMenu=false}){audio->importNew(track.id,position,audio)}
            Text("${track.id} • ${if(track.captions!=null)"Captions" else "Media"}",color=ConcatColors.fg)
            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                OutlinedButton(onClick={apply(fromTrack("visible").put("value",!track.visible))}) {Text(if(track.visible)"Hide" else "Show")}
                OutlinedButton(onClick={apply(fromTrack("muted").put("value",!track.muted))}) {Text(if(track.muted)"Unmute" else "Mute")}
                OutlinedButton(onClick={apply(fromTrack("removeEmpty"))},enabled=view.tracks.size>1&&view.clips.none{it.trackId==track.id}) {Text("Remove empty")}
            }
            Text("Destination track",color=ConcatColors.fg)
            Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                view.tracks.filter{it.id!=track.id}.forEach { t ->
                    ChoiceChip(t.id,selected=t.id==target?.id,onClick={targetId=t.id})
                }
            }
            OutlinedButton(enabled=target!=null,onClick={apply(fromTrack("merge").put("targetTrackId",target?.id))}) {Text("Merge into destination")}
            if(selected!=null) {
                Text("Selected clip: ${selected.id}",color=ConcatColors.fg)
                Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                    OutlinedButton(enabled=target!=null,onClick={apply(command("move").put("clipIds",JSONArray().put(selected.id)).put("targetTrackId",target?.id))}) {Text("Move clip")}
                    OutlinedButton(onClick={apply(command("splitTrack").put("clipIds",JSONArray().put(selected.id)))}) {Text("New track")}
                    OutlinedButton(enabled=selected.kind==ClipKind.Video,onClick={apply(command("duplicate").put("clipIds",JSONArray().put(selected.id)))}) {Text("Duplicate")}
                }
            }
            if(track.captions==null && media.isNotEmpty()) {
                Text("Insert existing video at ${"%.2f".format(position)}s",color=ConcatColors.fg)
                Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                    media.take(100).forEach { m -> ChoiceChip(m.name,selected=m.id==mediaId,onClick={mediaId=m.id}) }
                }
                OutlinedButton(enabled=media.any{it.id==mediaId},onClick={apply(fromTrack("insertMedia").put("mediaId",mediaId).put("start",position))}) {Text(if(view.rippleMode)"Insert and shift group" else "Insert without shifting")}
                Text(if(view.rippleMode)"Only the current ripple group shifts. Split crossing titles manually." else "Insertion must fit the destination track.",color=ConcatColors.fg)
            }
        }
    }
}
