// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Jareer Abdullah

package app.concat.editor.ui.editor

import androidx.compose.foundation.background
import androidx.compose.foundation.Image
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.delay
import kotlinx.coroutines.CancellationException
import app.concat.editor.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import androidx.compose.material3.Checkbox
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.heightIn
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.unit.sp
import app.concat.editor.styleEquals
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.TextFieldValue
import org.json.JSONArray
import app.concat.editor.validStyleColour
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.concat.editor.api.AppliedEffect
import app.concat.editor.api.Clip
import app.concat.editor.api.ClipKind
import app.concat.editor.api.PackageInfo
import app.concat.editor.api.ProjectView
import app.concat.editor.ui.components.ChoiceChip
import app.concat.editor.ui.components.ConcatIcon
import app.concat.editor.ui.components.GhostButton
import app.concat.editor.ui.components.PanelLabel
import app.concat.editor.ui.components.ToolPanel
import app.concat.editor.ui.components.ValueSlider
import app.concat.editor.ui.components.waveRail
import app.concat.editor.ui.icons.ConcatIcons
import app.concat.editor.ui.theme.ConcatColors
import app.concat.editor.ui.theme.ConcatType
import app.concat.editor.ui.theme.Radii
import app.concat.editor.ui.theme.Spacing
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.pow
import org.json.JSONObject

/*
 * The tools' sub-panels: what opens above the toolbar when a tool has
 * options. Sliders apply when the finger lifts (one undo
 * step each), chips at once; the check closes the panel.
 */

private val SPEEDS = listOf(0.25, 0.5, 1.0, 1.5, 2.0, 3.0, 5.0)

/** Speed on a log rail from 0.1x to 10x, with the usual stops as chips. */
@Composable
fun SpeedPanel(clip: Clip, onApply: (Double) -> Unit, onClose: () -> Unit) {
    // The rail is log2 of the speed, so 1x sits in the middle.
    var rail by remember(clip.id) { mutableFloatStateOf(log2(clip.speed).toFloat()) }
    ToolPanel(stringResource(R.string.common_speed), onClose = onClose, onConfirm = onClose) {
        ValueSlider(
            stringResource(R.string.common_speed),
            rail,
            log2(0.1).toFloat()..log2(10.0).toFloat(),
            { "%.2fx".format(2.0.pow(it.toDouble())) },
            onChange = { rail = it },
            onDone = { onApply(roundSpeed(2.0.pow(rail.toDouble()))) },
        )
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            for (speed in SPEEDS) {
                ChoiceChip(
                    if (speed < 1) "${speed}x" else "${speed.toInt()}${if (speed % 1.0 != 0.0) ".5" else ""}x",
                    selected = abs(clip.speed - speed) < 1e-3,
                    onClick = {
                        rail = log2(speed).toFloat()
                        onApply(speed)
                    },
                )
            }
        }
        PanelLabel(stringResource(R.string.phonePanels_duration, "%.1f".format(clip.duration), "%.2f".format(clip.speed)))
    }
}

private fun log2(value: Double) = ln(value.coerceAtLeast(1e-3)) / ln(2.0)
private fun roundSpeed(value: Double) = (value * 100).toInt() / 100.0

/** The clip's gain, 0 to 200%. */
@Composable
fun VolumePanel(clip: Clip, position:Double, onApply: (Double) -> Unit, onMute: () -> Unit, onClose: () -> Unit) {
    val sampled=clip.evaluated("volume",clip.atFraction(position),clip.volume).toFloat()
    var value by remember(clip.id) { mutableFloatStateOf(sampled) }
    LaunchedEffect(sampled) { value=sampled }
    ToolPanel(stringResource(R.string.phoneCommon_volume), onClose = onClose, onConfirm = onClose) {
        ValueSlider(stringResource(R.string.phoneCommon_volume), value, 0f..2f, { "${(it * 100).toInt()}%" }, onChange = { value = it }, onDone = { onApply(value.toDouble()) })
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            for (preset in listOf(0.0, 0.5, 1.0, 1.5, 2.0)) {
                ChoiceChip("${(preset * 100).toInt()}%", selected = abs(value - preset.toFloat()) < 1e-3, onClick = {
                    value = preset.toFloat()
                    onApply(preset)
                })
            }
        }
        if (clip.kind.hasSound) {
            ChoiceChip(stringResource(if (clip.muted) R.string.phonePanels_mutedTap else R.string.phonePanels_muteClip), selected = clip.muted, onClick = onMute)
        }
    }
}

