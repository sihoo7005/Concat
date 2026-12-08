package app.concat.editor.ui.editor

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.concat.editor.api.ProjectView
import app.concat.editor.api.Track
import org.json.JSONObject

internal fun trackLabel(view:ProjectView,t:Track):String =
    t.name.ifBlank { if(t.captions!=null) "Captions" else view.clips.filter{it.trackId==t.id}.map{it.kind.name}.distinct().singleOrNull() ?: "Track" }+" · "+t.id

@Composable internal fun AddTrackDialog(close:()->Unit,add:(Boolean)->Unit) {
    AlertDialog(onDismissRequest=close,title={Text("Add track")},text={Text("Tracks can contain video, images, audio or text.")},
        confirmButton={TextButton(onClick={add(false)}){Text("Add above")}},
        dismissButton={Row{TextButton(onClick={add(true)}){Text("Add below")};TextButton(onClick=close){Text("Cancel")}}})
}

@Composable internal fun TrackHeaderMenu(view:ProjectView,track:Track,position:Double,apply:(JSONObject)->Unit,close:()->Unit,importNew:(Boolean)->Unit) {
    var page by remember(track.id){mutableStateOf("menu")}
    var name by remember(track.id){mutableStateOf(track.name)}
    var group by remember(track.id){mutableStateOf(track.rippleGroup)}
    val groups=view.tracks.map{it.rippleGroup}.filter{it.isNotBlank()}.distinct().sorted()
    val count=view.clips.count{it.trackId==track.id}
    fun command(action:String)=JSONObject().put("action",action).put("trackId",track.id)
    fun submit(c:JSONObject){apply(c);close()}
    val index=view.tracks.indexOfFirst{it.id==track.id}
    AlertDialog(onDismissRequest=close,title={Text(trackLabel(view,track))},
        text={
            when(page){
                "rename" -> OutlinedTextField(name,{name=it},label={Text("Track name")},singleLine=true)
                "group" -> Column(Modifier.heightIn(max=340.dp).verticalScroll(rememberScrollState())){
                    Text("Tracks with the same group shift together in Ripple mode. Deletion removes the selected time interval on every group track. Split crossing captions manually.")
                    TextButton(onClick={submit(command("rippleGroup").put("name",""))}){Text("No group")}
                    groups.forEach{g->TextButton(onClick={submit(command("rippleGroup").put("name",g))}){Text(g+if(g==track.rippleGroup)" •" else "")}}
                    OutlinedTextField(group,{group=it},label={Text("New group / name")},singleLine=true)
                    if(track.rippleGroup.isNotEmpty()){
                        TextButton(onClick={group=track.rippleGroup;page="renameGroup"}){Text("Rename group")}
                        TextButton(onClick={page="removeGroup"}){Text("Remove group")}
                    }
                }
                "renameGroup" -> OutlinedTextField(group,{group=it},label={Text("Group name")},singleLine=true)
                "removeGroup" -> Text("Remove group ${track.rippleGroup} from all its tracks? No clips are removed.")
                "delete" -> Text("Delete this track and its ${count} clips? You can undo this edit.")
                "merge" -> LazyColumn(Modifier.heightIn(max=340.dp)){
                    items(view.tracks.filter{it.id!=track.id&&!it.locked},key={it.id}){dest->
                        TextButton(onClick={submit(command("merge").put("targetTrackId",dest.id))},modifier=Modifier.fillMaxWidth()){Text(trackLabel(view,dest))}
                    }
                }
                "media" -> LazyColumn(Modifier.heightIn(max=340.dp)){
                    item{Text(if(view.rippleMode)"Ripple insert at %.2fs in this group.".format(position) else "Insert at %.2fs without shifting other clips.".format(position))}
                    items(view.media.filter{it.kind.lowercase() in setOf("image","video","audio")},key={it.id}){m->
                        TextButton(onClick={submit(command("insertMedia").put("mediaId",m.id).put("start",position))},modifier=Modifier.fillMaxWidth()){Text(m.name)}
                    }
                }
                else -> Column(Modifier.heightIn(max=420.dp).verticalScroll(rememberScrollState())){
                    Text("$count clips")
                    if(track.locked) Text("Unlock before editing this track.")
                    TextButton(onClick={submit(command("locked").put("value",!track.locked))}){Text(if(track.locked)"Unlock" else "Lock")}
                    TextButton(enabled=!track.locked,onClick={page="rename"}){Text("Rename")}
                    TextButton(enabled=!track.locked,onClick={group=track.rippleGroup;page="group"}){Text("Ripple group: "+track.rippleGroup.ifBlank{"None"})}
                    Row{
                        TextButton(enabled=!track.locked&&index<view.tracks.lastIndex,onClick={submit(command("reorder").put("index",index+1))}){Text("Move up")}
                        TextButton(enabled=!track.locked&&index>0,onClick={submit(command("reorder").put("index",index-1))}){Text("Move down")}
                    }
                    TextButton(enabled=!track.locked,onClick={submit(command("visible").put("value",!track.visible))}){Text(if(track.visible)"Hide" else "Show")}
                    TextButton(enabled=!track.locked,onClick={submit(command("muted").put("value",!track.muted))}){Text(if(track.muted)"Unmute" else "Mute")}
                    TextButton(enabled=!track.locked,onClick={submit(command("duplicateTrack"))}){Text("Duplicate track")}
                    TextButton(enabled=!track.locked&&view.tracks.size>1,onClick={page="merge"}){Text("Merge into track")}
                    TextButton(enabled=!track.locked&&track.captions==null,onClick={close();importNew(false)}){Text("Import video / image")}
                    TextButton(enabled=!track.locked&&track.captions==null,onClick={close();importNew(true)}){Text("Import audio")}
                    TextButton(enabled=!track.locked&&track.captions==null,onClick={page="media"}){Text("Insert existing media")}
                    TextButton(enabled=!track.locked&&view.tracks.size>1,onClick={page="delete"}){Text("Delete track",color=MaterialTheme.colorScheme.error)}
                }
            }
        },confirmButton={
            when(page){
                "rename" -> TextButton(enabled=name.length<=80,onClick={submit(command("rename").put("name",name))}){Text("Save")}
                "group" -> TextButton(enabled=group.isNotBlank()&&group.length<=40,onClick={submit(command("rippleGroup").put("name",group.trim()))}){Text("Create / join")}
                "renameGroup" -> TextButton(enabled=group.isNotBlank()&&group.length<=40,onClick={submit(command("renameRippleGroup").put("from",track.rippleGroup).put("to",group.trim()))}){Text("Rename")}
                "removeGroup" -> TextButton(onClick={submit(command("renameRippleGroup").put("from",track.rippleGroup).put("to",""))}){Text("Remove group")}
                "delete" -> TextButton(onClick={submit(command("remove").put("confirmed",true))}){Text("Delete",color=MaterialTheme.colorScheme.error)}
                else -> TextButton(onClick=close){Text("Close")}
            }
        },dismissButton={if(page!="menu")TextButton(onClick={page="menu"}){Text("Back")}})
}
