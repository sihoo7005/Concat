// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Jareer Abdullah

package app.concat.editor.ui.editor

import androidx.compose.foundation.horizontalScroll
import androidx.annotation.StringRes
import app.concat.editor.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import app.concat.editor.api.Clip
import app.concat.editor.ui.components.ChoiceChip
import app.concat.editor.ui.components.PanelLabel
import app.concat.editor.ui.components.ToolPanel
import app.concat.editor.ui.components.ValueSlider
import app.concat.editor.ui.components.timeRail
import app.concat.editor.ui.theme.Spacing
import org.json.JSONObject

/*
 * The clip's look beyond its placement: crop, mask and animation. Each is a
 * field of `updateClip`'s patch (`crop`, `masks`, `motion`), so every
 * change here is one undo step, sent when a slider is let go or a chip is
 * tapped. JSON `null` takes a crop or the animation off.
 */

/** A row of chips that scrolls sideways when it is wider than the panel. */
@Composable
private fun <T> Chips(options: List<T>, selected: T, label: @Composable (T) -> String, onSelect: (T) -> Unit) {
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(Spacing.xs),
    ) {
        for (option in options) ChoiceChip(label(option), option == selected, onClick = { onSelect(option) })
    }
}

private fun JSONObject?.number(name: String, default: Double): Double =
    this?.optDouble(name, default)?.takeIf { !it.isNaN() } ?: default

/**
 * How much is cut off each side, as fractions of the picture. Each side
 * stops short of meeting its opposite, so something is always left.
 */
@Composable
fun CropPanel(clip: Clip, onApply: (JSONObject) -> Unit, onClose: () -> Unit) {
    val crop = clip.crop
    var left by remember(clip.id) { mutableFloatStateOf(crop.number("left", 0.0).toFloat()) }
    var top by remember(clip.id) { mutableFloatStateOf(crop.number("top", 0.0).toFloat()) }
    var right by remember(clip.id) { mutableFloatStateOf(crop.number("right", 0.0).toFloat()) }
    var bottom by remember(clip.id) { mutableFloatStateOf(crop.number("bottom", 0.0).toFloat()) }
    fun send() {
        val none = left <= 0f && top <= 0f && right <= 0f && bottom <= 0f
        onApply(
            JSONObject().put(
                "crop",
                if (none) JSONObject.NULL
                else JSONObject().put("left", left.toDouble()).put("top", top.toDouble())
                    .put("right", right.toDouble()).put("bottom", bottom.toDouble()),
            ),
        )
    }
    fun percent(value: Float) = "${(value * 100).toInt()}%"
    // Each side may take what its opposite leaves, less a tenth of the picture.
    fun room(opposite: Float) = 0f..(0.9f - opposite).coerceAtLeast(0f)
    ToolPanel(
        stringResource(R.string.clipInspector_crop),
        onClose = onClose,
        onConfirm = onClose,
        actions = {
            ChoiceChip(stringResource(R.string.phoneCommon_reset), false, onClick = {
                left = 0f; top = 0f; right = 0f; bottom = 0f
                send()
            })
        },
    ) {
        ValueSlider(stringResource(R.string.common_left), left, room(right), ::percent, onChange = { left = it }, onDone = ::send)
        ValueSlider(stringResource(R.string.common_right), right, room(left), ::percent, onChange = { right = it }, onDone = ::send)
        ValueSlider(stringResource(R.string.common_top), top, room(bottom), ::percent, onChange = { top = it }, onDone = ::send)
        ValueSlider(stringResource(R.string.common_bottom), bottom, room(top), ::percent, onChange = { bottom = it }, onDone = ::send)
    }
}

/** The shapes a mask is drawn from, by the document's names; null is no mask. */
private val MASK_SHAPES = listOf(null, "linear", "mirror", "circle", "rectangle", "heart", "star")

@Composable
private fun shapeLabel(shape: String?): String = when (shape) {
    null -> stringResource(R.string.phoneCommon_none)
    "linear" -> stringResource(R.string.mediaPane_shapeLine)
    "mirror" -> stringResource(R.string.phoneClipLook_band)
    "rectangle" -> stringResource(R.string.phoneClipLook_box)
    "circle" -> stringResource(R.string.mask_circle)
    "heart" -> stringResource(R.string.mask_heart)
    "star" -> stringResource(R.string.mask_star)
    else -> shape.replaceFirstChar { it.uppercase() }
}

/**
 * One mask: a shape, how soft its edge is, and whether it
 * keeps the inside or the outside. A clip that already has several keeps
 * the rest; this edits the top one. Its place and size are kept as they
 * were, so a mask moved elsewhere (on the desktop) stays where it is.
 */