/** How see-through a picture or title is. */
@Composable
fun OpacityPanel(clip: Clip, position:Double, onApply: (Double) -> Unit, onClose: () -> Unit) {
    val sampled=clip.evaluated("opacity",clip.atFraction(position),clip.opacity).toFloat()
    var value by remember(clip.id) { mutableFloatStateOf(sampled) }
    LaunchedEffect(sampled){value=sampled}
    ToolPanel(stringResource(R.string.common_opacity), onClose = onClose, onConfirm = onClose) {
        ValueSlider(stringResource(R.string.common_opacity), value, 0f..1f, { "${(it * 100).toInt()}%" }, onChange = { value = it }, onDone = { onApply(value.toDouble()) })
    }
}

/** Sound ramps in and out. */
@Composable
fun FadePanel(clip: Clip, onApply: (Double, Double) -> Unit, onClose: () -> Unit) {
    val most = (clip.duration / 2).coerceIn(0.1, 5.0).toFloat()
    var fadeIn by remember(clip.id) { mutableFloatStateOf(clip.fadeIn.toFloat().coerceAtMost(most)) }
    var fadeOut by remember(clip.id) { mutableFloatStateOf(clip.fadeOut.toFloat().coerceAtMost(most)) }
    ToolPanel(stringResource(R.string.motion_fade), onClose = onClose, onConfirm = onClose) {
        ValueSlider(stringResource(R.string.clipInspector_fadeIn), fadeIn, 0f..most, { "%.1fs".format(it) }, onChange = { fadeIn = it }, onDone = { onApply(fadeIn.toDouble(), fadeOut.toDouble()) })
        ValueSlider(stringResource(R.string.clipInspector_fadeOut), fadeOut, 0f..most, { "%.1fs".format(it) }, onChange = { fadeOut = it }, onDone = { onApply(fadeIn.toDouble(), fadeOut.toDouble()) })
    }
}

val TEXT_COLOURS = listOf("#ffffff", "#000000", "#cbf53f", "#ffd60a", "#ff9f0a", "#ff375f", "#bf5af2", "#0a84ff", "#30d158")

fun colourOf(hex: String): Color = try {
    val androidHex=if(hex.length==9 && hex.startsWith("#")) "#"+hex.takeLast(2)+hex.substring(1,7) else hex
    Color(android.graphics.Color.parseColor(androidHex))
} catch (_: Exception) {
    Color.White
}

/**
 * A title's words and look: a new one (at the playhead) or [existing]
 * restyled. The words in a field that takes the keyboard at once.
 */
