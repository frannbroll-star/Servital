package com.vitalsynth

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt

/* ═════════════════════════════════════════════════════════════════════
 *  MatrixAndAdvancedTabs.kt — port de las pestañas MATRIX y ADVANCED de iOS
 *    · VitalAU/AUMatrixInterfaceView.swift  /  Vital Synth/MatrixInterfaceView.swift
 *    · AdvancedTab (VitalAU/VitalAUComponents.swift  /  Vital Synth/ContentView.swift)
 *      (en el proyecto iOS no existen archivos *AdvancedInterfaceView*: AdvancedTab vive en esos dos)
 *
 *  Uso (MainActivity, dentro de CompositionLocalProvider(LocalSynth …)):
 *      2 -> MatrixTabFull()
 *      else -> AdvancedTabFull()
 *
 *  MATRIX
 *    · Lee las conexiones con engine.listModulationsJSON() (cada ~1 s y tras cada acción).
 *    · AMOUNT / alta / baja pasan por SynthState (setModAmount / removeMod), así que los anillos
 *      de los knobs de VoiceCards.kt quedan sincronizados.
 *    · BYPASS y POWER (curva) se envían como parámetros de Vital: modulation_<index+1>_bypass / _power
 *      (jni_bridge.cpp los resuelve con _controls, no hace falta tocar VitalEngineWrapper.kt).
 *    · ± (bipolar) y ST (stereo): se envían como modulation_<index+1>_bipolar / _stereo y, si
 *      VitalEngineWrapper tiene métodos públicos setModulationBipolar/Stereo(Boolean, String, String),
 *      también por ahí. Si el motor no los acepta, el botón vuelve a mostrar el estado real del motor.
 *      (jni_bridge.cpp ya exporta esos JNI; para garantizarlo basta declararlos en VitalEngineWrapper.kt:
 *         private external fun setModulationBipolar(b: Boolean, source: String, dest: String)
 *         fun setModulationBipolar(b: Boolean, source: String, dest: String, unused: Boolean = false) = if (isReady) setModulationBipolar(b, source, dest) else Unit
 *       y lo mismo con setModulationStereo.)
 *
 *  ADVANCED
 *    · Todo lo de iOS (POLY, LEGATO, GLIDE, PB RANGE, OVERSAMPLE, y por OSC: DETUNE PWR, RND PHASE,
 *      UNI BLEND, ST SPREAD, DET RANGE, STACK) + lo pedido (WAVE FRAME, SPECTRAL MORPH, UNISON VOICES,
 *      DETUNE, PHASE, NOTE TRACK, HI-RES, MONO, PRIORITY, ALWAYS GLIDE, OCTAVE, TUNING, MPE).
 *    · Contrato de valores = VoiceCards.kt: SynthState guarda el valor de UI bajo el nombre del parámetro
 *      y al motor se le envía el valor convertido.
 * ═════════════════════════════════════════════════════════════════════ */

// ───────────────────────── Utilidades compartidas ─────────────────────────

private fun mxShort(name: String): String =
    name.replace("macro_control_", "macro_").replace("oscillator_", "osc_")

/** Fuentes auxiliares seleccionables por fila ("" = NONE). */
private val mxAuxSources = listOf(
    "", "mod_wheel",
    "macro_control_1", "macro_control_2", "macro_control_3", "macro_control_4",
    "velocity",
    "lfo_1", "lfo_2", "lfo_3", "lfo_4",
)

private fun mxAuxLabel(name: String): String =
    if (name.isEmpty()) "NONE"
    else name.replace("macro_control_", "MACRO ").replace("lfo_", "LFO ").replace('_', ' ').uppercase()

/** aux / aux_source del JSON del motor (si lo informa); "" = NONE. */
private fun mxAuxOf(o: org.json.JSONObject): String {
    val v = o.optString("aux", o.optString("aux_source", ""))
    return if (v == "null" || v == "none") "" else v
}

private fun mxPercent(amount: Float): String {
    val p = (amount * 100f).roundToInt()
    return if (p > 0) "+$p %" else "$p %"
}

@Composable
private fun MxSectionHeader(text: String) {
    Txt(
        text = text,
        size = 10f,
        color = VC.bodyText,
        letterSpacing = 1.2f,
        modifier = Modifier
            .fillMaxWidth()
            .background(VC.bodyHeading)
            .padding(horizontal = 10.dp, vertical = 7.dp),
    )
}

// ═════════════════════════════════════════════════════════════════════
//  MATRIX
// ═════════════════════════════════════════════════════════════════════

private val mxFallbackSources = listOf(
    "env_1", "env_2", "env_3", "env_4", "env_5", "env_6",
    "lfo_1", "lfo_2", "lfo_3", "lfo_4", "lfo_5", "lfo_6", "lfo_7", "lfo_8",
    "random_1", "random_2", "random_3", "random_4",
    "macro_control_1", "macro_control_2", "macro_control_3", "macro_control_4",
    "note", "velocity", "mod_wheel", "pitch_wheel", "aftertouch", "lift", "note_in_octave", "slide",
)

private val mxFallbackDestinations = listOf(
    "filter_1_cutoff", "filter_1_resonance", "filter_1_drive", "filter_1_blend",
    "filter_2_cutoff", "filter_2_resonance", "filter_2_drive", "filter_2_blend",
    "osc_1_level", "osc_2_level", "osc_3_level",
    "osc_1_pan", "osc_2_pan", "osc_3_pan",
    "osc_1_wave_frame", "osc_2_wave_frame", "osc_3_wave_frame",
    "osc_1_transpose", "osc_2_transpose", "osc_3_transpose",
    "osc_1_tune", "osc_2_tune", "osc_3_tune",
    "osc_1_unison_detune", "osc_2_unison_detune", "osc_3_unison_detune",
    "osc_1_phase", "osc_2_phase", "osc_3_phase",
    "osc_1_spectral_morph_amount", "osc_2_spectral_morph_amount", "osc_3_spectral_morph_amount",
    "osc_1_distortion_amount", "osc_2_distortion_amount", "osc_3_distortion_amount",
    "osc_1_unison_blend", "osc_2_unison_blend", "osc_3_unison_blend",
    "osc_1_stereo_spread", "osc_2_stereo_spread", "osc_3_stereo_spread",
    "osc_1_frame_spread", "osc_2_frame_spread", "osc_3_frame_spread",
    "osc_1_distortion_spread", "osc_2_distortion_spread", "osc_3_distortion_spread",
    "osc_1_detune_power", "osc_2_detune_power", "osc_3_detune_power",
    "sample_level", "sample_pan", "sample_transpose", "sample_tune", "voice_tune", "portamento_time",
    "volume", "env_1_attack", "env_1_decay", "env_1_sustain", "env_1_release",
    "lfo_1_frequency", "lfo_2_frequency", "lfo_1_tempo", "lfo_2_tempo",
    "lfo_1_phase", "lfo_2_phase", "lfo_1_fade_time", "lfo_2_fade_time", "lfo_1_delay_time", "lfo_2_delay_time",
    "env_2_attack", "env_2_decay", "env_2_sustain", "env_2_release",
    "macro_control_1", "macro_control_2", "macro_control_3", "macro_control_4",
    "reverb_dry_wet", "delay_dry_wet", "chorus_dry_wet", "flanger_dry_wet", "phaser_dry_wet",
    "distortion_drive", "filter_fx_cutoff", "eq_low_gain", "eq_band_gain", "eq_high_gain",
)

