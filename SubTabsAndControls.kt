package com.vitalsynth

import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import kotlinx.coroutines.delay
import org.json.JSONArray
import java.util.Locale
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt

val BgDark = VC.background; val CardBg = VC.body; val Purple = VC.accent; val Cyan = VC.modTeal; val Orange = VC.gold; val Green = VC.modRing

@Composable
fun FilterMonoCardAU(modifier: Modifier, engine: VitalEngineWrapper, dragModSource: String?, onSelectMod: (String?) -> Unit) {
    var f1On by remember { mutableStateOf(false) }; var mono by remember { mutableStateOf(false) }; var legato by remember { mutableStateOf(false) }
    Column(modifier = modifier.fillMaxHeight().background(CardBg, RoundedCornerShape(6.dp)).padding(6.dp), verticalArrangement = Arrangement.SpaceBetween) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(modifier = Modifier.size(14.dp).background(if (f1On) Green else Color.DarkGray, RoundedCornerShape(3.dp)).clickable {
                    f1On = !f1On; engine.setParameter("filter_1_on", if (f1On) 1f else 0f); engine.setParameter("filter_1_osc1_input", 1f); engine.setParameter("filter_1_osc2_input", 1f)
                })
                Spacer(Modifier.width(5.dp)); Text("FILTER 1", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 11.sp)
            }
            Row {
                ChipToggle("MONO", mono, Orange) { mono = !mono; engine.setParameter("polyphony", if (mono) 1f else 8f) }
                Spacer(Modifier.width(4.dp))
                ChipToggle("LEGATO", legato, Cyan) { legato = !legato; engine.setParameter("legato", if (legato) 1f else 0f) }
            }
        }
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
            VitalKnobAU("CUT", "filter_1_cutoff", 0.75f, Green, engine, dragModSource, onSelectMod) { engine.setParameter("filter_1_cutoff", 8f + it * 128f) }
            VitalKnobAU("RES", "filter_1_resonance", 0.15f, Green, engine, dragModSource, onSelectMod)
            VitalKnobAU("DRIVE", "filter_1_drive", 0f, Green, engine, dragModSource, onSelectMod) { engine.setParameter("filter_1_drive", it * AU_FILTER_DRIVE_MAX_DB) }
            VitalKnobAU("GLIDE", "portamento_time", 0f, Orange, engine, dragModSource, onSelectMod) { engine.setParameter("portamento_time", -10f + 14f * it) }
        }
    }
}

/** Un efecto de la tira rápida: interruptor + una perilla (parámetro real del motor y, si hace falta, su conversión). */
private class AuFx(
    val title: String, val onParam: String, val knob: String, val param: String,
    val def: Float = 0.35f, val setter: ((VitalEngineWrapper, Float) -> Unit)? = null,
)