private class TextDraft(val existing: Clip?) {
    val style=existing?.text
    val content: String get() = input.text
    var input by mutableStateOf(TextFieldValue(style?.optString("content") ?: ""))
    var runs by mutableStateOf(JSONArray(style?.optJSONArray("runs")?.toString() ?: "[]"))
    var bg by mutableStateOf(style?.optString("background") ?: "")
    var stroke by mutableStateOf(style?.optString("strokeColor","#ffffff") ?: "#ffffff")
    var outline by mutableFloatStateOf((style?.optDouble("strokeWidth",0.0) ?: 0.0).toFloat())
    var px by mutableFloatStateOf((style?.optDouble("backgroundPaddingX",0.0315) ?: 0.0315).toFloat())
    var py by mutableFloatStateOf((style?.optDouble("backgroundPaddingY",0.018) ?: 0.018).toFloat())
    var radius by mutableFloatStateOf((style?.optDouble("backgroundRadius",0.0135) ?: 0.0135).toFloat())
    var shadow by mutableStateOf(style?.optBoolean("shadow",true) ?: true)
    var family by mutableStateOf(style?.optString("fontFamily","Hanken Grotesk") ?: "Hanken Grotesk")
    var scale by mutableFloatStateOf((existing?.scale ?: 1.0).toFloat())
    var x by mutableFloatStateOf((existing?.offsetX ?: 0.0).toFloat())
    var y by mutableFloatStateOf((existing?.offsetY ?: 0.0).toFloat())
    var rangeColor by mutableStateOf("#ff5555")
    var rangeStroke by mutableStateOf("#000000")
    var rangeSize by mutableFloatStateOf(1f)
    var rangeWeight by mutableFloatStateOf(700f)
    var problem by mutableStateOf("")
    var motion by mutableStateOf<JSONObject?>(null)
    var wave by mutableStateOf(clipWave(existing))
    var targets by mutableStateOf(setOf<String>())
    var pickTargets by mutableStateOf(false)
    var pickFamily by mutableStateOf(false)
    var tab by mutableStateOf("Text")
    var saving by mutableStateOf(false)
    var applyPlacement by mutableStateOf(false)
    var selectedRange by mutableStateOf(androidx.compose.ui.text.TextRange.Zero)
    var size by mutableFloatStateOf((style?.optDouble("fontSize", 0.07) ?: 0.07).toFloat())
    var colour by mutableStateOf(style?.optString("color", "#ffffff") ?: "#ffffff")
    var weight by mutableStateOf(style?.optDouble("fontWeight", 700.0) ?: 700.0)
    fun applyRange(patch:JSONObject?) {
        val selection=if(input.selection.collapsed) selectedRange else input.selection
        val a=content.codePointCount(0,selection.min.coerceIn(0,content.length))
        val b=content.codePointCount(0,selection.max.coerceIn(0,content.length))
        if(a>=b) { problem="Select the characters to style"; return }
        runs=editTextRuns(runs,a,b,patch)
        problem=""
    }
    fun currentExtra()=JSONObject().put("background",bg).put("strokeColor",stroke).put("strokeWidth",outline.toDouble())
        .put("backgroundPaddingX",px.toDouble()).put("backgroundPaddingY",py.toDouble()).put("backgroundRadius",radius.toDouble())
        .put("shadow",shadow).put("fontFamily",family).put("runs",runs)
    fun loadStyle(c:TextStyleClipboard) {
        val s=c.style
        colour=s.optString("color",colour); size=s.optDouble("fontSize",size.toDouble()).toFloat(); weight=s.optDouble("fontWeight",weight)
        bg=s.optString("background",bg); stroke=s.optString("strokeColor",stroke); outline=s.optDouble("strokeWidth",outline.toDouble()).toFloat()
        px=s.optDouble("backgroundPaddingX",px.toDouble()).toFloat(); py=s.optDouble("backgroundPaddingY",py.toDouble()).toFloat(); radius=s.optDouble("backgroundRadius",radius.toDouble()).toFloat()
        shadow=s.optBoolean("shadow",shadow); family=s.optString("fontFamily",family)
        scale=c.scale.toFloat(); x=c.x.toFloat(); y=c.y.toFloat()
        motion=c.motion?.let { JSONObject(it.toString()) } ?: JSONObject().put("in",JSONObject.NULL).put("out",JSONObject.NULL).put("loop",JSONObject.NULL)
    }
    fun valid(): Boolean = content.isNotBlank() && validStyleColour(colour) && validStyleColour(stroke) &&
        (bg.isEmpty() || validStyleColour(bg)) && family.isNotBlank() && family.length<=100
    fun draft(): JSONObject {
        val result=JSONObject(style?.toString()?:"{}").put("content",content)
            .put("fontSize",size.toDouble()).put("color",colour).put("fontWeight",weight)
        val extra=currentExtra()
        for(key in extra.keys()) result.put(key,extra.get(key))
        return result
    }
}

@Composable
internal fun TextPanel(
    existing: Clip?,
    onSave: (String, Double, String, Double, JSONObject, Double, Double, Double, List<String>, JSONObject?, JSONObject?, Boolean, (Boolean)->Unit) -> Unit,
    onClose: () -> Unit,
    caption: Boolean = false,
    fonts: List<String> = emptyList(),
    importedFont: String? = null,
    libraryFonts: List<String> = emptyList(),
    fontImportSerial: Int = 0,
    onDraft: ((JSONObject,Double,Double,Double,JSONObject?,JSONObject?)->Unit)? = null,
    draftEnabled: Boolean = true,
    onImportFont: () -> Unit = {},
    captionTargets: List<Clip> = emptyList(),
    clipboard: TextStyleClipboard? = null,
    onCopyStyle: (TextStyleClipboard) -> Unit = {},
) {
    val d=remember(existing?.id) { TextDraft(existing) }
    var seenImport by remember(existing?.id) { mutableStateOf(fontImportSerial) }
    LaunchedEffect(fontImportSerial) {
        if(importedFont!=null && fontImportSerial!=seenImport) {
            d.family=importedFont
            seenImport=fontImportSerial
        }
    }
    val focus=remember(existing?.id) { FocusRequester() }
    LaunchedEffect(existing?.id) { if(existing==null && d.tab=="Text") focus.requestFocus() }
    fun save() {
        if(d.saving) return
        if(!d.valid()) { d.problem=if(d.content.isBlank()) "Enter text" else "Invalid colour or font family"; return }
        d.saving=true
        d.problem=""
        onSave(d.content,d.size.toDouble(),d.colour,d.weight,d.currentExtra(),d.scale.toDouble(),d.x.toDouble(),d.y.toDouble(),d.targets.toList(),d.motion,d.wave,d.applyPlacement) { ok ->
            d.saving=false
            if(ok) onClose() else d.problem="Save failed. Your edits are still here."
        }
    }
    val draftKey=d.draft().toString()
    val motionKey=d.motion?.toString()
    val waveKey=d.wave?.toString()
    LaunchedEffect(draftEnabled,draftKey,d.scale,d.x,d.y,motionKey,waveKey) {
        if(draftEnabled && d.valid() && !d.saving) {
            delay(80)
            onDraft?.invoke(JSONObject(draftKey),d.scale.toDouble(),d.x.toDouble(),d.y.toDouble(),motionKey?.let(::JSONObject),waveKey?.let(::JSONObject))
        }
    }
    ToolPanel(stringResource(if(existing==null) R.string.phonePanels_addText else if(caption) R.string.phonePanels_caption else R.string.common_text),
        onClose={if(!d.saving) onClose()},onConfirm=::save,scroll=false) {
        d.Tabs()
        if(d.saving) PanelLabel("Saving…")
        if(d.problem.isNotEmpty()) PanelLabel(d.problem)
        if(caption) PanelLabel(if(d.targets.isEmpty()) "Selected caption only" else "Apply style to ${d.targets.size+1} captions")
        androidx.compose.runtime.key(d.tab) {
            Column(Modifier.weight(1f,fill=true).fillMaxWidth().verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(Spacing.md)) {
                d.TabContent(focus,captionTargets,clipboard,onCopyStyle,onImportFont)
            }
        }
    }
    if(d.pickFamily) FontChoiceDialog((fonts+d.family).distinct(),libraryFonts,d.family,{d.pickFamily=false},{d.family=it;d.pickFamily=false})
    if(d.pickTargets) CaptionTargetsDialog(captionTargets,d.targets,{d.pickTargets=false},{d.targets=it;d.pickTargets=false})
}