/** Una fila de la matriz. [index] = posición en el motor (modulation_<index+1>_*); -1 = no conectada (monto 0). */
private data class MxRow(
    val source: String,
    val destination: String,
    val amount: Float,
    val bipolar: Boolean = false,
    val stereo: Boolean = false,
    val bypass: Boolean = false,
    val power: Float = 0f,
    val index: Int = -1,
    val aux: String = "",
    val invert: Boolean = false,
) {
    val key: String get() = "$source>$destination"
}

/** Mismo criterio que refreshModulations() de iOS: filas activas + las que el usuario creó o tocó. */
private fun mxMerge(synth: SynthState, json: String): List<MxRow>? {
    val arr = try {
        JSONArray(json)
    } catch (_: Throwable) {
        return null
    }
    val pinned = synth.modsByDest.values.flatten()
    val result = ArrayList<MxRow>()
    for (i in 0 until arr.length()) {
        val o = arr.optJSONObject(i) ?: continue
        val src = o.optString("source", "")
        val dst = o.optString("destination", "")
        if (src.isEmpty() || dst.isEmpty()) continue
        if (dst.startsWith("modulation_")) continue // conexión aux: va plegada en la fila de su slot
        if (filterFormantYDestRegex.matches(dst)) continue // compañera interna de formant_x (la mueve SynthState)
        val engineAmount = o.optDouble("amount", 0.0).toFloat()
        val conn = pinned.firstOrNull { it.source == src && it.destination == dst }
        // Misma escala por destino que SynthState (warp Sync ×1.3, FM sub ×1.5, resonancia de Comb ×0.5, cutoff…).
        val scale = synth.modDistType(dst)
        val amount = if (conn != null && abs(engineModAmount(conn.amount, dst, scale) - engineAmount) < 0.00001f) {
            conn.amount
        } else {
            uiModAmount(engineAmount, dst, scale)
        }
        val bypass = o.optBoolean("bypass", false)
        if (amount != 0f || bypass || conn != null) {
            result += MxRow(
                src, dst, amount,
                bipolar = o.optBoolean("bipolar", false),
                stereo = o.optBoolean("stereo", false),
                bypass = bypass,
                power = o.optDouble("power", 0.0).toFloat().coerceIn(-1f, 1f),
                index = o.optInt("index", -1),
                aux = mxAuxOf(o),
                invert = o.optBoolean("invert", false),
            )
        }
    }
    // Una fila que el usuario creó no se pierde porque el motor la omita (monto 0 = desconectada).
    for (c in pinned) {
        if (c.destination.startsWith("modulation_")) continue
        if (result.none { it.source == c.source && it.destination == c.destination }) {
            result += MxRow(c.source, c.destination, c.amount, c.bipolar, false, c.bypass, 0f, -1)
        }
    }
    return result
}

/** Acceso opcional a métodos públicos del wrapper (por reflexión) para ± y ST. No toca VitalEngineWrapper.kt. */
private object MxNative {
    private object None

    private val cache = java.util.WeakHashMap<SynthEngine, Any>()

    private fun wrapperOf(engine: SynthEngine): Any? = synchronized(cache) {
        val cached = cache[engine]
        if (cached != null) return@synchronized if (cached === None) null else cached
        val found: Any? = try {
            var c: Class<*>? = engine.javaClass
            var res: Any? = null
            while (c != null && res == null) {
                for (f in c.declaredFields) {
                    if (VitalEngineWrapper::class.java.isAssignableFrom(f.type)) {
                        f.isAccessible = true
                        res = f.get(engine)
                        if (res != null) break
                    }
                }
                c = c.superclass
            }
            res
        } catch (_: Throwable) {
            null
        }
        cache[engine] = found ?: None
        found
    }

    /** setModulationPower(Float, String, String[, Boolean]). true si existía y se pudo invocar. */
    fun callFloat(engine: SynthEngine, name: String, value: Float, source: String, dest: String): Boolean {
        val w = wrapperOf(engine) ?: return false
        val m = w.javaClass.methods.firstOrNull {
            it.name == name && it.parameterTypes.size in 3..4 &&
                it.parameterTypes[0] == java.lang.Float.TYPE &&
                it.parameterTypes[1] == String::class.java && it.parameterTypes[2] == String::class.java
        } ?: return false
        return try {
            if (m.parameterTypes.size == 3) m.invoke(w, value, source, dest) else m.invoke(w, value, source, dest, false)
            true
        } catch (_: Throwable) {
            false
        }
    }

    /** "modulationSourceNames" | "modulationDestinationNames" (List<String>); vacío si el motor no los ofrece. */
    @Suppress("UNCHECKED_CAST")
    fun names(engine: SynthEngine, name: String): List<String> {
        val w = wrapperOf(engine) ?: return emptyList()
        val m = w.javaClass.methods.firstOrNull {
            it.name == name && it.parameterTypes.size == 1 && it.parameterTypes[0] == java.lang.Boolean.TYPE
        } ?: return emptyList()
        return try {
            (m.invoke(w, false) as? List<String>) ?: emptyList()
        } catch (_: Throwable) {
            emptyList()
        }
    }

    /** name = "setModulationBipolar" | "setModulationStereo" | "setModulationBypass". true si existía y se pudo invocar. */
    fun callFlag(engine: SynthEngine, name: String, flag: Boolean, source: String, dest: String): Boolean {
        val w = wrapperOf(engine) ?: return false
        val m = w.javaClass.methods.firstOrNull {
            it.name == name && it.parameterTypes.size in 3..4 &&
                it.parameterTypes[0] == java.lang.Boolean.TYPE &&
                it.parameterTypes[1] == String::class.java && it.parameterTypes[2] == String::class.java
        } ?: return false
        return try {
            if (m.parameterTypes.size == 3) m.invoke(w, flag, source, dest) else m.invoke(w, flag, source, dest, false)
            true
        } catch (_: Throwable) {
            false
        }
    }
}