@Composable
fun EffectsTabAU(engine: VitalEngineWrapper) {
    val fx = listOf(
        AuFx("CHORUS", "chorus_on", "MIX", "chorus_dry_wet"),
        AuFx("COMP", "compressor_on", "MIX", "compressor_mix"),
        AuFx("DELAY", "delay_on", "MIX", "delay_dry_wet"),
        AuFx("DIST", "distortion_on", "MIX", "distortion_mix"),
        // Vital no tiene mezcla de EQ: la perilla rápida es la ganancia de la banda LOW (eq_low_gain, -15…15 dB).
        AuFx("EQ", "eq_on", "LOW", "eq_low_gain", 0.5f) { e, v -> e.setParameter("eq_low_gain", -15f + v * 30f) },
        AuFx("FILTER", "filter_fx_on", "MIX", "filter_fx_mix"),
        // flanger_dry_wet llega a 0.5 en el motor: el knob 0…100 % se escribe como 0…0.5.
        AuFx("FLANG", "flanger_on", "MIX", "flanger_dry_wet") { e, v -> e.setParameter("flanger_dry_wet", v * 0.5f) },
        AuFx("PHASE", "phaser_on", "MIX", "phaser_dry_wet"),
        AuFx("REVERB", "reverb_on", "MIX", "reverb_dry_wet"),
    )
    Row(modifier = Modifier.fillMaxSize().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        fx.forEach { f ->
            var on by remember { mutableStateOf(false) }
            Column(modifier = Modifier.width(105.dp).fillMaxHeight().background(CardBg, RoundedCornerShape(6.dp)).padding(8.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.SpaceBetween) {
                ChipToggle(f.title, on, Purple) { on = !on; engine.setParameter(f.onParam, if (on) 1f else 0f) }
                VitalKnobAU(f.knob, f.param, f.def, Purple, engine, null, {}, null, f.setter?.let { st -> { v: Float -> st(engine, v) } })
            }
        }
    }
}

// ───────────────────────── MATRIX (9 columnas, estilo Serum) ─────────────────────────
// SOURCE · AMOUNT · DEST · CURVE · AUX SRC · AUX CRV · POLAR · INVERT · ACTIVE
// Cada control muestra debajo su valor real (el del motor, no el del knob). Los montos se leen y escriben con la
// misma escala que los anillos de VoiceCards (engineModAmount / uiModAmount, según el destino y el tipo de warp).
// Nativos: SerumBridge (SerumLfoLibrary.kt → jni_bridge.cpp) para monto / aux / invert; VitalEngineWrapper para el resto.

private data class MxRowAU(
    val source: String,
    val destination: String,
    val amount: Float,        // lógico, escala del motor (INVERT deshecho)
    val power: Float,         // -1…1  (raw de Vital = ×10)
    val bipolar: Boolean,
    val bypass: Boolean,
    val invert: Boolean,
    val auxSource: String,
    val auxPower: Float,      // -1…1
    val index: Int,
)

private val mxOscDistRegex = Regex("osc_([123])_distortion_amount")
private val mxFilterResRegex = Regex("filter_([12])_resonance")

private val MX_COLS = listOf(
    "SOURCE" to 58.dp, "AMOUNT" to 60.dp, "DEST" to 112.dp, "CURVE" to 54.dp, "AUX SRC" to 66.dp,
    "AUX CRV" to 54.dp, "POLAR" to 50.dp, "INVERT" to 52.dp, "ACTIVE" to 50.dp,
)

private fun mxLoadRows(engine: VitalEngineWrapper): List<MxRowAU> {
    val fromBridge: String? = try { SerumBridge.matrixRowsJSON() } catch (_: Throwable) { null }
    val text: String = fromBridge ?: try { engine.listModulationsJSON() } catch (_: Throwable) { "[]" }
    val arr = try { JSONArray(text) } catch (_: Throwable) { return emptyList() }
    val out = ArrayList<MxRowAU>()
    for (i in 0 until arr.length()) {
        val o = arr.optJSONObject(i) ?: continue
        val src = o.optString("source", "")
        val dst = o.optString("destination", "")
        if (src.isEmpty() || dst.isEmpty()) continue
        if (dst.startsWith("modulation_")) continue          // conexión aux: ya va dentro de su fila
        if (filterFormantYDestRegex.matches(dst)) continue   // compañera interna de formant_x
        out += MxRowAU(
            source = src, destination = dst,
            amount = o.optDouble("amount", 0.0).toFloat(),
            power = o.optDouble("power", 0.0).toFloat().coerceIn(-1f, 1f),
            bipolar = o.optBoolean("bipolar", false),
            bypass = o.optBoolean("bypass", false),
            invert = o.optBoolean("invert", false),
            auxSource = o.optString("aux_source", ""),
            auxPower = o.optDouble("aux_power", 0.0).toFloat().coerceIn(-1f, 1f),
            index = o.optInt("index", i),
        )
    }
    return out.sortedBy { it.index }
}

private fun mxSourceNames(engine: VitalEngineWrapper): List<String> = try {
    engine.modulationSourceNames()?.toList()?.filterNotNull()?.filter { it.isNotBlank() } ?: emptyList()
} catch (_: Throwable) { emptyList() }

/** Tipo de warp efectivo del destino (misma regla que SynthState.modDistType): curva del OSC o marca de resonancia Comb. */
private fun mxDistType(engine: VitalEngineWrapper, dest: String): Int {
    try {
        mxOscDistRegex.matchEntire(dest)?.groupValues?.get(1)?.toInt()?.let { osc ->
            val t = engine.getParameter("osc_${osc}_distortion_type").roundToInt()
            return if (osc == 3 && t == 8) 7 else t
        }
        mxFilterResRegex.matchEntire(dest)?.groupValues?.get(1)?.toInt()?.let { f ->
            val model = engine.getParameter("filter_${f}_model").roundToInt()
            val style = engine.getParameter("filter_${f}_style").roundToInt()
            return if (model == 6 && style % 3 == 0) 1 else 0
        }
    } catch (_: Throwable) { }
    return 0
}

private fun mxPct(ui: Float): String {
    val p = (ui * 100f).roundToInt()
    return if (p > 0) "+$p %" else "$p %"
}

private fun mxNum(v: Float, dec: Int = 2): String = String.format(Locale.US, "%.${dec}f", v)

private fun mxDestLabel(dest: String): String = dest.replace('_', ' ').uppercase()

@Composable
private fun MxCell(width: Dp, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.width(width).padding(horizontal = 2.dp), horizontalAlignment = Alignment.CenterHorizontally, content = content)
}