@Composable
private fun TextDraft.Tabs() {
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(Spacing.sm)) {
        listOf("Text","Font","Style","Characters","Layout","Motion").forEach { name ->
            ChoiceChip(name,tab==name,{tab=name},enabled=!saving)
        }
    }
}

@Composable
private fun TextDraft.TabContent(focus: FocusRequester, captionTargets: List<Clip>, clipboard: TextStyleClipboard?, onCopyStyle: (TextStyleClipboard)->Unit, onImportFont: ()->Unit) {
    when(tab) {
        "Text" -> { Words(focus); TextTab(captionTargets,clipboard,onCopyStyle) }
        "Font" -> FontTab(onImportFont)
        "Style" -> StyleTab()
        "Characters" -> { Words(focus); CharacterTab() }
        "Layout" -> LayoutTab()
        "Motion" -> MotionTab()
    }
}

@Composable
private fun TextDraft.Words(focus: FocusRequester) {
        BasicTextField(
            value = input,
            onValueChange = {
                if(it.text!=input.text) { runs=remapTextRuns(input.text,it.text,runs); selectedRange=androidx.compose.ui.text.TextRange.Zero }
                if(!it.selection.collapsed) selectedRange=it.selection
                input=it
            },
            textStyle = ConcatType.title.copy(color = colourOf(colour),fontWeight=FontWeight(weight.toInt().coerceIn(100,900))),
            cursorBrush = SolidColor(ConcatColors.accent),
            visualTransformation=VisualTransformation { value ->
                val annotated=AnnotatedString.Builder(value.text)
                val count=value.text.codePointCount(0,value.text.length)
                for(i in 0 until runs.length()) {
                    val r=runs.getJSONObject(i)
                    val a=r.optInt("start").coerceIn(0,count)
                    val b=r.optInt("end").coerceIn(a,count)
                    if(a<b) annotated.addStyle(SpanStyle(
                        color=if(!r.isNull("color")) colourOf(r.optString("color")) else Color.Unspecified,
                        fontSize=if(!r.isNull("fontScale")) (17*r.optDouble("fontScale")).sp else androidx.compose.ui.unit.TextUnit.Unspecified,
                        fontWeight=if(!r.isNull("fontWeight")) FontWeight(r.optDouble("fontWeight").toInt().coerceIn(100,900)) else null,
                        fontStyle=if(!r.isNull("italic")) if(r.optBoolean("italic")) FontStyle.Italic else FontStyle.Normal else null,
                        textDecoration=when { r.optBoolean("underline") && r.optBoolean("strikethrough")->TextDecoration.combine(listOf(TextDecoration.Underline,TextDecoration.LineThrough)); r.optBoolean("underline")->TextDecoration.Underline; r.optBoolean("strikethrough")->TextDecoration.LineThrough; else->null },
                    ),value.text.offsetByCodePoints(0,a),value.text.offsetByCodePoints(0,b))
                }
                TransformedText(annotated.toAnnotatedString(),OffsetMapping.Identity)
            },
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
            maxLines = 4,
            modifier = Modifier.fillMaxWidth().focusRequester(focus),
            decorationBox = { field ->
                Box(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(Radii.md)).background(ConcatColors.launchField)
                        .padding(horizontal = Spacing.md, vertical = 10.dp),
                ) {
                    if (content.isEmpty()) Text(stringResource(R.string.phonePanels_enterText), style = ConcatType.title, color = ConcatColors.fgDim)
                    field()
                }
            },
        )
}