@Composable
fun MatrixTabFull() {
    val synth = LocalSynth.current
    val scope = rememberCoroutineScope()
    var rows by remember { mutableStateOf<List<MxRow>>(emptyList()) }
    var filter by remember { mutableStateOf("") }
    var addSource by remember { mutableStateOf("lfo_1") }
    var addDest by remember { mutableStateOf("filter_1_cutoff") }
    var pickSource by remember { mutableStateOf(false) }
    var pickDest by remember { mutableStateOf(false) }
    var confirmClear by remember { mutableStateOf(false) }
    var holdUntil by remember { mutableStateOf(0L) }
    var engineSources by remember { mutableStateOf<List<String>>(emptyList()) }
    var engineDests by remember { mutableStateOf<List<String>>(emptyList()) }

    suspend fun refreshNow() {
        // SerumBridge.matrixRowsJSON: aux_source / invert ya plegados en su fila y monto lógico (sin el signo de INVERT).
        val json = withContext(Dispatchers.Default) {
            (try { SerumBridge.matrixRowsJSON() } catch (_: Throwable) { null }) ?: synth.readEngineModulations()
        } ?: return
        mxMerge(synth, json)?.let { rows = it }
    }

    fun touch() {
        holdUntil = System.currentTimeMillis() + 700L
    }

    fun refreshSoon() {
        scope.launch {
            delay(80)
            holdUntil = 0L
            refreshNow()
        }
    }

    LaunchedEffect(Unit) {
        // Fuentes y destinos reales del motor (osc_N_frame_spread, distortion_spread, lfo_N_fade_time…), no solo la lista fija.
        withContext(Dispatchers.Default) {
            engineSources = MxNative.names(synth.engine, "modulationSourceNames")
            engineDests = MxNative.names(synth.engine, "modulationDestinationNames")
                .filterNot { filterFormantYDestRegex.matches(it) || it.startsWith("modulation_") } // los modulation_N_* son los aux (van plegados en su fila)
        }
        refreshNow()
        while (true) {
            delay(1000)
            if (!synth.modEditing && System.currentTimeMillis() >= holdUntil) refreshNow()
        }
    }

    val sources = remember(rows, engineSources) {
        (if (engineSources.isNotEmpty()) engineSources else mxFallbackSources).plus(rows.map { it.source }).distinct()
    }
    val destinations = remember(rows, engineDests) {
        (if (engineDests.isNotEmpty()) engineDests else mxFallbackDestinations).plus(rows.map { it.destination }).distinct()
    }

    // Una fuente no puede conectarse a sí misma (p. ej. macro_control_1 -> macro_control_1).
    val addDestinations = remember(destinations, addSource) { destinations.filter { it != addSource } }

    val q = filter.trim().lowercase()
    val visible = if (q.isEmpty()) rows else rows.filter {
        it.source.lowercase().contains(q) || it.destination.lowercase().contains(q)
    }

    fun patch(key: String, f: (MxRow) -> MxRow) {
        rows = rows.map { if (it.key == key) f(it) else it }
    }

    /** modulation_<index+1>_<suffix> directo al motor. Solo si la fila está conectada. */
    fun sendCtl(row: MxRow, suffix: String, value: Float) {
        if (row.index < 0) return
        synth.engine.setParam("modulation_${row.index + 1}_$suffix", value)
    }

    /** BYPASS: setModulationBypass del wrapper (JNI) y, si no existe, el parámetro modulation_<n>_bypass. */
    fun sendBypass(row: MxRow, v: Boolean) {
        if (!MxNative.callFlag(synth.engine, "setModulationBypass", v, row.source, row.destination)) {
            sendCtl(row, "bypass", if (v) 1f else 0f)
        }
    }

    /** MORPH: setModulationPower(-1…1) del wrapper; el respaldo manda modulation_<n>_power = p × 10. */
    fun sendPower(row: MxRow, p: Float) {
        if (!MxNative.callFloat(synth.engine, "setModulationPower", p, row.source, row.destination)) {
            sendCtl(row, "power", p * 10f)
        }
    }

    /** AUX: SerumBridge.matrixSetAux(fuente, destino, aux) ("" = NONE; conserva la curva del aux). false = no se aplicó. */
    fun sendAux(row: MxRow, aux: String) {
        val ok = try { SerumBridge.matrixSetAux(row.source, row.destination, aux) } catch (_: Throwable) { false }
        if (ok) patch(row.key) { it.copy(aux = aux) }
    }

    /** INV: SerumBridge.matrixSetInvert(fuente, destino, invertir): el motor recibe el monto con el signo cambiado. */
    fun sendInvert(row: MxRow, v: Boolean) {
        patch(row.key) { it.copy(invert = v) }
        try { SerumBridge.matrixSetInvert(row.source, row.destination, v) } catch (_: Throwable) {}
    }

    Panel(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            // ── Cabecera: título · nº de conexiones · filtro · CLEAR ALL ──
            Row(
                Modifier
                    .fillMaxWidth()
                    .background(VC.bodyHeading)
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Txt("MODULATION MATRIX", size = 11f, color = VC.bodyText, weight = FontWeight.Black, letterSpacing = 1f)
                Spacer(Modifier.weight(1f))
                Txt(
                    "${rows.size} connections", size = 10f, color = VC.labelText,
                    weight = FontWeight.Medium, mono = true,
                )
                Box(
                    Modifier
                        .width(140.dp)
                        .clip(RoundedCornerShape(3.dp))
                        .background(VC.widgetBg)
                        .padding(horizontal = 8.dp, vertical = 5.dp),
                ) {
                    BasicTextField(
                        value = filter,
                        onValueChange = { filter = it },
                        singleLine = true,
                        textStyle = TextStyle(color = VC.bodyText, fontSize = 11.sp),
                        cursorBrush = SolidColor(VC.accent),
                        modifier = Modifier.fillMaxWidth(),
                        decorationBox = { inner ->
                            if (filter.isEmpty()) Txt("Filter…", size = 11f, color = VC.labelText, weight = FontWeight.Normal)
                            inner()
                        },
                    )
                }
                Chip(
                    text = if (confirmClear) "CONFIRM?" else "CLEAR ALL",
                    selected = confirmClear,
                    selectedBg = VC.rec,
                    selectedText = Color.White,
                    size = 8f, padH = 8.dp, padV = 6.dp,
                ) {
                    if (!confirmClear) {
                        confirmClear = true
                        scope.launch {
                            delay(3000)
                            confirmClear = false
                        }
                    } else {
                        confirmClear = false
                        for (r in rows) synth.removeMod(r.source, r.destination)
                        rows = emptyList()
                        refreshSoon()
                    }
                }
            }

            // ── Etiquetas de columna + lista (con scroll horizontal si el panel es angosto) ──
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                val contentWidth = maxWidth.coerceAtLeast(600.dp)
                Box(Modifier.fillMaxSize().horizontalScroll(rememberScrollState())) {
                    Column(Modifier.width(contentWidth).fillMaxHeight()) {
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .background(VC.headerBg)
                                .padding(horizontal = 14.dp, vertical = 5.dp),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            MxColLabel("BYP", Modifier.width(28.dp), TextAlign.Center)
                            MxColLabel("SOURCE", Modifier.width(100.dp), TextAlign.Start)
                            MxColLabel("±", Modifier.width(28.dp), TextAlign.Center)
                            MxColLabel("ST", Modifier.width(28.dp), TextAlign.Center)
                            MxColLabel("MORPH", Modifier.width(52.dp), TextAlign.Center)
                            MxColLabel("AMOUNT", Modifier.weight(1f), TextAlign.Center)
                            MxColLabel("DESTINATION", Modifier.weight(1f), TextAlign.Start)
                            MxColLabel("AUX", Modifier.width(84.dp), TextAlign.Center)
                            MxColLabel("INV", Modifier.width(28.dp), TextAlign.Center)
                            Spacer(Modifier.width(28.dp))
                        }

                        if (rows.isEmpty()) {
                            Box(Modifier.fillMaxWidth().padding(vertical = 28.dp), contentAlignment = Alignment.Center) {
                                Txt(
                                    "No modulation connections — add one below",
                                    size = 12f, color = VC.labelText, weight = FontWeight.Medium,
                                )
                            }
                        } else {
                            LazyColumn(
                                Modifier.weight(1f).fillMaxWidth(),
                                contentPadding = androidx.compose.foundation.layout.PaddingValues(8.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                items(visible, key = { it.key }) { row ->
                                    MxRowView(
                                        row = row,
                                        onBypass = {
                                            touch()
                                            val v = !row.bypass
                                            patch(row.key) { it.copy(bypass = v) }
                                            sendBypass(row, v)
                                            refreshSoon()
                                        },
                                        onBipolar = {
                                            touch()
                                            val v = !row.bipolar
                                            patch(row.key) { it.copy(bipolar = v) }
                                            if (!MxNative.callFlag(synth.engine, "setModulationBipolar", v, row.source, row.destination)) {
                                                sendCtl(row, "bipolar", if (v) 1f else 0f)
                                            }
                                            refreshSoon()
                                        },
                                        onStereo = {
                                            touch()
                                            val v = !row.stereo
                                            patch(row.key) { it.copy(stereo = v) }
                                            if (!MxNative.callFlag(synth.engine, "setModulationStereo", v, row.source, row.destination)) {
                                                sendCtl(row, "stereo", if (v) 1f else 0f)
                                            }
                                            refreshSoon()
                                        },
                                        onPower = { p ->
                                            touch()
                                            patch(row.key) { it.copy(power = p) }
                                            sendPower(row, p)
                                        },
                                        onAmount = { a ->
                                            touch()
                                            patch(row.key) { it.copy(amount = a) }
                                            synth.setModAmount(row.source, row.destination, a)
                                            if (row.invert) {
                                                // INVERT: el motor recibe el monto con el signo cambiado (matrixSetAmount lo aplica).
                                                val engineAmount = engineModAmount(a, row.destination, synth.modDistType(row.destination))
                                                try { SerumBridge.matrixSetAmount(row.source, row.destination, engineAmount) } catch (_: Throwable) {}
                                            }
                                        },
                                        onAmountEnd = { refreshSoon() },
                                        onAux = { a ->
                                            touch()
                                            sendAux(row, a)
                                            refreshSoon()
                                        },
                                        onInvert = {
                                            touch()
                                            sendInvert(row, !row.invert)
                                            refreshSoon()
                                        },
                                        onDelete = {
                                            touch()
                                            synth.removeMod(row.source, row.destination)
                                            rows = rows.filterNot { it.key == row.key }
                                            refreshSoon()
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // ── Barra de alta: SRC → DST  [ADD] ──
            Row(
                Modifier
                    .fillMaxWidth()
                    .background(VC.bodyHeading)
                    .padding(10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                MxPickerField("SRC", mxShort(addSource), Modifier.weight(1f)) { pickSource = true }
                Chevron(1, VC.labelText)
                MxPickerField("DST", mxShort(addDest), Modifier.weight(1f)) { pickDest = true }
                Txt(
                    "ADD", size = 11f, color = Color.Black, align = TextAlign.Center,
                    modifier = Modifier
                        .clip(RoundedCornerShape(4.dp))
                        .background(VC.modTeal)
                        .tap {
                            if (addSource != addDest) {
                                touch()
                                synth.setModAmount(addSource, addDest, 0.5f)
                                val exists = rows.any { it.source == addSource && it.destination == addDest }
                                if (!exists) rows = rows + MxRow(addSource, addDest, 0.5f)
                                refreshSoon()
                            }
                        }
                        .padding(horizontal = 14.dp, vertical = 8.dp),
                )
            }
        }
    }

    if (pickSource) {
        MxPickerDialog(
            "SOURCE", sources, addSource,
            {
                addSource = it
                if (addDest == it) addDest = destinations.firstOrNull { d -> d != it } ?: addDest
                pickSource = false
            },
        ) { pickSource = false }
    }
    if (pickDest) {
        MxPickerDialog("DESTINATION", addDestinations, addDest, { addDest = it; pickDest = false }) { pickDest = false }
    }
}

@Composable
private fun MxColLabel(text: String, modifier: Modifier, align: TextAlign) {
    Txt(text, size = 8f, color = VC.labelText, align = align, modifier = modifier)
}

@Composable
private fun MxPickerField(label: String, value: String, modifier: Modifier, onClick: () -> Unit) {
    Row(
        modifier
            .clip(RoundedCornerShape(4.dp))
            .background(VC.widgetBg)
            .tap(onClick)
            .padding(horizontal = 8.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Txt(label, size = 8f, color = VC.labelText)
        Txt(value, size = 10f, color = VC.bodyText, mono = true, modifier = Modifier.weight(1f))
        Chevron(3, VC.labelText)
    }
}

@Composable
private fun MxPickerDialog(
    title: String,
    items: List<String>,
    current: String,
    onPick: (String) -> Unit,
    label: (String) -> String = ::mxShort,
    onDismiss: () -> Unit,
) {
    var q by remember { mutableStateOf("") }
    val list = remember(q, items) {
        val s = q.trim().lowercase()
        if (s.isEmpty()) items else items.filter { it.lowercase().contains(s) }
    }
    Dialog(onDismissRequest = onDismiss) {
        val shape = RoundedCornerShape(5.dp)
        Column(
            Modifier
                .width(300.dp)
                .height(320.dp)
                .clip(shape)
                .background(VC.body)
                .border(1.dp, VC.panelEdge, shape),
        ) {
            MxSectionHeader(title)
            Box(
                Modifier
                    .fillMaxWidth()
                    .padding(8.dp)
                    .clip(RoundedCornerShape(3.dp))
                    .background(VC.widgetBg)
                    .padding(horizontal = 8.dp, vertical = 6.dp),
            ) {
                BasicTextField(
                    value = q,
                    onValueChange = { q = it },
                    singleLine = true,
                    textStyle = TextStyle(color = VC.bodyText, fontSize = 11.sp),
                    cursorBrush = SolidColor(VC.accent),
                    modifier = Modifier.fillMaxWidth(),
                    decorationBox = { inner ->
                        if (q.isEmpty()) Txt("Search…", size = 11f, color = VC.labelText, weight = FontWeight.Normal)
                        inner()
                    },
                )
            }
            LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
                items(list, key = { it }) { name ->
                    Txt(
                        text = label(name),
                        size = 10f,
                        color = if (name == current) VC.accent else VC.bodyText,
                        mono = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .tap { onPick(name) }
                            .padding(horizontal = 12.dp, vertical = 9.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun MxRowView(
    row: MxRow,
    onBypass: () -> Unit,
    onBipolar: () -> Unit,
    onStereo: () -> Unit,
    onPower: (Float) -> Unit,
    onAmount: (Float) -> Unit,
    onAmountEnd: () -> Unit,
    onAux: (String) -> Unit,
    onInvert: () -> Unit,
    onDelete: () -> Unit,
) {
    val shape = RoundedCornerShape(4.dp)
    var amountEdit by remember { mutableStateOf(false) }
    var auxPick by remember { mutableStateOf(false) }
    // El AUX no puede ser el destino de la propia fila (auto-conexión); si el motor trae otro, se conserva visible.
    val auxItems = remember(row.destination, row.aux) {
        val base = mxAuxSources.filter { it != row.destination }
        if (row.aux.isNotEmpty() && row.aux !in base) base + row.aux else base
    }
    Row(
        Modifier
            .fillMaxWidth()
            .alpha(if (row.bypass) 0.45f else 1f)
            .clip(shape)
            .background(VC.widgetBg)
            .border(1.dp, VC.panelEdge, shape)
            .padding(horizontal = 8.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        // Bypass (LED)
        Box(Modifier.width(28.dp).height(22.dp).tap(onBypass), contentAlignment = Alignment.Center) {
            Box(
                Modifier
                    .size(10.dp)
                    .clip(CircleShape)
                    .background(if (row.bypass) VC.powerOff else VC.modTeal)
            )
        }

        Txt(
            mxShort(row.source), size = 10f, color = VC.modTeal, weight = FontWeight.SemiBold, mono = true,
            modifier = Modifier.width(100.dp),
        )

        // Bipolar
        Txt(
            "±", size = 12f, color = if (row.bipolar) Color.Black else VC.labelText, align = TextAlign.Center,
            modifier = Modifier
                .width(28.dp)
                .clip(RoundedCornerShape(3.dp))
                .background(if (row.bipolar) VC.modTeal else VC.bodyHeading)
                .tap(onBipolar)
                .padding(vertical = 3.dp),
        )

        // Stereo
        Txt(
            "ST", size = 9f, color = if (row.stereo) Color.Black else VC.labelText, align = TextAlign.Center,
            modifier = Modifier
                .width(28.dp)
                .clip(RoundedCornerShape(3.dp))
                .background(if (row.stereo) VC.accent else VC.bodyHeading)
                .tap(onStereo)
                .padding(vertical = 5.dp),
        )

        // Morph / power (curva)
        Box(Modifier.width(52.dp), contentAlignment = Alignment.Center) {
            VitalKnob(
                label = "",
                value = ((row.power + 1f) * 0.5f).coerceIn(0f, 1f),
                onValueChange = { v -> onPower((v * 2f - 1f).coerceIn(-1f, 1f)) },
                size = 28.dp,
                color = VC.gold,
                real = KnobReal.linear(-100f, 100f, "%", 0),
                showsValue = true,
            )
        }

        // Amount (-100 % … +100 %)
        Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(2.dp)) {
            MxAmountSlider(row.amount, onAmount, onAmountEnd, onExact = { amountEdit = true })
            Txt(
                mxPercent(row.amount), size = 9f, color = VC.labelText, weight = FontWeight.Medium, mono = true,
                modifier = Modifier.pointerInput(Unit) { detectTapGestures(onDoubleTap = { amountEdit = true }) },
            )
        }

        Txt(
            mxShort(row.destination), size = 10f, color = VC.accent, weight = FontWeight.SemiBold, mono = true,
            modifier = Modifier.weight(1f),
        )

        // Fuente auxiliar (AUX)
        Txt(
            mxAuxLabel(row.aux), size = 8f,
            color = if (row.aux.isEmpty()) VC.labelText else Color.Black,
            weight = FontWeight.SemiBold, mono = true, align = TextAlign.Center,
            modifier = Modifier
                .width(84.dp)
                .clip(RoundedCornerShape(3.dp))
                .background(if (row.aux.isEmpty()) VC.bodyHeading else VC.gold)
                .tap { auxPick = true }
                .padding(vertical = 5.dp),
        )

        // Inversión (INV)
        Txt(
            "INV", size = 8f, color = if (row.invert) Color.Black else VC.labelText, align = TextAlign.Center,
            modifier = Modifier
                .width(28.dp)
                .clip(RoundedCornerShape(3.dp))
                .background(if (row.invert) VC.accent else VC.bodyHeading)
                .tap(onInvert)
                .padding(vertical = 5.dp),
        )

        // Eliminar fila
        Box(
            Modifier
                .size(28.dp, 22.dp)
                .clip(RoundedCornerShape(3.dp))
                .background(VC.bodyHeading)
                .tap(onDelete),
            contentAlignment = Alignment.Center,
        ) { Txt("✕", size = 10f, color = VC.labelText) }
    }
    if (amountEdit) {
        ExactValueDialog(
            title = "AMOUNT · ${mxShort(row.source)} → ${mxShort(row.destination)}",
            unit = "%", lo = -100f, hi = 100f, decimals = 0,
            initial = row.amount * 100f,
            hint = "Monto de la modulación (-100…+100 %).",
            onApply = { onAmount((it / 100f).coerceIn(-1f, 1f)); onAmountEnd() },
            onDismiss = { amountEdit = false },
        )
    }
    if (auxPick) {
        MxPickerDialog(
            "AUX · ${mxShort(row.source)} → ${mxShort(row.destination)}", auxItems, row.aux,
            { onAux(it); auxPick = false },
            label = ::mxAuxLabel,
        ) { auxPick = false }
    }
}

/** Deslizador bipolar -1…1 con marca en el centro. Cerca de 0 se ajusta a 0 exacto. */
@Composable
private fun MxAmountSlider(amount: Float, onChange: (Float) -> Unit, onEnd: () -> Unit, onExact: () -> Unit) {
    val synth = LocalSynth.current
    fun toAmount(x: Float, w: Float): Float {
        val v = ((x / w.coerceAtLeast(1f)) * 2f - 1f).coerceIn(-1f, 1f)
        return if (abs(v) < 0.02f) 0f else v
    }
    Canvas(
        Modifier
            .fillMaxWidth()
            .height(18.dp)
            .pointerInput(Unit) {
                detectTapGestures(
                    onDoubleTap = { onExact() },
                    onTap = { pos ->
                        onChange(toAmount(pos.x, size.width.toFloat()))
                        onEnd()
                    },
                )
            }
            .pointerInput(Unit) {
                detectHorizontalDragGestures(
                    onDragStart = { synth.beginModEdit() },
                    onDragEnd = { synth.endModEdit(); onEnd() },
                    onDragCancel = { synth.endModEdit(); onEnd() },
                ) { change, _ ->
                    change.consume()
                    onChange(toAmount(change.position.x, size.width.toFloat()))
                }
            }
    ) {
        val w = size.width
        val cy = size.height / 2f
        val pad = 6.dp.toPx()
        val usable = w - pad * 2f
        val cx = pad + usable / 2f
        val tx = pad + (amount.coerceIn(-1f, 1f) * 0.5f + 0.5f) * usable
        drawLine(VC.powerOff, Offset(pad, cy), Offset(w - pad, cy), strokeWidth = 2.dp.toPx(), cap = StrokeCap.Round)
        drawLine(VC.modTeal, Offset(cx, cy), Offset(tx, cy), strokeWidth = 2.dp.toPx(), cap = StrokeCap.Round)
        drawLine(VC.labelText, Offset(cx, cy - 5.dp.toPx()), Offset(cx, cy + 5.dp.toPx()), strokeWidth = 1.dp.toPx())
        drawCircle(VC.modTeal, radius = 5.dp.toPx(), center = Offset(tx, cy))
    }
}

// ═════════════════════════════════════════════════════════════════════
//  ADVANCED
// ═════════════════════════════════════════════════════════════════════

/** [lo]…[hi] = rango lineal UI 0..1 → motor; [cap] = tope del valor crudo (wave_frame llega a 255 como en mapping.py). */
private class AdvSpec(val name: String, val lo: Float, val hi: Float, val def: Float, val cap: Float = hi)

private val ADV_SPECS: Map<String, AdvSpec> = buildList {
    for (n in 1..3) {
        fun k(s: String) = "osc_${n}_$s"
        add(AdvSpec(k("wave_frame"), 0f, 256f, 0f, 255f))
        add(AdvSpec(k("spectral_morph_amount"), 0f, 1f, 0.5f))
        add(AdvSpec(k("unison_detune"), 0f, 10f, 0.25f))
        add(AdvSpec(k("stereo_spread"), 0f, 1f, 1f))
        add(AdvSpec(k("phase"), 0f, 1f, 0.5f))
        add(AdvSpec(k("random_phase"), 0f, 1f, 1f))
        add(AdvSpec(k("unison_blend"), 0f, 1f, 0.8f))
        add(AdvSpec(k("detune_power"), -5f, 5f, 0.65f))
        add(AdvSpec(k("detune_range"), 0f, 48f, 2f / 48f))
        // mapping.py: frame_spread = Uni WTPos × 1.28 (0…128 frames); distortion_spread = Uni Warp / 200 (±0.5).
        add(AdvSpec(k("frame_spread"), 0f, 128f, 0f))
        add(AdvSpec(k("distortion_spread"), -0.5f, 0.5f, 0.5f))
    }
    add(AdvSpec("portamento_time", -10f, 4f, 0f))
    add(AdvSpec("voice_tune", -1f, 1f, 0.5f))
    add(AdvSpec("pitch_bend_range", 0f, 48f, 2f / 48f))
}.associateBy { it.name }

/** Segundos de glide para un valor de UI 0..1: el motor guarda log2(s) en -10…4 (portamento_time), es decir 2^x segundos. */
private fun advGlideSeconds(ui: Float): Float = 2f.pow(-10f + 14f * ui.coerceIn(0f, 1f))

private fun advGlideText(sec: Float): String =
    if (sec < 1f) String.format(Locale.US, "%.1f ms", sec * 1000f) else String.format(Locale.US, "%.2f s", sec)

/** Unidad real de cada parámetro de Advanced: lo que se lee debajo del knob y lo que se escribe con doble tap. */
private fun advRealFor(spec: AdvSpec): KnobReal {
    val key = Regex("^osc_\\d_").replace(spec.name, "")
    return when {
        spec.name == "portamento_time" -> KnobReal(
            2f.pow(-10f), 2f.pow(4f), "s", 3, null,
            { advGlideSeconds(it) },
            { ((ln(it.coerceAtLeast(1e-6f)) / ln(2f) + 10f) / 14f).coerceIn(0f, 1f) },
            ::advGlideText,
        )
        spec.name == "voice_tune" -> KnobReal.linear(-100f, 100f, "ct", 0)          // voice_tune −1…1 st = ±100 cents
        spec.name == "pitch_bend_range" -> KnobReal(                              // kIndexed 0…48: semitonos enteros
            0f, 48f, "st", 0, null,
            { (it.coerceIn(0f, 1f) * 48f).roundToInt().toFloat() },
            { (it.roundToInt() / 48f).coerceIn(0f, 1f) },
        )
        key == "unison_detune" -> KnobReal(                                         // kQuadratic: Vital muestra valor² en % (0…100 %)
            0f, 100f, "%", 1, null,
            { val r = spec.lo + it.coerceIn(0f, 1f) * (spec.hi - spec.lo); r * r },
            { ((kotlin.math.sqrt(it.coerceAtLeast(0f)) - spec.lo) / (spec.hi - spec.lo)).coerceIn(0f, 1f) },
        )
        key == "wave_frame" -> KnobReal(                                           // UI × 256, tope 255
            spec.lo, spec.cap, "", 0, null,
            { (spec.lo + it.coerceIn(0f, 1f) * (spec.hi - spec.lo)).coerceAtMost(spec.cap) },
            { ((it - spec.lo) / (spec.hi - spec.lo)).coerceIn(0f, 1f) },
        )
        key == "detune_range" -> KnobReal.linear(spec.lo, spec.hi, "st", 1)
        key == "phase" -> KnobReal.linear(0f, 360f, "°", 0)
        key == "frame_spread" -> KnobReal.percent()                                 // Uni WT Pos 0…100 % (= 0…128 frames)
        key == "distortion_spread" -> KnobReal.linear(-100f, 100f, "%", 0)         // Uni Warp ±100 % (= ±0.5)
        key == "spectral_morph_amount" || key == "stereo_spread" || key == "random_phase" || key == "unison_blend" ->
            KnobReal.percent()
        else -> KnobReal.linear(spec.lo, spec.hi, "", 2)                            // unison_detune 0…10, detune_power -5…5
    }
}

private val ADV_REALS: Map<String, KnobReal> = ADV_SPECS.mapValues { advRealFor(it.value) }

private val advSpectralMorphNames = listOf(
    "NONE", "VOC", "FORM", "HARM", "INH", "SMEAR", "RAND", "LP", "HP", "DISP", "SHEP", "SKEW",
)
private val advStackStyleNames = listOf(
    "UNISON", "DROP 12", "DROP 24", "OCT", "2x OCT", "POWER", "2x PWR", "MAJOR", "MINOR", "HARM", "ODD",
)
private val advPriorityNames = listOf("NEWEST", "OLDEST", "HIGHEST", "LOWEST", "ROUND ROBIN")
private val advOversamplingNames = listOf("1×", "2×", "4×", "8×")

private val ADV_INT_PARAMS = buildList {
    for (n in 1..3) {
        add("osc_${n}_unison_voices"); add("osc_${n}_spectral_morph_type"); add("osc_${n}_stack_style")
        add("osc_${n}_midi_track"); add("osc_${n}_smooth_interpolation")
    }
    addAll(listOf("polyphony", "legato", "portamento_force", "portamento_scale", "voice_priority", "voice_transpose", "oversampling", "mpe_enabled"))
}

/** Lee los valores del motor para pintar el estado real. Si el motor aún no arrancó no toca nada. */
private fun SynthState.seedAdvFromEngine() {
    val e = engine
    if (e.getParam("polyphony") + e.getParam("pitch_bend_range") == 0f) return
    for (spec in ADV_SPECS.values) {
        val raw = e.getParam(spec.name)
        setUi(spec.name, ((raw - spec.lo) / (spec.hi - spec.lo)).coerceIn(0f, 1f))
    }
    for (name in ADV_INT_PARAMS) setUi(name, e.getParam(name))
}

/** Perilla con rango lineal (UI 0..1 ↔ valor del motor). */
@Composable
private fun AdvKnob(
    label: String,
    param: String,
    color: Color = VC.accent,
    size: Dp = 34.dp,
    modDest: String? = null,
) {
    val synth = LocalSynth.current
    val spec = ADV_SPECS.getValue(param)
    val ui = synth.f(param, spec.def)
    VitalKnob(
        label = label,
        value = ui,
        onValueChange = { v ->
            val c = v.coerceIn(0f, 1f)
            val raw = (spec.lo + c * (spec.hi - spec.lo)).coerceAtMost(spec.cap)
            if (param == "pitch_bend_range") { // parámetro indexado: solo semitonos enteros
                val n = raw.roundToInt().toFloat()
                synth.setF(param, n / (spec.hi - spec.lo), n)
            } else {
                synth.setF(param, c, raw)
            }
        },
        size = size,
        color = color,
        modDestination = modDest,
        real = ADV_REALS.getValue(param),
        showsValue = true,
    )
}

/** Edición numérica exacta (doble tap sobre el valor) de un stepper entero: [lo]…[hi]. */
private class AdvExact(val lo: Int, val hi: Int, val value: Int, val onApply: (Int) -> Unit)

@Composable
private fun AdvStepper(
    label: String, text: String, onMinus: () -> Unit, onPlus: () -> Unit, textWidth: Dp = 34.dp,
    exact: AdvExact? = null,
) {
    var editOpen by remember { mutableStateOf(false) }
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        val editTap = Modifier.pointerInput(Unit) { detectTapGestures(onDoubleTap = { if (exact != null) editOpen = true }) }
        Txt(label, size = 8f, color = VC.labelText, weight = FontWeight.Normal, modifier = editTap)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Box(
                Modifier.size(22.dp).clip(RoundedCornerShape(3.dp)).background(VC.bodyHeading).tap(onMinus),
                contentAlignment = Alignment.Center,
            ) { Txt("−", size = 12f, color = VC.bodyText) }
            Txt(text, size = 12f, color = VC.bodyText, mono = true, align = TextAlign.Center, modifier = Modifier.width(textWidth).then(editTap))
            Box(
                Modifier.size(22.dp).clip(RoundedCornerShape(3.dp)).background(VC.bodyHeading).tap(onPlus),
                contentAlignment = Alignment.Center,
            ) { Txt("+", size = 12f, color = VC.bodyText) }
        }
    }
    if (editOpen && exact != null) {
        ExactValueDialog(
            title = label, unit = "", lo = exact.lo.toFloat(), hi = exact.hi.toFloat(), decimals = 0,
            initial = exact.value.toFloat(),
            onApply = { exact.onApply(it.roundToInt().coerceIn(exact.lo, exact.hi)) },
            onDismiss = { editOpen = false },
        )
    }
}

@Composable
private fun AdvToggle(label: String, on: Boolean, color: Color = VC.accent, onToggle: () -> Unit) {
    Chip(label, selected = on, selectedBg = color, size = 10f, padH = 10.dp, padV = 8.dp, onClick = onToggle)
}

/** Selector con flechas (STACK, spectral morph type…). */
@Composable
private fun AdvBrowser(label: String, names: List<String>, selected: Int, color: Color, onSelect: (Int) -> Unit) {
    val cur = selected.coerceIn(0, names.size - 1)
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        KnobLabel(label)
        Row(
            Modifier.clip(RoundedCornerShape(3.dp)).background(VC.widgetBg),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.size(20.dp, 24.dp).tap { onSelect(max(0, cur - 1)) }, contentAlignment = Alignment.Center) {
                Chevron(0, VC.labelText)
            }
            Txt(names[cur], size = 9f, color = color, align = TextAlign.Center, modifier = Modifier.width(52.dp))
            Box(Modifier.size(20.dp, 24.dp).tap { onSelect(kotlin.math.min(names.size - 1, cur + 1)) }, contentAlignment = Alignment.Center) {
                Chevron(1, VC.labelText)
            }
        }
    }
}

@Composable
fun AdvancedTabFull() {
    val synth = LocalSynth.current
    LaunchedEffect(Unit) { synth.seedAdvFromEngine() }

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(5.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        VoiceSettingsCard()
        for (n in 1..3) OscAdvancedCard(n)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            OversamplingCard(Modifier.weight(1f))
            MpeCard(Modifier.weight(1f))
        }
    }
}

// ───────────────────────── VOICE SETTINGS ─────────────────────────

@Composable
private fun VoiceSettingsCard() {
    val s = LocalSynth.current
    val poly = s.i("polyphony", 16).coerceIn(1, 32)
    val legato = s.b("legato")
    val alwaysGlide = s.b("portamento_force")
    val glideScaled = s.b("portamento_scale")
    val priority = s.i("voice_priority", 4).coerceIn(0, advPriorityNames.size - 1)
    val octave = (s.f("voice_transpose", 0f) / 12f).roundToInt().coerceIn(-4, 4)
    val glide = s.f("portamento_time", 0f)
    val tune = s.f("voice_tune", 0.5f)
    val cents = (tune * 2f - 1f) * 100f

    fun setPoly(v: Int) {
        val c = v.coerceIn(1, 32)
        if (c > 1) s.setUi("poly_prev", c.toFloat())
        s.setI("polyphony", c)
    }

    Panel(Modifier.fillMaxWidth()) {
        Column {
            MxSectionHeader("VOICE SETTINGS")
            Row(
                Modifier
                    .horizontalScroll(rememberScrollState())
                    .padding(12.dp),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalAlignment = Alignment.Top,
            ) {
                // MONO: polyphony = 1f (otra pulsación restaura la polifonía anterior)
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Txt("QUICK", size = 8f, color = VC.labelText, weight = FontWeight.Normal)
                    AdvToggle("MONO", poly == 1, VC.gold) {
                        if (poly == 1) setPoly(s.f("poly_prev", 8f).roundToInt().coerceAtLeast(2))
                        else {
                            s.setUi("poly_prev", poly.toFloat())
                            s.setI("polyphony", 1)
                        }
                    }
                }

                AdvStepper("POLYPHONY", "$poly", { setPoly(poly - 1) }, { setPoly(poly + 1) }, 28.dp, AdvExact(1, 32, poly) { setPoly(it) })

                // PRIORITY
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Txt("PRIORITY", size = 8f, color = VC.labelText, weight = FontWeight.Normal)
                    Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                        advPriorityNames.forEachIndexed { idx, name ->
                            Chip(name, selected = priority == idx, selectedBg = VC.accent, size = 8f, padH = 6.dp, padV = 7.dp) {
                                s.setI("voice_priority", idx)
                            }
                        }
                    }
                }

                // LEGATO (independiente de la polifonía)
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Txt("LEGATO", size = 8f, color = VC.labelText, weight = FontWeight.Normal)
                    AdvToggle(if (legato) "ON" else "OFF", legato) { s.setB("legato", !legato) }
                }

                VitalKnob(
                    label = "GLIDE",
                    value = glide,
                    onValueChange = { v -> val c = v.coerceIn(0f, 1f); s.setF("portamento_time", c, -10f + 14f * c) },
                    size = 34.dp, color = VC.accent, modDestination = "portamento_time",
                    real = ADV_REALS.getValue("portamento_time"), showsValue = true,
                )

                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Txt("ALWAYS GLIDE", size = 8f, color = VC.labelText, weight = FontWeight.Normal)
                    AdvToggle(if (alwaysGlide) "ON" else "OFF", alwaysGlide) { s.setB("portamento_force", !alwaysGlide) }
                }

                // portamento_scale (mapping.py: porta_scaled): el tiempo de glide crece con la distancia entre notas.
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Txt("SCALED GLIDE", size = 8f, color = VC.labelText, weight = FontWeight.Normal)
                    AdvToggle(if (glideScaled) "ON" else "OFF", glideScaled) { s.setB("portamento_scale", !glideScaled) }
                }

                // OCTAVE = voice_transpose en pasos de 12 semitonos (−4…+4)
                AdvStepper(
                    "OCTAVE", if (octave > 0) "+$octave" else "$octave",
                    { s.setF("voice_transpose", ((octave - 1).coerceIn(-4, 4) * 12).toFloat()) },
                    { s.setF("voice_transpose", ((octave + 1).coerceIn(-4, 4) * 12).toFloat()) },
                    30.dp,
                    AdvExact(-4, 4, octave) { s.setF("voice_transpose", (it.coerceIn(-4, 4) * 12).toFloat()) },
                )

                // TUNING = voice_tune −1…1 (±100 cents)
                VitalKnob(
                    label = "TUNING",
                    value = tune,
                    onValueChange = { v -> val c = v.coerceIn(0f, 1f); s.setF("voice_tune", c, c * 2f - 1f) },
                    size = 34.dp, color = VC.gold,
                    valueText = String.format(Locale.US, "%+.0f ct", cents),
                    real = ADV_REALS.getValue("voice_tune"), showsValue = true,
                )

                // PITCH BEND RANGE 0…48 st
                AdvKnob("PB RANGE", "pitch_bend_range", VC.gold)
            }
        }
    }
}

// ───────────────────────── OSC n ADVANCED ─────────────────────────

@Composable
private fun OscAdvancedCard(n: Int) {
    val s = LocalSynth.current
    fun k(suffix: String) = "osc_${n}_$suffix"
    val voices = s.i(k("unison_voices"), 1).coerceIn(1, 16)
    val noteTrack = s.b(k("midi_track"), true)
    val hiRes = s.b(k("smooth_interpolation"))

    Panel(Modifier.fillMaxWidth()) {
        Column {
            MxSectionHeader("OSC $n ADVANCED")
            Row(
                Modifier
                    .horizontalScroll(rememberScrollState())
                    .padding(12.dp),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalAlignment = Alignment.Top,
            ) {
                AdvKnob("WAVE FRAME", k("wave_frame"), VC.modTeal, modDest = k("wave_frame"))

                // SPECTRAL MORPH: tipo + cantidad
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    AdvBrowser("SPECTRAL MORPH", advSpectralMorphNames, s.i(k("spectral_morph_type")), VC.modTeal) {
                        s.setI(k("spectral_morph_type"), it)
                    }
                    AdvKnob("AMOUNT", k("spectral_morph_amount"), VC.modTeal, modDest = k("spectral_morph_amount"))
                }

                AdvStepper(
                    "UNISON VOICES", "$voices",
                    { s.setI(k("unison_voices"), (voices - 1).coerceAtLeast(1)) },
                    { s.setI(k("unison_voices"), (voices + 1).coerceAtMost(16)) },
                    28.dp,
                    AdvExact(1, 16, voices) { s.setI(k("unison_voices"), it.coerceIn(1, 16)) },
                )

                AdvKnob("DETUNE", k("unison_detune"), modDest = k("unison_detune"))
                AdvKnob("DETUNE PWR", k("detune_power"), modDest = k("detune_power"))
                AdvKnob("DET RANGE", k("detune_range"), modDest = k("detune_range"))

                AdvKnob("UNI BLEND", k("unison_blend"), modDest = k("unison_blend"))

                AdvKnob("ST SPREAD", k("stereo_spread"), modDest = k("stereo_spread"))

                AdvKnob("UNI WT POS", k("frame_spread"), VC.modTeal, modDest = k("frame_spread"))
                AdvKnob("UNI WARP", k("distortion_spread"), VC.gold, modDest = k("distortion_spread"))
                AdvKnob("PHASE", k("phase"), modDest = k("phase"))
                AdvKnob("RND PHASE", k("random_phase"), VC.modTeal, modDest = k("random_phase"))

                AdvBrowser("STACK", advStackStyleNames, s.i(k("stack_style")), VC.accent) { s.setI(k("stack_style"), it) }

                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Txt("NOTE TRACK", size = 8f, color = VC.labelText, weight = FontWeight.Normal)
                    AdvToggle(if (noteTrack) "ON" else "OFF", noteTrack, VC.modTeal) { s.setB(k("midi_track"), !noteTrack) }
                }
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Txt("HI-RES", size = 8f, color = VC.labelText, weight = FontWeight.Normal)
                    AdvToggle(if (hiRes) "ON" else "OFF", hiRes, VC.modTeal) { s.setB(k("smooth_interpolation"), !hiRes) }
                }
            }
        }
    }
}