@Composable
fun MaskPanel(clip: Clip, onApply: (JSONObject) -> Unit, onClose: () -> Unit) {
    val ordinary=clip.masks.filterNot{app.concat.editor.isLayoutMask(it)}
    val special=clip.masks.filter{app.concat.editor.isLayoutMask(it)}
    val first = ordinary.firstOrNull()
    var shape by remember(clip.id) { mutableStateOf(first?.optJSONObject("source")?.optString("shape")?.ifEmpty { null }) }
    var feather by remember(clip.id) { mutableFloatStateOf(first.number("feather", 0.0).toFloat()) }
    var invert by remember(clip.id) { mutableStateOf(first?.optBoolean("invert") ?: false) }
    fun send() {
        val rest = ordinary.drop(1)
        val masks = org.json.JSONArray()
        val chosen = shape
        if (chosen != null) {
            // A new shape is a new mask (its own size); the same shape keeps its numbers.
            val sameShape = first?.optJSONObject("source")?.optString("shape") == chosen
            val mask = if (first != null && sameShape) JSONObject(first.toString())
            else JSONObject().apply { first?.optString("id")?.takeIf { it.isNotEmpty() }?.let { put("id", it) } }
                .put("source", JSONObject().put("kind", "shape").put("shape", chosen))
            mask.put("feather", feather.toDouble()).put("invert", invert)
            masks.put(mask)
        }
        rest.forEach { masks.put(it) }
        special.forEach { masks.put(it) }
        onApply(JSONObject().put("masks", masks))
    }
    ToolPanel(stringResource(R.string.mask_title), onClose = onClose, onConfirm = onClose) {
        Chips(MASK_SHAPES, shape, { shapeLabel(it) }) {
            shape = it
            send()
        }
        if (shape != null) {
            ValueSlider(stringResource(R.string.clipInspector_feather), feather, 0f..1f, { "${(it * 100).toInt()}%" }, onChange = { feather = it }, onDone = ::send)
            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                ChoiceChip(stringResource(R.string.phoneClipLook_keepInside), !invert, onClick = { invert = false; send() })
                ChoiceChip(stringResource(R.string.phoneClipLook_keepOutside), invert, onClick = { invert = true; send() })
            }
        }
    }
}

/** Which of a clip's three motions the Animation panel is showing. */
private enum class Phase(val field: String, @StringRes val title: Int) {
    Enter("in", R.string.motion_in),
    Exit("out", R.string.motion_out),
    Loop("loop", R.string.motion_loop),
}

private val ENTRANCES = listOf("fade", "slide-left", "slide-right", "slide-up", "slide-down", "zoom-in", "zoom-out", "pop", "drop", "rise", "spin", "flip", "swing", "squash")
private val LOOPS = listOf("pulse", "heartbeat", "float", "wiggle", "sway", "jitter", "spin", "flicker", "breathe")

@Composable
private fun moveLabel(kind: String?): String = when (kind) {
    null -> stringResource(R.string.phoneCommon_none)
    "fade" -> stringResource(R.string.motion_fade)
    "slide-left" -> stringResource(R.string.phoneClipLook_slideLeft)
    "slide-right" -> stringResource(R.string.phoneClipLook_slideRight)
    "slide-up" -> stringResource(R.string.phoneClipLook_slideUp)
    "slide-down" -> stringResource(R.string.phoneClipLook_slideDown)
    "zoom-in" -> stringResource(R.string.phoneClipLook_zoomIn)
    "zoom-out" -> stringResource(R.string.phoneClipLook_zoomOut)
    "pop" -> stringResource(R.string.motion_pop)
    "drop" -> stringResource(R.string.motion_drop)
    "rise" -> stringResource(R.string.motion_rise)
    "spin" -> stringResource(R.string.motion_spin)
    "flip" -> stringResource(R.string.motion_flip)
    "swing" -> stringResource(R.string.motion_swing)
    "squash" -> stringResource(R.string.motion_squash)
    "pulse" -> stringResource(R.string.motion_pulse)
    "heartbeat" -> stringResource(R.string.motion_heartbeat)
    "float" -> stringResource(R.string.motion_float)
    "wiggle" -> stringResource(R.string.motion_wiggle)
    "sway" -> stringResource(R.string.motion_sway)
    "jitter" -> stringResource(R.string.motion_jitter)
    "flicker" -> stringResource(R.string.motion_flicker)
    "breathe" -> stringResource(R.string.motion_breathe)
    else -> kind.replace('-', ' ').replaceFirstChar { it.uppercase() }
}

/**
 * How the clip comes on, goes off, and moves all along (`motion`): a move
 * by name for each, and how long it takes. All three empty takes the
 * animation off.
 */