@Composable
private fun TextDraft.StyleTab() {
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            ChoiceChip(stringResource(R.string.textPanel_regular), selected = weight < 600, onClick = { weight = 400.0 })
            ChoiceChip(stringResource(R.string.textPanel_bold), selected = weight >= 600 && weight < 800, onClick = { weight = 700.0 })
            ChoiceChip(stringResource(R.string.phonePanels_black), selected = weight >= 800, onClick = { weight = 900.0 })
        }
        ValueSlider(stringResource(R.string.common_size), size, 0.03f..0.2f, { "${(it * 100).toInt()}" }, onChange = { size = it })
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            for (hex in TEXT_COLOURS) {
                val picked = hex.equals(colour, ignoreCase = true)
                Box(
                    Modifier.size(32.dp).clip(CircleShape)
                        .border(if (picked) 2.dp else 1.dp, if (picked) ConcatColors.accent else ConcatColors.lineStrong, CircleShape)
                        .padding(if (picked) 4.dp else 0.dp)
                        .clip(CircleShape)
                        .background(colourOf(hex))
                        .clickable { colour = hex },
                )
            }
        }
        Row(horizontalArrangement=Arrangement.spacedBy(Spacing.sm)) {
            ChoiceChip("Basic",selected=false,onClick={ bg="#000000b3"; colour="#ffffff"; weight=600.0; size=0.038456f; outline=0f; px=0.018f; py=0.004f; radius=0f; motion=JSONObject().put("in",JSONObject().put("kind","zoom-in").put("seconds",0.05)).put("out",JSONObject.NULL).put("loop",JSONObject.NULL) })
            ChoiceChip("Emphasis",selected=false,onClick={ bg=""; colour="#ff8a00"; weight=800.0; size=0.052f; stroke="#ffffff"; outline=0.004f })
        }
        Row(horizontalArrangement=Arrangement.spacedBy(Spacing.sm)) {
            ChoiceChip("Title",false,{bg="";colour="#ffffff";weight=900.0;size=0.08f;outline=0.004f;stroke="#000000";y=-0.37f})
            ChoiceChip("Description",false,{bg="#000000b3";colour="#ffffff";weight=600.0;size=0.035f;outline=0f;y=0.4f})
        }

        RgbaField("Text colour",colour,{colour=it})
        RgbaField("Background (empty = none)",bg,{bg=it},allowEmpty=true)
        RgbaField("Outline colour",stroke,{stroke=it})
        ValueSlider("Outline",outline,0f..0.03f,{ "%.3f".format(it) },onChange={outline=it})
        ValueSlider("Background X padding",px,0f..0.10f,{ "%.3f".format(it) },onChange={px=it})
        ValueSlider("Background Y padding",py,0f..0.10f,{ "%.3f".format(it) },onChange={py=it})
        ValueSlider("Background radius",radius,0f..0.10f,{ "%.3f".format(it) },onChange={radius=it})
        ChoiceChip("Shadow",selected=shadow,onClick={shadow=!shadow})

}

@Composable
private fun TextDraft.TextTab(captionTargets: List<Clip>, clipboard: TextStyleClipboard?, onCopyStyle: (TextStyleClipboard)->Unit) {
        Row(horizontalArrangement=Arrangement.spacedBy(Spacing.sm)) {
            ChoiceChip("Copy style",false,{
                onCopyStyle(TextStyleClipboard(currentExtra().put("color",colour).put("fontSize",size.toDouble()).put("fontWeight",weight).apply{remove("runs")},scale.toDouble(),x.toDouble(),y.toDouble(),motion?:existing?.motion))
            })
            ChoiceChip("Paste style",false,{clipboard?.let{loadStyle(it)}},enabled=clipboard!=null)
        }
        if(existing!=null && captionTargets.isNotEmpty()) ChoiceChip("Apply to other captions (${targets.size})",targets.isNotEmpty(),{pickTargets=true})
        if(targets.isNotEmpty()) ChoiceChip("Also copy placement",applyPlacement,{applyPlacement=!applyPlacement})

}