// ───────────────────────── OVERSAMPLING / MPE ─────────────────────────

@Composable
private fun OversamplingCard(modifier: Modifier) {
    val s = LocalSynth.current
    val os = s.i("oversampling", 1).coerceIn(0, 3)
    Panel(modifier) {
        Column {
            MxSectionHeader("OVERSAMPLING")
            Row(Modifier.padding(12.dp), horizontalArrangement = Arrangement.spacedBy(2.dp), verticalAlignment = Alignment.CenterVertically) {
                advOversamplingNames.forEachIndexed { idx, label ->
                    Chip(
                        label, selected = os == idx, selectedBg = VC.accent, size = 10f,
                        modifier = Modifier.width(36.dp), padH = 0.dp, padV = 7.dp,
                    ) { s.setI("oversampling", idx) }
                }
            }
        }
    }
}

@Composable
private fun MpeCard(modifier: Modifier) {
    val s = LocalSynth.current
    val on = s.b("mpe_enabled")
    Panel(modifier) {
        Column {
            MxSectionHeader("MPE")
            Row(Modifier.padding(12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                AdvToggle(if (on) "ON" else "OFF", on) { s.setB("mpe_enabled", !on) }
                Txt("MPE ENABLED", size = 8f, color = VC.labelText, weight = FontWeight.Normal)
            }
        }
    }
}
