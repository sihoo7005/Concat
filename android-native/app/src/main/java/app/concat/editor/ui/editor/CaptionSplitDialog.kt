package app.concat.editor.ui.editor

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.concat.editor.api.Clip
import kotlin.math.roundToInt

/** Time is selected on the timeline; the text boundary is selected separately. */
@Composable
internal fun CaptionSplitDialog(clip:Clip, at:Double, onDismiss:()->Unit, onSplit:(Int?)->Unit) {
    val words=clip.text?.optString("content") ?: clip.name
    val count=words.codePointCount(0,words.length)
    val cuts=remember(words) {
        // Keep surrogate pairs, combining marks, and Hangul syllable clusters together.
        val iterator=android.icu.text.BreakIterator.getCharacterInstance().apply { setText(words) }
        buildList<Int> {
            var offset=iterator.first()
            while(offset!=android.icu.text.BreakIterator.DONE) {
                if(offset in 1 until words.length && words.substring(0,offset).isNotBlank() && words.substring(offset).isNotBlank())
                    add(words.codePointCount(0,offset))
                offset=iterator.next()
            }
        }
    }
    var choice by remember(clip.id,at) { mutableIntStateOf(
        if(cuts.isEmpty()) 0 else cuts.indices.minByOrNull { kotlin.math.abs(cuts[it]-count*(at-clip.start)/clip.duration) } ?: 0
    ) }
    val cut=cuts.getOrNull(choice)
    val byte=cut?.let { words.offsetByCodePoints(0,it) }
    AlertDialog(onDismissRequest=onDismiss,title={Text("Split caption text")},
        text={
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(12.dp)) {
                Text("Time: %.3f s — choose the text boundary".format(at))
                if(byte!=null) {
                    Text("Left: "+words.substring(0,byte))
                    Divider()
                    Text("Right: "+words.substring(byte))
                    if(cuts.size>1) Slider(value=choice.toFloat(),onValueChange={choice=it.roundToInt().coerceIn(cuts.indices)},valueRange=0f..cuts.lastIndex.toFloat(),steps=(cuts.size-2).coerceAtLeast(0))
                    Row(horizontalArrangement=Arrangement.SpaceBetween,modifier=Modifier.fillMaxWidth()) {
                        TextButton(onClick={choice=(choice-1).coerceAtLeast(0)},enabled=choice>0){Text("Previous")}
                        TextButton(onClick={choice=(choice+1).coerceAtMost(cuts.lastIndex)},enabled=choice<cuts.lastIndex){Text("Next")}
                    }
                } else Text("At least two nonblank text parts are needed.")
            }
        },
        confirmButton={Row { TextButton(onClick={onSplit(null)}){Text("Keep text on both")} ; TextButton(onClick={cut?.let(onSplit)},enabled=cut!=null){Text("Split text")} }},
        dismissButton={TextButton(onClick=onDismiss){Text("Cancel")}})
}