@Composable
private fun MxSub(text: String, color: Color = Color.Gray) {
    Text(text, color = color, fontSize = 7.sp, maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
}

/** Knob de 30 dp con su valor real debajo. [value] 0…1; [bipolar] dibuja el arco desde el centro. */
@Composable
private fun MxKnob(
    value: Float, bipolar: Boolean, accent: Color, enabled: Boolean = true,
    readout: (Float) -> String, sub: (Float) -> String? = { null },
    onDrag: (Boolean) -> Unit, onChange: (Float) -> Unit,
) {
    var v by remember(value) { mutableFloatStateOf(value.coerceIn(0f, 1f)) }
    val latestChange by rememberUpdatedState(onChange)
    val latestDrag by rememberUpdatedState(onDrag)
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Canvas(
            modifier = Modifier.size(30.dp).alpha(if (enabled) 1f else 0.35f).pointerInput(enabled) {
                if (!enabled) return@pointerInput
                detectDragGestures(
                    onDragStart = { latestDrag(true) },
                    onDragEnd = { latestDrag(false) },
                    onDragCancel = { latestDrag(false) },
                ) { change, dragAmount ->
                    change.consume()
                    v = (v - dragAmount.y / 180f).coerceIn(0f, 1f)
                    latestChange(v)
                }
            },
        ) {
            drawCircle(Color(0xFF111318), radius = size.minDimension / 2f)
            drawArc(Color.DarkGray, 135f, 270f, false, style = Stroke(width = 4f, cap = StrokeCap.Round))
            if (bipolar) drawArc(accent, 270f, (v - 0.5f) * 270f, false, style = Stroke(width = 4f, cap = StrokeCap.Round))
            else drawArc(accent, 135f, 270f * v, false, style = Stroke(width = 4f, cap = StrokeCap.Round))
        }
        Text(readout(v), color = if (enabled) Color.White else Color.Gray, fontSize = 8.sp, fontWeight = FontWeight.Bold, maxLines = 1)
        sub(v)?.let { MxSub(it) }
    }
}

@Composable
private fun MxHeaderRow() {
    Row(Modifier.background(VC.bodyHeading).padding(vertical = 4.dp)) {
        MX_COLS.forEach { (name, w) ->
            Box(Modifier.width(w), contentAlignment = Alignment.Center) {
                Text(name, color = Cyan, fontSize = 8.sp, fontWeight = FontWeight.Bold, maxLines = 1)
            }
        }
    }
}