@Composable
private fun TextDraft.FontTab(onImportFont: ()->Unit) {
        Row(horizontalArrangement=Arrangement.spacedBy(Spacing.sm)) {
            ChoiceChip("Choose font",false,{pickFamily=true})
            ChoiceChip("Import font",false,onImportFont)
        }
        StyleField("Font family",family,{family=it})

}

@Composable
private fun TextDraft.CharacterTab() {
        PanelLabel("Select characters in the text field, then apply one property at a time")
        PanelLabel(if(selectedRange.collapsed) "No saved selection" else "Selected: "+content.substring(selectedRange.min.coerceIn(0,content.length),selectedRange.max.coerceIn(0,content.length)))
        ChoiceChip("Clear selection",false,{selectedRange=androidx.compose.ui.text.TextRange.Zero;input=input.copy(selection=androidx.compose.ui.text.TextRange(input.selection.end))})
        RgbaField("Selected character colour",rangeColor,{rangeColor=it})
        RgbaField("Selected character outline",rangeStroke,{rangeStroke=it})
        Row(horizontalArrangement=Arrangement.spacedBy(Spacing.sm)) {
            ChoiceChip("Apply colour",false,{if(validStyleColour(rangeColor))applyRange(JSONObject().put("color",rangeColor)) else problem="Invalid colour"})
            ChoiceChip("Apply outline",false,{if(validStyleColour(rangeStroke))applyRange(JSONObject().put("strokeColor",rangeStroke)) else problem="Invalid colour"})
        }
        ValueSlider("Character size",rangeSize,0.25f..4f,{"%.2fx".format(it)},onChange={rangeSize=it})
        ValueSlider("Character weight",rangeWeight,100f..900f,{"%d".format(it.toInt())},onChange={rangeWeight=it})
        Row(horizontalArrangement=Arrangement.spacedBy(Spacing.sm)) {
            ChoiceChip("Apply size",false,{applyRange(JSONObject().put("fontScale",rangeSize.toDouble()))})
            ChoiceChip("Apply weight",false,{applyRange(JSONObject().put("fontWeight",rangeWeight.toDouble()))})
        }
        Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(Spacing.sm)) {
            ChoiceChip("Italic",false,{applyRange(JSONObject().put("italic",true))})
            ChoiceChip("Underline",false,{applyRange(JSONObject().put("underline",true))})
            ChoiceChip("Strike",false,{applyRange(JSONObject().put("strikethrough",true))})
            ChoiceChip("Regular",false,{applyRange(JSONObject().put("italic",false).put("underline",false).put("strikethrough",false))})
        }
        Row(horizontalArrangement=Arrangement.spacedBy(Spacing.sm)) {
            ChoiceChip("Clear selected",false,{applyRange(null)})
            ChoiceChip("Clear all ("+runs.length()+")",false,{runs=JSONArray()})
        }

}

@Composable
private fun TextDraft.LayoutTab() {
        if(existing==null || existing.keys.keys.none { it in setOf("scale","offsetX","offsetY","rotation") }) {
            ValueSlider("Scale",scale,0.1f..8f,{"%.3f".format(it)},onChange={scale=it})
            ValueSlider("Position X",x,-2f..2f,{"%.3f".format(it)},onChange={x=it})
            ValueSlider("Position Y",y,-2f..2f,{"%.3f".format(it)},onChange={y=it})
        }
        else PanelLabel("Placement has keyframes. Edit them in the timeline.")

}

@Composable
private fun TextDraft.MotionTab() {
    MotionControls(motion?:existing?.motion,existing?.duration?:3.0,{motion=it},wave={WaveControls(wave,true){next,_->wave=next}},scrollBody=false)
}

@Composable
internal fun StyleField(label: String,value: String,onChange: (String)->Unit) {
    PanelLabel(label)
    BasicTextField(value=value,onValueChange=onChange,singleLine=true,
        textStyle=ConcatType.title.copy(color=ConcatColors.fg),
        cursorBrush=SolidColor(ConcatColors.accent),
        modifier=Modifier.fillMaxWidth().background(ConcatColors.launchField,RoundedCornerShape(Radii.md)).padding(10.dp))
}

/**
 * Effects, filters or transitions as a row of tiles over the clip:
 * "None" first, a tap applies, and the newest of this shelf's links
 * gets its strength slider beneath. "All" opens the full catalogue sheet
 * with search, categories and every knob.
 */
