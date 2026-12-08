package app.concat.editor

import app.concat.editor.api.Clip
import app.concat.editor.api.ClipKind
import app.concat.editor.api.Commands
import app.concat.editor.api.ProjectView
import app.concat.editor.api.Track
import org.json.JSONObject
import kotlin.math.abs

/** Safe lane and timeline edits using only commands in the installed native engine. */
internal fun trackEdit(view: ProjectView, args: JSONObject): CaptionPlan {
    val eps=0.000002
    val action=args.getString("action")
    val commands=mutableListOf<JSONObject>()
    val removed=mutableSetOf<String>()
    val expectedTracks=view.tracks.toMutableList()
    val expected=view.clips.associateBy { it.id }.toMutableMap()
    var duplicatedLane:Track?=null
    var insertedKind:ClipKind?=null
    var addedTrack=false
    var bottom=false
    var newLaneClips=emptyList<Clip>()
    var duplicates=emptyList<Clip>()
    var insertMedia:String?=null
    var insertTrack:String?=null
    var insertAt=0.0
    var insertDuration=0.0
    fun track(id:String)=view.tracks.firstOrNull { it.id==id } ?: error("Unknown track")
    fun source()=track(args.getString("trackId"))
    fun selected():List<Clip> {
        val ids=args.getJSONArray("clipIds")
        require(ids.length() in 1..100)
        val clips=(0 until ids.length()).map { view.clip(ids.getString(it)) ?: error("Unknown clip") }
        require(clips.map{it.id}.distinct().size==clips.size) { "Repeated clip" }
        return clips
    }
    fun remove(t:Track) {
        require(expectedTracks.size>1) { "Keep at least one track" }
        removed.add(t.id); expectedTracks.removeAll { it.id==t.id }
        commands.add(Commands.removeTrack(t.id))
    }
    fun compatible(a:Track,b:Track) {
        require(a.visible==b.visible && a.muted==b.muted && styleEquals(a.captions,b.captions)) { "Tracks must have matching visibility, mute and caption settings" }
    }
    fun validateLane(clips:List<Clip>) {
        val sorted=clips.sortedBy { it.start }
        require(sorted.zipWithNext().none { (a,b) -> a.end>b.start+eps }) { "Clips overlap on destination track" }
    }
    fun move(clips:List<Clip>,dest:Track,start:Double?=null) {
        val updated=clips.map { c ->
            compatible(track(c.trackId),dest)
            c.copy(trackId=dest.id,start=start?.plus(c.start-clips.minOf{it.start}) ?: c.start)
        }
        require(updated.all{it.start.isFinite() && it.start>=0 && it.end<=86400})
        updated.forEach { expected[it.id]=it }
        validateLane(expected.values.filter{it.trackId==dest.id})
        commands.add(Commands.moveClips(updated.map{Triple(it.id,it.start,it.trackId)}))
    }
    when(action) {
        "add" -> { addedTrack=true;bottom=args.optBoolean("bottom");commands.add(Commands.addTrack(bottom)) }
        "remove" -> {
            val t=source()
            require(args.optBoolean("confirmed")) { "Confirm deletion of track and its clips" }
            view.clips.filter{it.trackId==t.id}.forEach{expected.remove(it.id)}
            remove(t)
        }
        "rename" -> {
            val t=source(); val name=args.getString("name").trim()
            require(name.length<=80)
            expectedTracks[expectedTracks.indexOf(t)]=t.copy(name=name)
            commands.add(Commands.renameTrack(t.id,name))
        }
        "reorder" -> {
            val t=source();val index=args.getInt("index")
            require(index in expectedTracks.indices)
            expectedTracks.remove(t);expectedTracks.add(index,t)
            commands.add(Commands.reorderTrack(t.id,index))
        }
        "duplicateTrack" -> {
            val t=source();addedTrack=true;duplicatedLane=t
            duplicates=view.clips.filter{it.trackId==t.id}
            commands.add(Commands.duplicateTrack(t.id))
        }
        "insertMedia" -> {
            val dest=source(); require(dest.captions==null&&!dest.locked)
            val media=view.media.firstOrNull{it.id==args.getString("mediaId")}?:error("Unknown project media")
            val kind=when(media.kind.lowercase()){"video"->ClipKind.Video;"audio"->ClipKind.Audio;"image"->ClipKind.Image;else->error("Unsupported media")}
            val length=if(kind==ClipKind.Image) 5.0 else media.duration?:error("Unknown media duration")
            val at=args.getDouble("start")
            require(at.isFinite() && at>=0 && length.isFinite() && length>0 && at+length<=86400)
            require(view.clips.none{it.trackId==dest.id && it.start<at+length-eps && it.end>at+eps}){"Destination overlaps an existing clip"}
            insertMedia=media.id;insertTrack=dest.id;insertAt=at;insertDuration=length;insertedKind=kind
            commands.add(Commands.addClip(media.id,dest.id,at,false))
        }
        "removeEmpty" -> { val t=source();require(view.clips.none{it.trackId==t.id}){"Only empty tracks may be deleted"};remove(t) }
        "cleanup" -> {
            view.tracks.filter{t->view.clips.none{it.trackId==t.id}}.forEach{if(expectedTracks.size>1)remove(it)}
        }
        "visible","muted","locked" -> {
            val t=source(); val value=args.getBoolean("value")
            expectedTracks[expectedTracks.indexOf(t)]=when(action){"visible"->t.copy(visible=value);"muted"->t.copy(muted=value);else->t.copy(locked=value)}
            commands.add(Commands.setTrackFlag(t.id,action,value))
        }
        "move" -> {
            val clips=selected(); val dest=track(args.getString("targetTrackId"))
            move(clips,dest,if(args.has("start"))args.getDouble("start") else null)
        }
        "merge" -> {
            val t=source();val dest=track(args.getString("targetTrackId"))
            require(t.id!=dest.id);compatible(t,dest)
            val clips=view.clips.filter{it.trackId==t.id}
            if(clips.isNotEmpty())move(clips,dest)
            remove(t)
        }
        "splitTrack" -> {
            val clips=selected()
            require(clips.all{c->track(c.trackId).let{it.captions==null&&it.visible&&!it.muted}}){"New track cannot preserve caption lane metadata or hidden/muted state"}
            validateLane(clips)
            addedTrack=true;bottom=args.optBoolean("bottom")
            newLaneClips=clips
            commands.add(Commands.moveClipsToNewTrack(clips.map{it.id to it.start},bottom))
        }
        "duplicate" -> {
            duplicates=selected()
            require(duplicates.all{it.kind==ClipKind.Video}){"Only video duplication is supported here"}
            commands.add(Commands.duplicateClips(duplicates.map{it.id}))
        }
        "rippleInsert" -> {
            val dest=source(); require(dest.captions==null)
            val media=view.media.firstOrNull{it.id==args.getString("mediaId")}?:error("Unknown project media")
            require(media.kind.equals("video",true)){"Select existing video media"}
            val length=media.duration?:error("Unknown media duration")
            val at=args.getDouble("start")
            require(length.isFinite()&&length>=0.04&&at.isFinite()&&at>=0&&at<=view.duration+eps&&view.duration+length<=86400)
            require(view.clips.none{it.start<at-eps&&it.end>at+eps}){"Insert at a boundary shared by all tracks; split crossing clips first"}
            val shifted=view.clips.filter{it.start>=at-eps}.map{it.copy(start=it.start+length)}
            shifted.forEach{expected[it.id]=it}
            if(shifted.isNotEmpty())commands.add(Commands.moveClips(shifted.map{Triple(it.id,it.start,it.trackId)}))
            commands.add(Commands.addClip(media.id,dest.id,at,false))
            insertMedia=media.id;insertTrack=dest.id;insertAt=at;insertDuration=length
        }
        else -> error("Unknown track action")
    }
    require(commands.isNotEmpty()){"Nothing to change"}
    fun sameClip(c:Clip,w:Clip):Boolean = abs(c.start-w.start)<eps && c.copy(start=w.start).toString()==w.toString()
    return CaptionPlan(Commands.batch(commands)) { after ->
        val oldIds=view.tracks.map{it.id}.toSet()
        val newTracks=after.tracks.filter{it.id !in oldIds}
        val newLane=newTracks.singleOrNull()
        val oldClipIds=view.clips.map{it.id}.toSet()
        val newClips=after.clips.filter{it.id !in oldClipIds}
        val validTrackOrder=after.tracks.filter{it.id in oldIds}.map{it.toString()}==expectedTracks.map{it.toString()}
        val copied=duplicatedLane
        val trackOk=validTrackOrder && newTracks.size==(if(addedTrack)1 else 0) &&
            (!addedTrack || if(copied!=null) {
                newLane!=null && newLane.visible==copied.visible && newLane.muted==copied.muted && !newLane.locked &&
                    styleEquals(newLane.captions,copied.captions) && newLane.rippleGroup==copied.rippleGroup &&
                    after.tracks.indexOf(newLane)==after.tracks.indexOfFirst{it.id==copied.id}+1
            } else (newLane!=null && newLane.visible && !newLane.muted && newLane.captions==null &&
                (if(bottom) after.tracks.firstOrNull()?.id else after.tracks.lastOrNull()?.id)==newLane.id))
        val movedIds=newLaneClips.map{it.id}.toSet()
        val originalOk=expected.values.all{w->
            val c=after.clip(w.id)
            c!=null && sameClip(c,if(w.id in movedIds && newLane!=null)w.copy(trackId=newLane.id) else w)
        }
        val extrasOk=when(action) {
            "duplicate" -> {
                val unmatched=newClips.toMutableList()
                duplicates.all{w->
                    val i=unmatched.indexOfFirst{c->c.start>=w.end-eps && sameClip(c.copy(id=w.id,start=w.start),w)}
                    if(i>=0){unmatched.removeAt(i);true}else false
                } && unmatched.isEmpty()
            }
            "duplicateTrack" -> {
                val unmatched=newClips.toMutableList()
                duplicates.all{w->
                    val i=unmatched.indexOfFirst{c->c.trackId==newLane?.id && c.kind==w.kind && c.mediaId==w.mediaId &&
                        abs(c.start-w.start)<eps && abs(c.duration-w.duration)<eps && abs(c.sourceStart-w.sourceStart)<eps &&
                        styleEquals(c.text,w.text) && c.scale==w.scale && c.offsetX==w.offsetX && c.offsetY==w.offsetY &&
                        c.rotation==w.rotation && c.volume==w.volume && c.keys==w.keys && c.keyValues==w.keyValues}
                    if(i>=0){unmatched.removeAt(i);true}else false
                } && unmatched.isEmpty()
            }
            "insertMedia" -> newClips.singleOrNull()?.let{c->c.kind==insertedKind && c.mediaId==insertMedia && c.trackId==insertTrack && abs(c.start-insertAt)<eps && abs(c.duration-insertDuration)<eps}==true
            "rippleInsert" -> newClips.singleOrNull()?.let{c->c.kind==ClipKind.Video&&c.mediaId==insertMedia&&c.trackId==insertTrack&&abs(c.start-insertAt)<eps&&abs(c.duration-insertDuration)<eps&&abs(c.sourceStart)<eps}==true
            else -> newClips.isEmpty()
        }
        trackOk && originalOk && extrasOk && after.clips.size==expected.size+newClips.size
    }
}