@Composable
private fun MxMatrixRow(
    row: MxRowAU, engine: VitalEngineWrapper, sources: List<String>,
    onDrag: (Boolean) -> Unit, onChanged: () -> Unit,
) {
    val src = row.source
    val dst = row.destination
    val distType = mxDistType(engine, dst)
    val uiAmount = uiModAmount(row.amount, dst, distType)
    val hasAux = row.auxSource.isNotEmpty()
    val liveValue = remember(row, distType) { try { engine.getParameter(dst) } catch (_: Throwable) { Float.NaN } }
    var auxOpen by remember { mutableStateOf(false) }
    fun safe(block: () -> Unit) { try { block() } catch (_: Throwable) { } }

    Row(Modifier.padding(vertical = 3.dp).alpha(if (row.bypass) 0.55f else 1f), verticalAlignment = Alignment.Top) {
        // 1 · SOURCE  (×  quita la conexión)
        MxCell(MX_COLS[0].second) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.background(Green.copy(alpha = 0.25f), RoundedCornerShape(4.dp)).border(1.dp, Green, RoundedCornerShape(4.dp)).padding(horizontal = 5.dp, vertical = 2.dp)) {
                    Text(modShortName(src), color = Color.White, fontSize = 9.sp, fontWeight = FontWeight.Bold)
                }
                Spacer(Modifier.width(3.dp))
                Text("✕", color = Color(0xFFEF4444), fontSize = 11.sp, fontWeight = FontWeight.Bold,
                    modifier = Modifier.clickable { safe { engine.disconnectModulation(src, dst) }; onChanged() })
            }
            MxSub(modLongName(src))
        }
        // 2 · AMOUNT  (escala de pantalla; debajo el monto que recibe el motor si el destino lo escala)
        MxCell(MX_COLS[1].second) {
            MxKnob(
                value = (uiAmount + 1f) / 2f, bipolar = true, accent = Green,
                readout = { mxPct(it * 2f - 1f) },
                sub = { n ->
                    val ui = n * 2f - 1f
                    val eng = engineModAmount(ui, dst, distType)
                    if (abs(eng - ui) > 0.0005f) "motor ${mxNum(eng, 3)}" else null
                },
                onDrag = onDrag,
            ) { n -> safe { SerumBridge.matrixSetAmount(src, dst, engineModAmount(n * 2f - 1f, dst, distType)) } }
        }
        // 3 · DEST  (debajo: valor actual del parámetro en el motor)
        MxCell(MX_COLS[2].second) {
            Text(mxDestLabel(dst), color = Color.White, fontSize = 8.sp, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
            if (!liveValue.isNaN()) MxSub("= ${mxNum(liveValue, if (abs(liveValue) >= 100f) 0 else 2)}")
        }
        // 4 · CURVE  (potencia cruda de Vital: ±10)
        MxCell(MX_COLS[3].second) {
            MxKnob(
                value = (row.power + 1f) / 2f, bipolar = true, accent = Orange,
                readout = { String.format(Locale.US, "%+.1f", (it * 2f - 1f) * 10f) },
                onDrag = onDrag,
            ) { n -> safe { engine.setModulationPower(n * 2f - 1f, src, dst) } }
        }
        // 5 · AUX SRC  (otra fuente que modula el monto de esta fila)
        MxCell(MX_COLS[4].second) {
            Box {
                Box(
                    Modifier.background(if (hasAux) Purple.copy(alpha = 0.35f) else BgDark, RoundedCornerShape(4.dp))
                        .border(1.dp, Purple, RoundedCornerShape(4.dp)).clickable { auxOpen = true }
                        .padding(horizontal = 6.dp, vertical = 3.dp),
                ) {
                    Text(if (hasAux) modShortName(row.auxSource) else "—", color = Color.White, fontSize = 9.sp, fontWeight = FontWeight.Bold)
                }
                DropdownMenu(expanded = auxOpen, onDismissRequest = { auxOpen = false }) {
                    DropdownMenuItem(text = { Text("— NONE —", fontSize = 11.sp) }, onClick = {
                        auxOpen = false; safe { SerumBridge.matrixSetAux(src, dst, "") }; onChanged()
                    })
                    sources.forEach { name ->
                        DropdownMenuItem(text = { Text(modLongName(name), fontSize = 11.sp) }, onClick = {
                            auxOpen = false; safe { SerumBridge.matrixSetAux(src, dst, name) }; onChanged()
                        })
                    }
                }
            }
            MxSub(if (hasAux) modLongName(row.auxSource) else "NONE")
        }
        // 6 · AUX CURVE
        MxCell(MX_COLS[5].second) {
            MxKnob(
                value = (row.auxPower + 1f) / 2f, bipolar = true, accent = Purple, enabled = hasAux,
                readout = { String.format(Locale.US, "%+.1f", (it * 2f - 1f) * 10f) },
                onDrag = onDrag,
            ) { n -> safe { SerumBridge.matrixSetAuxPower(src, dst, n * 2f - 1f) } }
        }
        // 7 · POLAR  (BI = -1…+1 · UNI = 0…+1)
        MxCell(MX_COLS[6].second) {
            ChipToggle(if (row.bipolar) "BI" else "UNI", row.bipolar, Cyan) { safe { engine.setModulationBipolar(!row.bipolar, src, dst) }; onChanged() }
            MxSub(if (row.bipolar) "−1…+1" else "0…+1")
        }
        // 8 · INVERT  (debajo: monto efectivo en pantalla)
        MxCell(MX_COLS[7].second) {
            ChipToggle(if (row.invert) "INV" else "NRM", row.invert, Orange) { safe { SerumBridge.matrixSetInvert(src, dst, !row.invert) }; onChanged() }
            MxSub("ef. ${mxPct(if (row.invert) -uiAmount else uiAmount)}")
        }
        // 9 · ACTIVE  (apagado = bypass de Vital)
        MxCell(MX_COLS[8].second) {
            ChipToggle(if (row.bypass) "OFF" else "ON", !row.bypass, Green) { safe { engine.setModulationBypass(!row.bypass, src, dst) }; onChanged() }
            MxSub(if (row.bypass) "bypass" else "activa")
        }
    }
}