@Composable
fun AnimationPanel(clip: Clip, onApply: (JSONObject) -> Unit, onWave: (JSONObject,Boolean)->Unit, onClose: () -> Unit) {
    var draft by remember(clip.id){mutableStateOf(clip.motion)}
    var wave by remember(clip.id){mutableStateOf(clipWave(clip))}
    val saved=clipWave(clip)
    androidx.compose.runtime.LaunchedEffect(saved?.toString()){wave=saved}
    androidx.compose.runtime.LaunchedEffect(clip.motion?.toString()){draft=clip.motion}
    ToolPanel(stringResource(R.string.phoneClipLook_animation), onClose=onClose,onConfirm=onClose,scroll=false) {
        MotionControls(draft,clip.duration,{draft=it}, {next->
            onApply(JSONObject().put("motion",if(listOf("in","out","loop").all{next.isNull(it)})JSONObject.NULL else next))
        },wave=if(clip.kind!=app.concat.editor.api.ClipKind.Audio) {
            {WaveControls(wave,clip.kind==app.concat.editor.api.ClipKind.Text){next,commit->wave=next;onWave(next,commit)}}
        }else null)
    }
}

@Composable
internal fun MotionControls(motion:JSONObject?,duration:Double,onChange:(JSONObject)->Unit,onDone:((JSONObject)->Unit)?=null,wave:(@Composable ()->Unit)?=null,scrollBody:Boolean=true) {
    var phase by remember { mutableStateOf(Phase.Enter) }
    var waveTab by remember { mutableStateOf(false) }
    var latest by remember { mutableStateOf(motion?:JSONObject()) }
    androidx.compose.runtime.LaunchedEffect(motion?.toString()){latest=motion?:JSONObject()}
    val current=latest.optJSONObject(phase.field)
    val shown=current?.optString("kind")?.ifEmpty{null}
    val rail=timeRail(phase==Phase.Loop)
    // One tick is 1/705600000 s; the engine bounds signed 64-bit ticks.
    // Loop rendering has a real minimum of .05 s.
    val min=if(phase==Phase.Loop)0.05f else (1.0/705600000.0).toFloat()
    val max=13_071_000_000f
    val length=current.number("seconds",if(phase==Phase.Loop)1.0 else 0.5).toFloat().coerceIn(min,max)
    fun update(next:JSONObject,commit:Boolean) {
        latest=next;onChange(next)
        if(commit)onDone?.invoke(next)
    }
    fun changeMove(kind:String?,seconds:Double,commit:Boolean) {
        val next=JSONObject(latest.toString())
        val move=JSONObject(next.optJSONObject(phase.field)?.toString()?:"{}")
        next.put(phase.field,if(kind==null)JSONObject.NULL else move.put("kind",kind).put("seconds",seconds))
        update(next,commit)
    }
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(Spacing.xs)){
        for(each in Phase.entries) ChoiceChip(stringResource(each.title)+if(latest.optJSONObject(each.field)!=null)" •" else "",!waveTab&&phase==each,{phase=each;waveTab=false})
        if(wave!=null)ChoiceChip("Wave",waveTab,{waveTab=true})
    }
    val content: @Composable ()->Unit = {
    if(waveTab && wave!=null) wave() else {
    PanelLabel(stringResource(if(phase==Phase.Loop)R.string.phoneClipLook_allAlong else if(phase==Phase.Enter)R.string.phoneClipLook_comesOn else R.string.phoneClipLook_goesOff))
    Chips(listOf<String?>(null)+if(phase==Phase.Loop)LOOPS else ENTRANCES,shown,{moveLabel(it)}){kind->
        val default=if(kind=="zoom-in")0.05 else if(phase==Phase.Loop)1.0 else 0.25
        changeMove(kind,(if(shown==null)default else length.toDouble()).coerceIn(min.toDouble(),max.toDouble()),true)
    }
    if(shown!=null) {
        ValueSlider(stringResource(if(phase==Phase.Loop)R.string.phoneClipLook_oneLap else R.string.motion_length),length,rail.range,
            {if(it<.01f) "${it}s" else "%.3fs".format(it)},onChange={changeMove(shown,it.toDouble(),false)},rail=rail,numericRange=min..max,onDone={onDone?.invoke(latest)})
        if(phase==Phase.Loop) {
            val amount=current.number("amount",1.0).toFloat().coerceIn(0f,2f)
            ValueSlider("Amount",amount,0f..2f,{"%.2f".format(it)},onChange={
                val next=JSONObject(latest.toString())
                next.optJSONObject(phase.field)?.put("amount",it.toDouble())
                update(next,false)
            },onDone={onDone?.invoke(latest)})
        }
    }
    }
    }
    androidx.compose.runtime.key(waveTab,phase) {
        Column(if(scrollBody)Modifier.fillMaxWidth().heightIn(max=320.dp).verticalScroll(rememberScrollState()) else Modifier.fillMaxWidth(),
            verticalArrangement=Arrangement.spacedBy(Spacing.xs)) {content()}
    }
}