@Composable
fun PackagePanel(
    shelf: Shelf,
    catalogue: CatalogueViewModel,
    editor: EditorViewModel,
    onMore: () -> Unit,
    onClose: () -> Unit,
) {
    val state by catalogue.ui.collectAsStateWithLifecycle()
    val editorUi by editor.ui.collectAsStateWithLifecycle()
    val clip = editorUi.view?.clip(editorUi.selected)
    val kinds = shelf.kinds(clip)
    LaunchedEffect(Unit) { catalogue.load() }
    val offered = state.packages.filter { it.kind in kinds && it.id!=WAVE_ID }
    // The chain's links this shelf owns, as (field, index, link).
    val links = clip?.let { c ->
        buildList {
            if ("audio" in kinds) c.filters.forEachIndexed { i, link -> add(Triple("filters", i, link)) }
            c.videoEffects.forEachIndexed { i, link ->
                val kind = catalogue.find(link.id)?.kind
                if (link.id!=WAVE_ID && (c.kind == ClipKind.Transition || kind in kinds || (kind == null && "effect" in kinds))) add(Triple("videoEffects", i, link))
            }
        }
    }.orEmpty()
    val applied = links.map { it.third.id }.toSet()

    ToolPanel(
        stringResource(shelf.title),
        onClose = onClose,
        onConfirm = onClose,
        actions = { GhostButton(stringResource(R.string.common_all), onMore, icon = ConcatIcons.Search, height = 32.dp, modifier = Modifier.padding(end = Spacing.sm)) },
        padding = androidx.compose.foundation.layout.PaddingValues(vertical = Spacing.xs),
    ) {
        when {
            !state.loaded -> PanelLabel(stringResource(R.string.phoneCommon_loading), Modifier.padding(horizontal = Spacing.lg))
            state.error != null -> PanelLabel(state.error ?: "", Modifier.padding(horizontal = Spacing.lg))
            clip == null && shelf != Shelf.Transitions -> PanelLabel(stringResource(R.string.phoneCatalogue_selectToApply), Modifier.padding(horizontal = Spacing.lg))
        }
        LazyRow(
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = Spacing.lg),
        ) {
            if (shelf != Shelf.Transitions) {
                item(key = "none") {
                    PackageTileSmall(
                        name = stringResource(R.string.phoneCommon_none),
                        tint = null,
                        selected = links.isEmpty(),
                        enabled = clip != null && links.isNotEmpty(),
                    ) {
                        clip?.let { c -> editor.removeLinks(c.id, links.map { it.first to it.second }) }
                    }
                }
            }
            items(offered, key = { it.id }) { pkg ->
                PackageTileSmall(
                    name = pkg.name,
                    tint = tileColour(pkg),
                    selected = pkg.id in applied,
                    enabled = clip != null || shelf == Shelf.Transitions,
                ) { editor.applyPackage(pkg.kind, pkg.id, pkg.name) }
            }
        }
        // The newest link's strength, live as the finger moves.
        val newest = links.maxByOrNull { if (it.first == "videoEffects") 1000 + it.second else it.second }
        val pkg = newest?.let { catalogue.find(it.third.id) }
        val knob = pkg?.params?.firstOrNull { it.key == pkg.intensity } ?: pkg?.params?.firstOrNull { it.type == "float" || it.type == "int" }
        // A transition's knobs are the clip itself, changed by picking another.
        if (clip != null && clip.kind != ClipKind.Transition && newest != null && pkg != null && knob != null) {
            LinkStrength(clip, newest.first, newest.second, newest.third, pkg, knob, editor)
        }
    }
}

@Composable
private fun LinkStrength(
    clip: Clip,
    field: String,
    index: Int,
    link: AppliedEffect,
    pkg: PackageInfo,
    knob: app.concat.editor.api.ParamInfo,
    editor: EditorViewModel,
) {
    var value by remember(clip.id, field, index, link.id) { mutableFloatStateOf((link.params[knob.key] ?: knob.default).toFloat()) }
    LaunchedEffect(link.raw.toString()){value=(link.params[knob.key]?:knob.default).toFloat()}
    val low = knob.min.toFloat()
    val high = knob.max.toFloat().coerceAtLeast(low + 1e-3f)
    val rail=if(pkg.id==WAVE_ID)waveRail(knob.key)else null
    Column(Modifier.padding(horizontal = Spacing.lg)) {
        ValueSlider(
            // The effect's name says what its strength is; another knob is named after it.
            if (knob.key == pkg.intensity) pkg.name else "${pkg.name} ${knob.label.lowercase()}",
            value,
            rail?.range?:low..high,
            { if (knob.type == "int" || knob.step >= 1) "%.0f%s".format(it, knob.unit) else "%.2f%s".format(it, knob.unit) },
            onChange = {
                value = it
                editor.setLink(clip.id, field, index, link.withParam(knob.key, it.toDouble()),false)
            },
            rail=rail,numericRange=low..high,onDone={editor.setLink(clip.id,field,index,link.withParam(knob.key,value.toDouble()),true)},
        )
    }
}