@Composable
fun MatrixTabAU(engine: VitalEngineWrapper) {
    var rows by remember { mutableStateOf(mxLoadRows(engine)) }
    var dragCount by remember { mutableIntStateOf(0) }
    val sources = remember(engine) { mxSourceNames(engine) }
    fun reload() { rows = mxLoadRows(engine) }
    // La matriz se mantiene al día con el motor (presets, otras pantallas); no se recarga mientras se arrastra un knob.
    LaunchedEffect(engine) {
        while (true) {
            delay(1200)
            if (dragCount == 0) rows = mxLoadRows(engine)
        }
    }
    Column(modifier = Modifier.fillMaxSize().background(CardBg, RoundedCornerShape(6.dp)).padding(8.dp)) {
        Row(horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
            Text("MODULATION MATRIX · ${rows.size} (Tocá MOD ENV/LFO en VOICE y luego tocá una perilla)", color = Cyan, fontSize = 11.sp, fontWeight = FontWeight.Bold)
            Text("REFRESH", color = Purple, fontSize = 11.sp, modifier = Modifier.clickable { reload() })
        }
        Spacer(Modifier.height(6.dp))
        Box(Modifier.fillMaxSize().horizontalScroll(rememberScrollState())) {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                MxHeaderRow()
                if (rows.isEmpty()) {
                    Text("Sin conexiones", color = Color.Gray, fontSize = 10.sp, modifier = Modifier.padding(8.dp))
                }
                rows.forEach { row ->
                    key(row.source, row.destination) {
                        MxMatrixRow(
                            row, engine, sources,
                            onDrag = { on ->
                                dragCount = (dragCount + if (on) 1 else -1).coerceAtLeast(0)
                                if (!on) reload()
                            },
                            onChanged = { reload() },
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun AdvancedTabAU(engine: VitalEngineWrapper) {
    Row(modifier = Modifier.fillMaxSize().background(CardBg, RoundedCornerShape(6.dp)).padding(12.dp), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
        VitalKnobAU("POLY", "polyphony", 15f / 31f, Cyan, engine, null, {}) { engine.setParameter("polyphony", 1f + (it * 31f).roundToInt()) }
        VitalKnobAU("BEND", "pitch_bend_range", 2f / 48f, Cyan, engine, null, {}) { engine.setParameter("pitch_bend_range", (it * 48f).roundToInt().toFloat()) }
        Box(modifier = Modifier.background(Color(0xFFEF4444), RoundedCornerShape(6.dp)).clickable { engine.allNotesOff() }.padding(horizontal = 16.dp, vertical = 10.dp)) {
            Text("PANIC (ALL NOTES OFF)", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 12.sp)
        }
    }
}

/** Nota MIDI ↔ Hz (los knobs de cutoff de esta pestaña mandan notas al motor). */
private fun auNoteHz(note: Float): Float = (440.0 * 2.0.pow((note.toDouble() - 69.0) / 12.0)).toFloat()
private fun auNoteFromHz(hz: Float): Float = (69.0 + 12.0 * kotlin.math.ln(hz.coerceAtLeast(1f).toDouble() / 440.0) / kotlin.math.ln(2.0)).toFloat()

/** Tope del knob DRIVE de filtro (dB). Un único valor para el setter y para el diálogo de edición exacta. */
private const val AU_FILTER_DRIVE_MAX_DB = 20f

private fun auGlideText(sec: Float): String =
    if (sec < 1f) String.format(java.util.Locale.US, "%.1f ms", sec * 1000f) else String.format(java.util.Locale.US, "%.2f s", sec)

/**
 * Unidad real de cada parámetro de Voices / Advanced / Effects que maneja [VitalKnobAU]. El valor del knob (0…1) llega al motor
 * igual que antes (setParameter o customSetter); aquí solo se define cómo se lee y se escribe en unidades reales.
 */
private fun auRealFor(paramId: String): KnobReal = when {
    paramId == "filter_1_cutoff" -> KnobReal(
        auNoteHz(8f), auNoteHz(136f), "Hz", 1, null,                          // rango del motor: notas MIDI 8…136
        { auNoteHz(8f + it.coerceIn(0f, 1f) * 128f) },                       // customSetter: nota 8 + knob × 128
        { ((auNoteFromHz(it) - 8f) / 128f).coerceIn(0f, 1f) },
        ::knobHzText,
    )
    paramId == "filter_1_drive" -> KnobReal.linear(0f, AU_FILTER_DRIVE_MAX_DB, "dB", 1)   // customSetter: knob × AU_FILTER_DRIVE_MAX_DB
    paramId == "polyphony" -> KnobReal(                                      // customSetter: 1 + round(knob × 31)
        1f, 32f, "voces", 0, null,
        { 1f + (it.coerceIn(0f, 1f) * 31f).roundToInt() },
        { ((it.roundToInt() - 1) / 31f).coerceIn(0f, 1f) },
    )
    paramId == "pitch_bend_range" -> KnobReal(                               // customSetter: round(knob × 48)
        0f, 48f, "st", 0, null,
        { (it.coerceIn(0f, 1f) * 48f).roundToInt().toFloat() },
        { (it.roundToInt() / 48f).coerceIn(0f, 1f) },
    )
    paramId == "portamento_time" -> KnobReal(                                // customSetter: log2(s) = -10 + 14 × knob  →  2^x segundos
        2f.pow(-10f), 2f.pow(4f), "s", 3, null,
        { 2f.pow(-10f + 14f * it.coerceIn(0f, 1f)) },
        { ((kotlin.math.ln(it.coerceAtLeast(1e-6f).toDouble()) / kotlin.math.ln(2.0) + 10.0) / 14.0).toFloat().coerceIn(0f, 1f) },
        ::auGlideText,
    )
    paramId == "eq_low_gain" -> KnobReal.linear(-15f, 15f, "dB", 1)          // customSetter: -15 + knob × 30
    else -> KnobReal.percent()                                               // *_dry_wet, *_mix, resonancia: 0…1 = 0…100 %
}

/** Modulaciones activas hacia [dest] (montos en escala de pantalla, como los anillos de Voices). */
private fun auModEdits(engine: VitalEngineWrapper, dest: String): List<KnobModEdit> {
    val text = try { engine.listModulationsJSON() } catch (_: Throwable) { return emptyList() }
    val arr = try { JSONArray(text) } catch (_: Throwable) { return emptyList() }
    val dt = mxDistType(engine, dest)
    val out = ArrayList<KnobModEdit>()
    for (i in 0 until arr.length()) {
        val o = arr.optJSONObject(i) ?: continue
        if (o.optString("destination", "") != dest) continue
        val src = o.optString("source", "")
        if (src.isEmpty()) continue
        val ui = uiModAmount(o.optDouble("amount", 0.0).toFloat(), dest, dt)
        out += KnobModEdit("${modShortName(src)} ${modLongName(src)}", ui) { amt ->
            try { engine.setModulationAmount(src, dest, engineModAmount(amt, dest, dt)) } catch (_: Throwable) { }
        }
    }
    return out
}

@Composable
fun VitalKnobAU(label: String, paramId: String, defaultVal: Float, accent: Color, engine: VitalEngineWrapper, dragModSource: String?, onSelectMod: (String?) -> Unit, real: KnobReal? = null, customSetter: ((Float) -> Unit)? = null) {
    var value by remember { mutableFloatStateOf(defaultVal) }; var hasMod by remember { mutableStateOf(false) }
    var editOpen by remember { mutableStateOf(false) }
    var editMods by remember { mutableStateOf<List<KnobModEdit>>(emptyList()) }
    val spec = real ?: remember(paramId) { auRealFor(paramId) }
    val latestSource by rememberUpdatedState(dragModSource)
    val latestSelect by rememberUpdatedState(onSelectMod)
    val openEdit = { editMods = auModEdits(engine, paramId); editOpen = true }
    val labelTap = Modifier.pointerInput(paramId) { detectTapGestures(onDoubleTap = { openEdit() }) }
    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.width(44.dp)) {
        Canvas(modifier = Modifier.size(34.dp).pointerInput(paramId) {
            detectTapGestures(
                onTap = {
                    val src = latestSource
                    if (src != null) { engine.connectModulation(src, paramId, 0.5f); hasMod = true; latestSelect(null) }
                },
                onDoubleTap = { openEdit() },
            )
        }.pointerInput(paramId) {
            detectDragGestures { change, dragAmount ->
                change.consume(); value = (value - dragAmount.y / 180f).coerceIn(0f, 1f)
                if (customSetter != null) customSetter(value) else engine.setParameter(paramId, value)
            }
        }) {
            drawCircle(Color(0xFF111318), radius = size.minDimension / 2f)
            drawArc(Color.DarkGray, 135f, 270f, false, style = Stroke(width = 4f, cap = StrokeCap.Round))
            drawArc(accent, 135f, 270f * value, false, style = Stroke(width = 4f, cap = StrokeCap.Round))
            if (hasMod) drawArc(Green, 135f, 200f, false, topLeft = Offset(-3f, -3f), size = Size(size.width + 6f, size.height + 6f), style = Stroke(width = 2.5f))
        }
        Text(label, color = Color.LightGray, fontSize = 8.sp, maxLines = 1, modifier = labelTap)
        Text(spec.format(spec.toReal(value)), color = Color.White, fontSize = 8.sp, maxLines = 1, modifier = labelTap)
        if (editOpen) {
            KnobExactEdit(
                title = label,
                real = spec,
                norm = value,
                mods = editMods,
                onBase = { n ->
                    value = n.coerceIn(0f, 1f)
                    if (customSetter != null) customSetter(value) else engine.setParameter(paramId, value)
                },
                onDismiss = { editOpen = false },
            )
        }
    }
}

@Composable
fun ModBadge(sourceId: String, label: String, color: Color, activeSource: String?, onSelect: (String?) -> Unit) {
    val selected = activeSource == sourceId
    Box(modifier = Modifier.background(if (selected) Green else color.copy(alpha = 0.25f), RoundedCornerShape(4.dp)).border(1.dp, if (selected) Green else color, RoundedCornerShape(4.dp)).clickable { onSelect(if (selected) null else sourceId) }.padding(horizontal = 5.dp, vertical = 2.dp)) {
        Text(label, color = Color.White, fontSize = 8.sp, fontWeight = FontWeight.Bold)
    }
}

@Composable
fun ChipToggle(label: String, active: Boolean, color: Color, onClick: () -> Unit) {
    Box(modifier = Modifier.background(if (active) color else BgDark, RoundedCornerShape(4.dp)).border(1.dp, color, RoundedCornerShape(4.dp)).clickable { onClick() }.padding(horizontal = 6.dp, vertical = 2.dp)) {
        Text(label, color = Color.White, fontSize = 9.sp, fontWeight = FontWeight.Bold)
    }
}