/** A flat tile until the engine draws each package on the clip's own frame (#914). */
@Suppress("UNUSED_PARAMETER")
private fun tileColour(pkg: PackageInfo): Brush = SolidColor(ConcatColors.launchRaised)

@Composable
private fun PackageTileSmall(name: String, tint: Brush?, selected: Boolean, enabled: Boolean, onClick: () -> Unit) {
    Column(Modifier.width(64.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        val shape = RoundedCornerShape(Radii.md)
        Box(
            Modifier.size(64.dp).clip(shape)
                .then(if (tint != null) Modifier.background(tint) else Modifier.background(ConcatColors.raised))
                .border(if (selected) 2.dp else 0.dp, if (selected) ConcatColors.accent else Color.Transparent, shape)
                .clickable(enabled = enabled, onClick = onClick),
            contentAlignment = Alignment.Center,
        ) {
            if (tint == null) {
                ConcatIcon(ConcatIcons.EyeOff, tint = ConcatColors.fgMuted, size = 22.dp)
            } else if (selected) {
                Box(Modifier.size(22.dp).clip(CircleShape).background(ConcatColors.accent), contentAlignment = Alignment.Center) {
                    ConcatIcon(ConcatIcons.Check, tint = ConcatColors.onAccent, size = 14.dp)
                }
            }
        }
        Spacer(Modifier.height(4.dp))
        Text(
            name,
            style = ConcatType.caption,
            color = if (selected) ConcatColors.accent else if (enabled) ConcatColors.fg else ConcatColors.fgDim,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
        )
    }
}

/** The frame's shapes. */
enum class AspectChoice(val label: String, val width: Int, val height: Int) {
    Portrait("9:16", 1080, 1920),
    Landscape("16:9", 1920, 1080),
    Square("1:1", 1080, 1080),
    Feed("4:5", 1080, 1350),
    Classic("3:4", 1080, 1440),
    Cinema("21:9", 2520, 1080),
}

@Composable
fun AspectPanel(view: ProjectView, onPick: (AspectChoice) -> Unit, onClose: () -> Unit) {
    ToolPanel(stringResource(R.string.phonePanels_aspectRatio), onClose = onClose, onConfirm = onClose) {
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(Spacing.md)) {
            for (choice in AspectChoice.entries) {
                val picked = view.width * choice.height == view.height * choice.width
                Column(
                    Modifier.clip(RoundedCornerShape(Radii.md)).clickable { onPick(choice) }.padding(Spacing.xs),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    val tall = 44.dp
                    val ratio = choice.width.toFloat() / choice.height
                    val w = if (ratio >= 1) tall else tall * ratio
                    val h = if (ratio >= 1) tall / ratio else tall
                    Box(Modifier.size(52.dp), contentAlignment = Alignment.Center) {
                        Box(
                            Modifier.size(w, h).clip(RoundedCornerShape(4.dp))
                                .border(2.dp, if (picked) ConcatColors.accent else ConcatColors.fgMuted, RoundedCornerShape(4.dp)),
                        )
                    }
                    Text(choice.label, style = ConcatType.caption, color = if (picked) ConcatColors.accent else ConcatColors.fg)
                }
            }
        }
    }
}

private val BACKGROUNDS = listOf("#000000", "#ffffff", "#1e1e22", "#cbf53f", "#ff375f", "#0a84ff", "#ffd60a", "#bf5af2")

@Composable
fun BackgroundPanel(onPick: (JSONObject) -> Unit, onClose: () -> Unit) {
    ToolPanel(stringResource(R.string.clipInspector_background), onClose = onClose, onConfirm = onClose) {
        PanelLabel(stringResource(R.string.phonePanels_backgroundNote))
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Box(
                Modifier.size(40.dp).clip(RoundedCornerShape(Radii.sm)).background(ConcatColors.raised)
                    .clickable { onPick(JSONObject().put("kind", "blur").put("amount", 0.6)) },
                contentAlignment = Alignment.Center,
            ) { Text(stringResource(R.string.clipInspector_backgroundBlur), style = ConcatType.caption, color = ConcatColors.fg) }
            for (hex in BACKGROUNDS) {
                Box(
                    Modifier.size(40.dp).clip(RoundedCornerShape(Radii.sm)).background(colourOf(hex))
                        .border(1.dp, ConcatColors.lineStrong, RoundedCornerShape(Radii.sm))
                        .clickable { onPick(JSONObject().put("kind", "color").put("color", hex)) },
                )
            }
        }
    }
}
