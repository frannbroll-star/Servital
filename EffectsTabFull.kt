package com.vitalsynth

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import java.util.Locale
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/* ═════════════════════════════════════════════════════════════════════
 *  EffectsTabFull.kt — port 1:1 de la pestaña EFFECTS de iOS
 *    · VitalAU/AUEffectsInterfaceView.swift
 *    · Vital Synth/EffectsInterfaceView.swift   (compresor multibanda)
 *    · AUEffectsExtraPanel (VitalAUComponents.swift): DELAY TEMPO, FLANGER / PHASER,
 *      COMPRESSOR MODE y DISTORTION FILTER
 *  + tarjeta independiente "OTT" (compresor multibanda de Vital en modo OTT).
 *
 *  Datos tomados del código fuente de Vital (src.zip): synth_strings.h (nombres), synth_parameters.cpp
 *  (rangos / escalas / unidades), distortion.h/.cpp (curva de transferencia), shaders.cpp
 *  (kDigitalFilterResponseVertexShader) y las secciones *_section.cpp (controles y etiquetas).
 *
 *  Uso (MainActivity, pestaña EFFECTS, dentro de CompositionLocalProvider(LocalSynth …)):
 *      1 -> EffectsTabFull()
 *
 *  Contrato de valores (el mismo que VoiceCards.kt):
 *    · SynthState guarda el valor de UI (normalizado 0..1) bajo el nombre del parámetro de Vital
 *      y al motor se envía el valor convertido (igual que VitalAUViewModel en iOS).
 *    · Los parámetros por banda del compresor (umbral dB, ratio, ganancia dB) se guardan y envían RAW.
 * ═════════════════════════════════════════════════════════════════════ */

// ───────────────────────── IDs de efectos (orden de constants::Effect de Vital) ─────────────────────────

enum class VitalEffectID(val title: String, val shortTitle: String, val color: Color, val onParam: String) {
    CHORUS("CHORUS", "CHO", Color(0xFFAA88FF), "chorus_on"),
    COMPRESSOR("COMPRESSOR", "CMP", Color(0xFF1DC8BE), "compressor_on"),
    DELAY("DELAY", "DLY", Color(0xFFFF78B4), "delay_on"),
    DISTORTION("DISTORTION", "DST", Color(0xFFFF5050), "distortion_on"),
    EQ("EQ", "EQ", Color(0xFFF0E6C8), "eq_on"),
    FILTER_FX("FILTER", "FLT", Color(0xFFFFA03C), "filter_fx_on"),
    FLANGER("FLANGER", "FLA", Color(0xFFFFDC50), "flanger_on"),
    PHASER("PHASER", "PHA", Color(0xFF50DCFF), "phaser_on"),
    REVERB("REVERB", "RVB", Color(0xFF8C78FF), "reverb_on"),
}

private val FX_ALL_MASK = (1 shl VitalEffectID.values().size) - 1

private val fxTempoNames = listOf(
    "FRZ", "32/1", "16/1", "8/1", "4/1", "2/1", "1/1", "1/2", "1/4", "1/8", "1/16", "1/32", "1/64",
)
// strings::kDistortionFilterOrderNames / kCompressorBandShortNames / kDistortionTypeShortNames / ...
private val fxDistortionFilterOrderNames = listOf("NONE", "PRE", "POST")
private val fxCompressorModeNames = listOf("MULTIBAND", "LOW BAND", "HIGH BAND", "SINGLE")
private val fxDistortionTypeNames = listOf(
    "SOFT CLIP", "HARD CLIP", "LIN FOLD", "SINE FOLD", "BIT CRUSH", "DOWN SAMP",
    "TUBE", "DIODE 1", "DIODE 2", "ZERO-SQR", "ASYM", "POWER", "RECTIFY",
)
private val fxDelayStyleNames = listOf("MONO", "STEREO", "PING PONG", "MID PING PONG")
private val fxSyncNames = listOf("SECONDS", "TEMPO", "DOTTED", "TRIPLETS") // kFrequencySyncNames (0..3)
private val fxFilterModelNames = listOf("ANALOG", "DIRTY", "LADDER", "DIGITAL", "DIODE", "FORMANT", "COMB", "PHASER")
private val fxFilterStyleNames = listOf("12DB", "24DB", "NOTCH BLEND", "NOTCH SPREAD", "B/P/N")
private val fxDiodeStyleNames = listOf("LOW SHELF", "LOW CUT")
private val fxCombStyleNames = listOf(
    "LOW HIGH COMB", "LOW HIGH FLANGE+", "LOW HIGH FLANGE-",
    "BAND SPREAD COMB", "BAND SPREAD FLANGE+", "BAND SPREAD FLANGE-",
)
private val fxEqLowModeNames = listOf("SHELF", "HIGH PASS")
private val fxEqBandModeNames = listOf("SHELF", "NOTCH")
private val fxEqHighModeNames = listOf("SHELF", "LOW PASS")
private val fxReverbModeNames = listOf("HALL", "PLATE")
private val fxReverbColorNames = listOf("1970s", "1980s", "NOW")

/** getNumStyles() de filter_section.cpp. */
private fun fxFilterStyleCount(model: Int): Int = when (model) {
    0, 1, 2, 3 -> 5
    4 -> 2
    5 -> 2
    6 -> 6
    7 -> 2
    else -> 0
}

/** getStyleName() de filter_section.cpp. */
private fun fxFilterStyleName(model: Int, style: Int): String = when (model) {
    0, 1, 2, 3 -> fxFilterStyleNames.getOrElse(style) { "" }
    4 -> fxDiodeStyleNames.getOrElse(style) { "" }
    5 -> if (style == 2) "THE MOUTH" else if (style == 1) "AIUO" else "AOIE"
    6 -> fxCombStyleNames.getOrElse(style) { "" }
    7 -> if (style != 0) "NEGATIVE" else "POSITIVE"
    else -> ""
}

// ───────────────────────── Especificación de parámetros (UI 0..1 ↔ valor del motor) ─────────────────────────

private enum class FxScale { LIN, QUAD, EXP }

/**
 * lo/hi/def  : rango del motor (ValueDetails min/max) y valor por defecto de UI (0..1).
 * scale/units/mult/invert/hz : cómo muestra Vital el valor (SynthSlider::getAdjustedValue + display_units).
 *   hz = true -> visualización alternativa en Hz de los cutoffs en semitonos (setSliderHasHzAlternateDisplay).
 */
private class FxSpec(
    val name: String, val lo: Float, val hi: Float, val def: Float,
    val scale: FxScale = FxScale.LIN,
    val units: String = "",
    val mult: Float = 1f,
    val invert: Boolean = false,
    val hz: Boolean = false,
)

private val FX_SPECS: Map<String, FxSpec> = listOf(
    // CHORUS
    FxSpec("chorus_dry_wet", 0f, 1f, 0f, units = "%", mult = 100f),
    FxSpec("chorus_feedback", -0.95f, 0.95f, 0.5f, units = "%", mult = 100f),
    FxSpec("chorus_mod_depth", 0f, 1f, 0.5f, units = "%", mult = 100f),
    FxSpec("chorus_frequency", -6f, 3f, 0.333f, FxScale.EXP, " secs", invert = true),
    FxSpec("chorus_cutoff", 8f, 136f, 0.40625f, hz = true),
    FxSpec("chorus_spread", 0f, 1f, 1f, units = "%", mult = 100f),
    FxSpec("chorus_delay_1", -10f, -5.64386f, 0.229556f, FxScale.EXP, "ms", 1000f),
    FxSpec("chorus_delay_2", -10f, -5.64386f, 0.688667f, FxScale.EXP, " ms", 1000f),
    // COMPRESSOR
    FxSpec("compressor_mix", 0f, 1f, 1f, units = "%", mult = 100f),
    FxSpec("compressor_attack", 0f, 1f, 0.5f, units = "%", mult = 100f),
    FxSpec("compressor_release", 0f, 1f, 0.5f, units = "%", mult = 100f),
    // DELAY
    FxSpec("delay_dry_wet", 0f, 1f, 0f, units = "%", mult = 100f),
    FxSpec("delay_feedback", -1f, 1f, 0.5f, units = "%", mult = 100f),
    FxSpec("delay_frequency", -2f, 9f, 0.3636f, FxScale.EXP, " secs", invert = true),
    FxSpec("delay_aux_frequency", -2f, 9f, 0.3636f, FxScale.EXP, " secs", invert = true),
    FxSpec("delay_filter_cutoff", 8f, 136f, 0.40625f, hz = true),
    FxSpec("delay_filter_spread", 0f, 1f, 1f, units = "%", mult = 100f),
    // DISTORTION
    FxSpec("distortion_mix", 0f, 1f, 0f, units = "%", mult = 100f),
    FxSpec("distortion_drive", -30f, 30f, 0.5f, units = " dB"),
    FxSpec("distortion_filter_cutoff", 8f, 136f, 0.5625f, hz = true),
    FxSpec("distortion_filter_resonance", 0f, 1f, 0.5f, units = "%", mult = 100f),
    FxSpec("distortion_filter_blend", 0f, 2f, 0f, units = "%", mult = 50f),   // 0..2 (LP→BP→HP) = 0..100 %
    // EQ
    FxSpec("eq_low_cutoff", 8f, 136f, 0.25f, hz = true),
    FxSpec("eq_low_gain", -15f, 15f, 0.5f, units = " dB"),
    FxSpec("eq_low_resonance", 0f, 1f, 0.3163f, FxScale.QUAD, "%", 100f),
    FxSpec("eq_band_cutoff", 8f, 136f, 0.5625f, hz = true),
    FxSpec("eq_band_gain", -15f, 15f, 0.5f, units = " dB"),
    FxSpec("eq_band_resonance", 0f, 1f, 0.4473f, FxScale.QUAD, "%", 100f),
    FxSpec("eq_high_cutoff", 8f, 136f, 0.71875f, hz = true),
    FxSpec("eq_high_gain", -15f, 15f, 0.5f, units = " dB"),
    FxSpec("eq_high_resonance", 0f, 1f, 0.3163f, FxScale.QUAD, "%", 100f),
    // FILTER FX (filter_fx_* = grupo "fx" de filter_parameter_list)
    FxSpec("filter_fx_mix", 0f, 1f, 1f, units = "%", mult = 100f),
    FxSpec("filter_fx_cutoff", 8f, 136f, 0.40625f, hz = true),
    FxSpec("filter_fx_resonance", 0f, 1f, 0.5f, units = "%", mult = 100f),
    FxSpec("filter_fx_drive", 0f, 20f, 0f, units = "dB"),
    FxSpec("filter_fx_blend", 0f, 2f, 0f, units = "%", mult = 50f),
    FxSpec("filter_fx_blend_transpose", 0f, 84f, 0.5f, units = " semitones"),
    FxSpec("filter_fx_keytrack", -1f, 1f, 0.5f, units = "%", mult = 100f),
    FxSpec("filter_fx_formant_x", 0f, 1f, 0.5f, units = "%", mult = 100f),
    FxSpec("filter_fx_formant_y", 0f, 1f, 0.5f, units = "%", mult = 100f),
    FxSpec("filter_fx_formant_transpose", -12f, 12f, 0.5f, units = " st"),
    FxSpec("filter_fx_formant_resonance", 0.3f, 1f, 0.785714f, units = "%", mult = 100f),
    FxSpec("filter_fx_formant_spread", -1f, 1f, 0.5f, units = "%", mult = 100f),
    // FLANGER  (flanger_dry_wet: rango real de Vital 0..0.5, se muestra x200 = 0..100 %)
    FxSpec("flanger_dry_wet", 0f, 0.5f, 0f, units = "%", mult = 200f),
    FxSpec("flanger_feedback", -1f, 1f, 0.5f, units = "%", mult = 100f),
    FxSpec("flanger_mod_depth", 0f, 1f, 0.5f, units = "%", mult = 100f),
    FxSpec("flanger_center", 8f, 136f, 0.4375f, hz = true),
    FxSpec("flanger_frequency", -5f, 2f, 1f, FxScale.EXP, " secs", invert = true),
    FxSpec("flanger_phase_offset", 0f, 1f, 1f / 3f, units = "°", mult = 360f),
    // PHASER
    FxSpec("phaser_dry_wet", 0f, 1f, 0f, units = "%", mult = 100f),
    FxSpec("phaser_feedback", 0f, 1f, 0.5f, units = "%", mult = 100f),
    FxSpec("phaser_center", 8f, 136f, 0.5625f, hz = true),
    FxSpec("phaser_mod_depth", 0f, 48f, 0.5f, units = " semitones"),
    FxSpec("phaser_frequency", -5f, 2f, 2f / 7f, FxScale.EXP, " secs", invert = true),
    FxSpec("phaser_blend", 0f, 2f, 0.5f, units = "%", mult = 50f),
    FxSpec("phaser_phase_offset", 0f, 1f, 1f / 3f, units = "°", mult = 360f),
    // REVERB
    FxSpec("reverb_dry_wet", 0f, 1f, 0f, units = "%", mult = 100f),
    FxSpec("reverb_size", 0f, 1f, 0.5f, units = "%", mult = 100f),
    FxSpec("reverb_decay_time", -6f, 6f, 0.5f, FxScale.EXP, " secs"),
    FxSpec("reverb_chorus_amount", 0f, 1f, 0.2236f, FxScale.QUAD, "%", 100f),
    FxSpec("reverb_chorus_frequency", -8f, 3f, 6f / 11f, FxScale.EXP, " Hz"),
    FxSpec("reverb_delay", 0f, 0.3f, 0f, units = " ms", mult = 1000f),
    FxSpec("reverb_pre_low_cutoff", 0f, 128f, 0f, hz = true),
    FxSpec("reverb_pre_high_cutoff", 0f, 128f, 110f / 128f, hz = true),
    FxSpec("reverb_low_shelf_cutoff", 0f, 128f, 0f, hz = true),
    FxSpec("reverb_low_shelf_gain", -6f, 0f, 1f, units = " dB"),
    FxSpec("reverb_high_shelf_cutoff", 0f, 128f, 90f / 128f, hz = true),
    FxSpec("reverb_high_shelf_gain", -6f, 0f, 5f / 6f, units = " dB"),
).associateBy { it.name }

/** KnobReal de cada parámetro de FX: lectura y diálogo de doble tap en la misma unidad real que muestra Vital. */
private val FX_REALS: Map<String, KnobReal> = FX_SPECS.mapValues { it.value.toKnobReal() }

/** Inversa de [fxDisplayValue]: valor mostrado → valor RAW del motor. */
private fun fxRawFromDisplay(spec: FxSpec, display: Float): Float {
    if (spec.hz) return fxHzToMidi(display.coerceAtLeast(1e-3f))
    var v = display / spec.mult
    if (spec.invert) v = 1f / v.coerceAtLeast(1e-9f)
    return when (spec.scale) {
        FxScale.QUAD -> sqrt(v.coerceAtLeast(0f))
        FxScale.EXP -> ln(v.coerceAtLeast(1e-9f)) / ln(2f)
        FxScale.LIN -> v
    }
}

private fun FxSpec.toKnobReal(): KnobReal {
    val spec = this
    val a = fxDisplayValue(spec, 0f)
    val b = fxDisplayValue(spec, 1f)
    val lo = min(a, b)
    val hi = max(a, b)
    val span = hi - lo
    val unit = if (spec.hz) "Hz" else spec.units.trim().replace("secs", "s").replace("semitones", "st")
    val decimals = if (spec.hz) 1 else if (span >= 100f) 0 else if (span >= 10f) 1 else if (span >= 1f) 2 else 3
    val text: (Float) -> String = if (spec.hz) { ::knobHzText } else { { v: Float -> fxFormat(v, spec.units) } }
    return KnobReal(
        lo, hi, unit, decimals, null,
        { fxDisplayValue(spec, it) },
        { ((fxRawFromDisplay(spec, it) - spec.lo) / (spec.hi - spec.lo)).coerceIn(0f, 1f) },
        text,
    )
}

/** Parámetros enteros / interruptores que se copian tal cual desde el motor. */
private val FX_INT_PARAMS = listOf(
    "chorus_on", "compressor_on", "delay_on", "distortion_on", "eq_on", "filter_fx_on",
    "flanger_on", "phaser_on", "reverb_on",
    "compressor_enabled_bands", "distortion_type", "distortion_filter_order",
    "delay_tempo", "delay_aux_tempo",
    "delay_style", "delay_sync", "delay_aux_sync",
    "chorus_sync", "chorus_tempo", "chorus_voices",
    "flanger_sync", "flanger_tempo", "phaser_sync", "phaser_tempo",
    "eq_low_mode", "eq_band_mode", "eq_high_mode",
    "filter_fx_model", "filter_fx_style",
)

private val COMP_BANDS = listOf("low", "band", "high")

private val COMP_DEFAULTS: Map<String, Float> = mapOf(
    "compressor_low_upper_threshold" to -28f, "compressor_band_upper_threshold" to -25f, "compressor_high_upper_threshold" to -30f,
    "compressor_low_lower_threshold" to -35f, "compressor_band_lower_threshold" to -36f, "compressor_high_lower_threshold" to -35f,
    "compressor_low_upper_ratio" to 0.9f, "compressor_band_upper_ratio" to 0.857f, "compressor_high_upper_ratio" to 1.0f,
    "compressor_low_lower_ratio" to 0.8f, "compressor_band_lower_ratio" to 0.8f, "compressor_high_lower_ratio" to 0.8f,
    "compressor_low_gain" to 16.3f, "compressor_band_gain" to 11.7f, "compressor_high_gain" to 16.3f,
)

// ───────────────────────── Orden de la cadena (encode/decode de Vital) ─────────────────────────

private fun encodeFxOrder(order: List<Int>): Float {
    var code = 0L
    for (i in 1 until order.size) {
        var index = 0
        for (j in 0 until i) if (order[i] < order[j]) index++
        code *= (i + 1).toLong()
        code += index.toLong()
    }
    return code.toFloat()
}

private fun decodeFxOrder(floatCode: Float, size: Int = 9): List<Int> {
    var code = floatCode.toInt().coerceAtLeast(0)
    val order = MutableList(size) { it }
    for (i in 0 until size) {
        val remaining = size - i
        val index = remaining - 1
        val inversions = code % remaining
        code /= remaining
        val placement = order[index - inversions]
        var j = index - inversions
        while (j < index) {
            order[j] = order[j + 1]
            j++
        }
        order[index] = placement
    }
    return if (order.toSet() == (0 until size).toSet()) order else List(size) { it }
}

// ───────────────────────── Acceso al estado / motor ─────────────────────────

private fun SynthState.fxOrder(): List<Int> = decodeFxOrder(f("effect_chain_order", 0f))

private fun SynthState.fxEnabled(fx: VitalEffectID): Boolean = b(fx.onParam)

private fun SynthState.setFxEnabled(fx: VitalEffectID, on: Boolean) {
    setB(fx.onParam, on) // EQ usa "eq_on" (no existe ningún parámetro "equalizer_on" en Vital)
}

private fun SynthState.moveFx(idx: Int, delta: Int) {
    val order = fxOrder()
    val j = idx + delta
    if (idx !in order.indices || j !in order.indices) return
    val m = order.toMutableList()
    val t = m[idx]
    m[idx] = m[j]
    m[j] = t
    setF("effect_chain_order", encodeFxOrder(m))
}

/** Lee los valores del motor (como loadEffectChainOrder / refresh de iOS). Si el motor no está listo no toca nada. */
private fun SynthState.seedFxFromEngine() {
    val e = engine
    val probe = abs(e.getParam("reverb_size")) + abs(e.getParam("compressor_attack")) +
        abs(e.getParam("delay_feedback")) + abs(e.getParam("chorus_feedback"))
    if (probe == 0f) return
    for (spec in FX_SPECS.values) {
        val raw = e.getParam(spec.name)
        setUi(spec.name, ((raw - spec.lo) / (spec.hi - spec.lo)).coerceIn(0f, 1f))
    }
    for (name in FX_INT_PARAMS) setUi(name, e.getParam(name))
    for (band in COMP_BANDS) {
        for (suffix in listOf("upper_threshold", "upper_ratio", "lower_threshold", "lower_ratio", "gain")) {
            val key = "compressor_${band}_$suffix"
            setUi(key, e.getParam(key))
        }
    }
    val code = e.getParam("effect_chain_order")
    setUi("effect_chain_order", code)
}

// ───────────────────────── OTT (compresor multibanda de Vital) ─────────────────────────

/** Ganancias de banda del modo OTT (dB), igual que setCompressorMode(multibandOTT:) de iOS. */
private val OTT_BASE_GAIN = mapOf("low" to 9f, "band" to 6f, "high" to 9f)

private fun SynthState.ottActive(): Boolean =
    b("ott_on") && b("compressor_on") && i("compressor_enabled_bands") == 0

/**
 * Configura el compresor multibanda de Vital como OTT:
 *   compressor_on = 1, compressor_enabled_bands = 0 (multibanda: low + band + high)
 *   TIME     → compressor_attack / compressor_release
 *   UPWARD   → compressor_{low,band,high}_lower_ratio   (compresión hacia arriba, sube lo débil)
 *   DOWNWARD → compressor_{low,band,high}_upper_ratio   (compresión hacia abajo, baja lo fuerte)
 *   IN GAIN  → desplaza los umbrales superior/inferior de las 3 bandas (±12 dB)
 *   OUT GAIN → compressor_{low,band,high}_gain  (base OTT 9 / 6 / 9 dB  ± 12 dB)
 *   DEPTH    → compressor_mix  (se escribe directo desde la perilla)
 */
private fun SynthState.applyOtt() {
    val time = f("ott_time", 0.5f)
    val up = f("ott_upward", 0.8f).coerceIn(0f, 1f)
    val down = f("ott_downward", 0.9f).coerceIn(0f, 1f)
    val inDb = (f("ott_in", 0.5f) - 0.5f) * 24f
    val outDb = (f("ott_out", 0.5f) - 0.5f) * 24f

    setB("compressor_on", true)
    setI("compressor_enabled_bands", 0)
    setF("compressor_attack", time)
    setF("compressor_release", time)
    for (band in COMP_BANDS) {
        val upperTh = (COMP_DEFAULTS.getValue("compressor_${band}_upper_threshold") - inDb).coerceIn(-80f, 0f)
        val lowerTh = (COMP_DEFAULTS.getValue("compressor_${band}_lower_threshold") - inDb).coerceIn(-80f, 0f)
        setF("compressor_${band}_upper_threshold", upperTh)
        setF("compressor_${band}_lower_threshold", lowerTh)
        setF("compressor_${band}_upper_ratio", down)
        setF("compressor_${band}_lower_ratio", up)
        setF("compressor_${band}_gain", ((OTT_BASE_GAIN[band] ?: 0f) + outDb).coerceIn(-30f, 30f))
    }
}

private fun SynthState.toggleOtt() {
    if (ottActive()) {
        setUi("ott_on", 0f)
        setB("compressor_on", false)
    } else {
        setUi("ott_on", 1f)
        applyOtt()
    }
}

private fun SynthState.setCompressorModeOtt(multiband: Boolean) {
    if (multiband) {
        setI("compressor_enabled_bands", 0)
        setF("compressor_low_gain", 9f)
        setF("compressor_band_gain", 6f)
        setF("compressor_high_gain", 9f)
        setB("compressor_on", true)
    } else {
        setI("compressor_enabled_bands", 3)
    }
}

// ───────────────────────── Pieza principal ─────────────────────────

@Composable
fun EffectsTabFull() {
    val synth = LocalSynth.current
    var sel by rememberSaveable { mutableStateOf(-1) } // bitmask de paneles abiertos; -1 = sin inicializar

    LaunchedEffect(Unit) {
        synth.seedFxFromEngine()
        if (sel == -1) {
            var mask = 0
            for (fx in VitalEffectID.values()) if (synth.fxEnabled(fx)) mask = mask or (1 shl fx.ordinal)
            if (mask == 0) mask = 1 shl synth.fxOrder().first()
            sel = mask
        }
    }
    val mask = if (sel == -1) 0 else sel

    fun enabledMask(): Int {
        var m = 0
        for (fx in VitalEffectID.values()) if (synth.fxEnabled(fx)) m = m or (1 shl fx.ordinal)
        return m
    }

    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            Modifier
                .weight(1f)
                .fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            FxOrderRail(
                modifier = Modifier
                    .width(136.dp)
                    .fillMaxHeight(),
                mask = mask,
                onMask = { sel = it },
                enabledMask = ::enabledMask,
            )
            FxDetailViewport(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight(),
                mask = mask,
                onMask = { sel = it },
                enabledMask = ::enabledMask,
            )
        }
        FxExtraPanel()
    }
}

// ───────────────────────── Columna izquierda: ORDER ─────────────────────────

@Composable
private fun FxOrderRail(modifier: Modifier, mask: Int, onMask: (Int) -> Unit, enabledMask: () -> Int) {
    val synth = LocalSynth.current
    val order = synth.fxOrder()

    Panel(modifier) {
        Column(Modifier.fillMaxSize()) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .background(VC.bodyHeading)
                    .padding(vertical = 6.dp),
                contentAlignment = Alignment.Center,
            ) { Txt("ORDER", size = 9f, color = VC.labelText) }

            Column(
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 6.dp, vertical = 3.dp),
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                order.forEachIndexed { idx, fxIndex ->
                    val fx = VitalEffectID.values()[fxIndex]
                    FxRailRow(fx, idx, order.size, mask, onMask)
                }
            }

            Row(
                Modifier
                    .fillMaxWidth()
                    .background(VC.bodyHeading)
                    .padding(6.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Chip("ALL", selected = mask == FX_ALL_MASK, selectedBg = VC.accent, padH = 6.dp, padV = 4.dp) {
                    onMask(FX_ALL_MASK)
                }
                Chip("ON", selected = false, selectedBg = VC.accent, padH = 6.dp, padV = 4.dp) {
                    onMask(enabledMask())
                }
                Chip("NONE", selected = mask == 0, selectedBg = VC.accent, padH = 6.dp, padV = 4.dp) {
                    onMask(0)
                }
            }
        }
    }
}

@Composable
private fun FxRailRow(fx: VitalEffectID, idx: Int, count: Int, mask: Int, onMask: (Int) -> Unit) {
    val synth = LocalSynth.current
    val on = synth.fxEnabled(fx)
    val bit = 1 shl fx.ordinal
    val isSel = (mask and bit) != 0
    val shape = RoundedCornerShape(4.dp)

    Row(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(if (isSel) fx.color.copy(alpha = 0.18f) else VC.widgetBg)
            .border(if (isSel) 1.2.dp else 1.dp, if (isSel) fx.color.copy(alpha = 0.7f) else VC.panelEdge, shape)
            .padding(horizontal = 4.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        // Flechas ▲/▼ para reordenar en vivo
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Box(
                Modifier
                    .size(20.dp, 15.dp)
                    .tap { synth.moveFx(idx, -1) },
                contentAlignment = Alignment.Center,
            ) { Chevron(2, if (idx > 0) VC.bodyText else VC.powerOff) }
            Box(
                Modifier
                    .size(20.dp, 15.dp)
                    .tap { synth.moveFx(idx, +1) },
                contentAlignment = Alignment.Center,
            ) { Chevron(3, if (idx < count - 1) VC.bodyText else VC.powerOff) }
        }

        // LED de encendido
        Box(
            Modifier
                .size(20.dp)
                .tap {
                    synth.setFxEnabled(fx, !on)
                    if (!on) onMask(mask or bit)
                },
            contentAlignment = Alignment.Center,
        ) {
            Box(
                Modifier
                    .size(10.dp)
                    .clip(CircleShape)
                    .background(if (on) fx.color else VC.powerOff)
            )
        }

        Txt(
            text = fx.title,
            size = 9f,
            color = if (isSel) VC.bodyText else VC.labelText,
            modifier = Modifier
                .weight(1f)
                .tap { onMask(if (isSel) mask and bit.inv() else mask or bit) },
        )
    }
}

// ───────────────────────── Viewport derecho (OTT + paneles abiertos) ─────────────────────────

@Composable
private fun FxDetailViewport(modifier: Modifier, mask: Int, onMask: (Int) -> Unit, enabledMask: () -> Int) {
    val synth = LocalSynth.current
    val order = synth.fxOrder()
    val open = order.map { VitalEffectID.values()[it] }.filter { (mask and (1 shl it.ordinal)) != 0 }
    val count = open.size

    Panel(modifier) {
        Column(Modifier.fillMaxSize()) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .background(VC.bodyHeading)
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Txt("EFFECTS", size = 9f, color = VC.labelText)
                Spacer(Modifier.weight(1f))
                Txt(
                    text = if (count == 0) "tap to open · multi-select" else "$count open",
                    size = 9f,
                    color = VC.labelText,
                    weight = FontWeight.Normal,
                )
            }

            Column(
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                // Tarjeta OTT independiente (no hace falta abrir COMPRESSOR)
                OttCard()

                if (count == 0) {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(5.dp))
                            .background(VC.widgetBg)
                            .padding(vertical = 18.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Txt(
                            "Select one or more effects in the order list",
                            size = 12f, color = VC.labelText, weight = FontWeight.Medium, align = TextAlign.Center,
                        )
                        Txt(
                            "Show Enabled", size = 11f, color = VC.accent,
                            modifier = Modifier.tap { onMask(enabledMask()) },
                        )
                    }
                } else {
                    open.forEach { fx -> FxDetailSection(fx, onClose = { onMask(mask and (1 shl fx.ordinal).inv()) }) }
                }
            }
        }
    }
}

@Composable
private fun FxDetailSection(fx: VitalEffectID, onClose: () -> Unit) {
    val synth = LocalSynth.current
    val on = synth.fxEnabled(fx)
    val shape = RoundedCornerShape(5.dp)

    Column(
        Modifier
            .fillMaxWidth()
            .alpha(if (on) 1f else 0.72f)
            .clip(shape)
            .background(VC.widgetBg)
            .border(1.dp, fx.color.copy(alpha = if (on) 0.45f else 0.15f), shape)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(
                Modifier
                    .size(22.dp)
                    .tap { synth.setFxEnabled(fx, !on) },
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    Modifier
                        .size(11.dp)
                        .clip(CircleShape)
                        .background(if (on) fx.color else VC.powerOff)
                )
            }
            Txt(fx.title, size = 12f, color = VC.bodyText, weight = FontWeight.Black, letterSpacing = 1f)
            Spacer(Modifier.weight(1f))
            Box(Modifier.size(22.dp).tap(onClose), contentAlignment = Alignment.Center) {
                Txt("✕", size = 10f, color = VC.labelText)
            }
        }
        FxKnobs(fx)
    }
}

// ───────────────────────── Valores mostrados (SynthSlider::getAdjustedValue / formatValue) ─────────────────────────

/** formatValue de Vital: 5 decimales, se recorta a 5 caracteres (6 si es negativo) y se quita un '.' final. */
private fun fxFormat(value: Float, units: String): String {
    var s = String.format(Locale.US, "%.5f", value)
    val limit = if (s.startsWith("-")) 6 else 5
    if (s.length > limit) s = s.substring(0, limit)
    if (s.endsWith(".")) s = s.dropLast(1)
    return s + units
}

/** Valor real que Vital muestra para un valor de UI 0..1 (escala, inversión, multiplicador, Hz alterno). */
private fun fxDisplayValue(spec: FxSpec, ui: Float): Float {
    val raw = spec.lo + ui.coerceIn(0f, 1f) * (spec.hi - spec.lo)
    if (spec.hz) return 8.1757989156f * 2f.pow(raw / 12f) // kMidi0Frequency * 2^(semitonos / 12)
    var v = when (spec.scale) {
        FxScale.QUAD -> raw * raw
        FxScale.EXP -> 2f.pow(raw)
        FxScale.LIN -> raw
    }
    if (spec.invert) v = 1f / v
    return v * spec.mult
}

/** Nombre de tempo (strings::kSyncedFrequencyNames); Vital marca dotted / triplets con un icono, aquí con sufijo. */
private fun fxTempoText(sync: Int, tempo: Int): String =
    fxTempoNames.getOrElse(tempo) { "?" } + when (sync) { 2 -> "."; 3 -> "T"; else -> "" }

private fun fxHzToMidi(hz: Float): Float = 12f * ln(hz / 8.1757989156f) / ln(2f)

/** Escribe un valor RAW del motor en un parámetro con FxSpec (guarda su valor de UI normalizado). */
private fun SynthState.setFx(param: String, raw: Float) {
    val spec = FX_SPECS.getValue(param)
    val ui = ((raw - spec.lo) / (spec.hi - spec.lo)).coerceIn(0f, 1f)
    setF(param, ui, spec.lo + ui * (spec.hi - spec.lo))
}

// ───────────────────────── Perillas de cada efecto ─────────────────────────

/** Perilla de un parámetro de FX con su especificación (rango, valor por defecto) y auto-encendido opcional. */
@Composable
private fun FxKnob(
    label: String,
    param: String,
    color: Color,
    size: Dp = 40.dp,
    modDest: String? = null,
    autoOn: String? = null,
    syncOff: String? = null,
) {
    val synth = LocalSynth.current
    val spec = FX_SPECS.getValue(param)
    val value = synth.f(param, spec.def)
    VitalKnob(
        label = label,
        value = value,
        onValueChange = { v ->
            val ui = v.coerceIn(0f, 1f)
            if (syncOff != null) synth.setB(syncOff, false)
            synth.setF(param, ui, spec.lo + ui * (spec.hi - spec.lo))
            if (autoOn != null && ui > 0.01f && !synth.b(autoOn)) synth.setB(autoOn, true)
        },
        size = size,
        color = color,
        modDestination = modDest,
        real = FX_REALS.getValue(param),
        showsValue = true,
    )
}

/**
 * Perilla FREQUENCY con sincronización (TempoSelector de Vital): en SECONDS ajusta `<fx>_frequency`,
 * en TEMPO / DOTTED / TRIPLETS ajusta `<fx>_tempo` y muestra la división (1/4, 1/8 …).
 */
@Composable
private fun FxFreqKnob(
    label: String,
    freqParam: String,
    syncParam: String,
    tempoParam: String,
    tempoMin: Int,
    tempoMax: Int,
    tempoDef: Int,
    color: Color,
    size: Dp = 40.dp,
) {
    val synth = LocalSynth.current
    val sync = synth.i(syncParam, 1).coerceIn(0, 3)
    if (sync == 0) {
        FxKnob(label, freqParam, color, size)
    } else {
        val tempo = synth.i(tempoParam, tempoDef).coerceIn(tempoMin, tempoMax)
        val span = max(1, tempoMax - tempoMin)
        VitalKnob(
            label = label,
            value = (tempo - tempoMin) / span.toFloat(),
            onValueChange = { v ->
                synth.setI(tempoParam, tempoMin + (v.coerceIn(0f, 1f) * span + 0.5f).toInt())
            },
            size = size,
            color = color,
            valueText = fxTempoText(sync, tempo),
            real = KnobReal(
                tempoMin.toFloat(), tempoMax.toFloat(), "", 0,
                (tempoMin..tempoMax).joinToString(" · ") { "$it = ${fxTempoNames.getOrElse(it) { "?" }}" },
                { tempoMin + (it.coerceIn(0f, 1f) * span).roundToInt().toFloat() },
                { ((it.roundToInt() - tempoMin) / span.toFloat()).coerceIn(0f, 1f) },
                { fxTempoText(sync, it.roundToInt()) },
            ),
            showsValue = true,
        )
    }
}

@Composable
private fun FxChipRow(label: String?, names: List<String>, selected: Int, color: Color, onSelect: (Int) -> Unit) {
    Row(
        Modifier.horizontalScroll(rememberScrollState()),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        if (label != null) Txt(label, size = 8f, color = VC.labelText, modifier = Modifier.padding(end = 4.dp))
        names.forEachIndexed { idx, name ->
            Chip(name, selected = selected == idx, selectedBg = color, size = 9f, padH = 8.dp, padV = 6.dp) {
                onSelect(idx)
            }
        }
    }
}

@Composable
private fun FxSyncChips(syncParam: String, color: Color) {
    val synth = LocalSynth.current
    FxChipRow("SYNC", fxSyncNames, synth.i(syncParam, 1).coerceIn(0, 3), color) { synth.setI(syncParam, it) }
}

@Composable
private fun FxSubHeader(text: String, color: Color) {
    Txt(text, size = 9f, color = color, letterSpacing = 1f, modifier = Modifier.padding(top = 2.dp))
}

@Composable
private fun KnobRow(content: @Composable () -> Unit) {
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.Top,
    ) { content() }
}

@Composable
private fun FxColumn(content: @Composable () -> Unit) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) { content() }
}

@Composable
private fun FxKnobs(fx: VitalEffectID) {
    val c = fx.color
    when (fx) {
        VitalEffectID.CHORUS -> ChorusControls(c)
        VitalEffectID.COMPRESSOR -> CompressorControls(fx)
        VitalEffectID.DELAY -> DelayControls(c)
        VitalEffectID.DISTORTION -> DistortionControls(fx)
        VitalEffectID.EQ -> EqControls(c)
        VitalEffectID.FILTER_FX -> FilterFxControls(c)
        VitalEffectID.FLANGER -> FlangerControls(c)
        VitalEffectID.PHASER -> PhaserControls(c)
        VitalEffectID.REVERB -> ReverbControls(c)
    }
}

// ───────────────────────── CHORUS (chorus_section.cpp) ─────────────────────────

@Composable
private fun ChorusControls(c: Color) {
    val synth = LocalSynth.current
    val voices = synth.i("chorus_voices", 4).coerceIn(1, 4)
    FxColumn {
        KnobRow {
            FxKnob("MIX", "chorus_dry_wet", c, autoOn = "chorus_on")
            FxKnob("FEEDBACK", "chorus_feedback", c)
            FxKnob("DEPTH", "chorus_mod_depth", c)
            FxFreqKnob("FREQUENCY", "chorus_frequency", "chorus_sync", "chorus_tempo", 0, 10, 4, c)
        }
        FxSyncChips("chorus_sync", c)
        KnobRow {
            FxKnob("DELAY 1", "chorus_delay_1", c)
            FxKnob("DELAY 2", "chorus_delay_2", c)
            FxKnob("CUTOFF", "chorus_cutoff", c)
            FxKnob("SPREAD", "chorus_spread", c)
        }
        // chorus_voices va de 1 a 4 y Vital dibuja 4 voces por unidad (poly_float::kSize)
        FxChipRow("VOICES", (1..4).map { "${it * 4}" }, voices - 1, c) { synth.setI("chorus_voices", it + 1) }
    }
}

// ───────────────────────── DELAY (delay_section.cpp) ─────────────────────────

@Composable
private fun DelayControls(c: Color) {
    val synth = LocalSynth.current
    val style = synth.i("delay_style").coerceIn(0, 3)
    FxColumn {
        FxChipRow("MODE", fxDelayStyleNames, style, c) { synth.setI("delay_style", it) }
        KnobRow {
            FxKnob("MIX", "delay_dry_wet", c, autoOn = "delay_on")
            FxKnob("FEEDBACK", "delay_feedback", c)
            FxFreqKnob("FREQUENCY", "delay_frequency", "delay_sync", "delay_tempo", 4, 12, 9, c)
        }
        FxSyncChips("delay_sync", c)
        if (style != 0) { // el canal AUX solo existe en los modos estéreo
            KnobRow {
                FxFreqKnob("FREQUENCY 2", "delay_aux_frequency", "delay_aux_sync", "delay_aux_tempo", 4, 12, 9, c)
            }
            FxSyncChips("delay_aux_sync", c)
        }
        KnobRow {
            FxKnob("CUTOFF", "delay_filter_cutoff", c)
            FxKnob("SPREAD", "delay_filter_spread", c)
            Spacer(Modifier.width(40.dp))
        }
    }
}

// ───────────────────────── FLANGER / PHASER ─────────────────────────

@Composable
private fun FlangerControls(c: Color) {
    FxColumn {
        KnobRow {
            FxKnob("MIX", "flanger_dry_wet", c, autoOn = "flanger_on")
            FxKnob("FEEDBACK", "flanger_feedback", c)
            FxKnob("DEPTH", "flanger_mod_depth", c)
            FxKnob("CENTER", "flanger_center", c)
        }
        KnobRow {
            FxFreqKnob("FREQUENCY", "flanger_frequency", "flanger_sync", "flanger_tempo", 0, 10, 4, c)
            FxKnob("OFFSET", "flanger_phase_offset", c)
            Spacer(Modifier.width(40.dp))
            Spacer(Modifier.width(40.dp))
        }
        FxSyncChips("flanger_sync", c)
    }
}

@Composable
private fun PhaserControls(c: Color) {
    FxColumn {
        KnobRow {
            FxKnob("MIX", "phaser_dry_wet", c, autoOn = "phaser_on")
            FxKnob("FEEDBACK", "phaser_feedback", c)
            FxKnob("CENTER", "phaser_center", c)
            FxKnob("DEPTH", "phaser_mod_depth", c)
        }
        KnobRow {
            FxFreqKnob("FREQUENCY", "phaser_frequency", "phaser_sync", "phaser_tempo", 0, 10, 3, c)
            FxKnob("BLEND", "phaser_blend", c)
            FxKnob("OFFSET", "phaser_phase_offset", c)
            Spacer(Modifier.width(40.dp))
        }
        FxSyncChips("phaser_sync", c)
    }
}

// ───────────────────────── EQ (equalizer_section.cpp) ─────────────────────────

@Composable
private fun EqBandControls(title: String, key: String, modes: List<String>, color: Color) {
    val synth = LocalSynth.current
    val modeParam = "eq_${key}_mode"
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
            Txt(title, size = 9f, color = VC.bodyText, letterSpacing = 1f, modifier = Modifier.padding(end = 6.dp))
            modes.forEachIndexed { idx, name ->
                Chip(name, selected = synth.i(modeParam) == idx, selectedBg = color, size = 9f, padH = 8.dp, padV = 5.dp) {
                    synth.setI(modeParam, idx)
                }
            }
        }
        KnobRow {
            FxKnob("CUTOFF", "eq_${key}_cutoff", color)
            FxKnob("RESONANCE", "eq_${key}_resonance", color)
            FxKnob("GAIN", "eq_${key}_gain", color)
            Spacer(Modifier.width(40.dp))
        }
    }
}

@Composable
private fun EqControls(c: Color) {
    FxColumn {
        EqBandControls("LOW", "low", fxEqLowModeNames, c)
        EqBandControls("BAND", "band", fxEqBandModeNames, c)
        EqBandControls("HIGH", "high", fxEqHighModeNames, c)
    }
}

// ───────────────────────── FILTER FX (filter_section.cpp, grupo "fx") ─────────────────────────

@Composable
private fun FilterFxControls(c: Color) {
    val synth = LocalSynth.current
    val model = synth.i("filter_fx_model").coerceIn(0, fxFilterModelNames.size - 1)
    val count = fxFilterStyleCount(model)
    val style = synth.i("filter_fx_style").coerceIn(0, max(0, count - 1))
    FxColumn {
        FxChipRow("MODEL", fxFilterModelNames, model, c) { m ->
            synth.setI("filter_fx_model", m)
            if (synth.i("filter_fx_style") >= fxFilterStyleCount(m)) synth.setI("filter_fx_style", 0)
        }
        FxChipRow("STYLE", (0 until count).map { fxFilterStyleName(model, it) }, style, c) {
            synth.setI("filter_fx_style", it)
        }
        if (model == 5) { // Formant: XY + transpose / resonance / spread
            KnobRow {
                FxKnob("X", "filter_fx_formant_x", c)
                FxKnob("Y", "filter_fx_formant_y", c)
                FxKnob("TRANSPOSE", "filter_fx_formant_transpose", c)
                FxKnob("RESONANCE", "filter_fx_formant_resonance", c)
            }
            KnobRow {
                FxKnob("SPREAD", "filter_fx_formant_spread", c)
                FxKnob("DRIVE", "filter_fx_drive", c)
                FxKnob("KEY TRK", "filter_fx_keytrack", c)
                FxKnob("MIX", "filter_fx_mix", c)
            }
        } else {
            KnobRow {
                FxKnob("CUTOFF", "filter_fx_cutoff", c)
                FxKnob("RESONANCE", "filter_fx_resonance", c)
                FxKnob("DRIVE", "filter_fx_drive", c)
                FxKnob("BLEND", "filter_fx_blend", c)
            }
            KnobRow {
                FxKnob("KEY TRK", "filter_fx_keytrack", c)
                FxKnob("MIX", "filter_fx_mix", c)
                if (model == 6) FxKnob("OFFSET", "filter_fx_blend_transpose", c) else Spacer(Modifier.width(40.dp))
                Spacer(Modifier.width(40.dp))
            }
        }
    }
}

// ───────────────────────── REVERB (reverb_section.cpp) — HALL / PLATE ─────────────────────────

/**
 * El motor de Vital tiene un único reverb (FDN). HALL y PLATE son dos voicings de ese mismo reverb: al cambiar
 * de modo se cargan los parámetros reverb_* de abajo (después se pueden retocar a mano).
 * PLATE: ataque rápido y difuso, tono brillante, pre-delay corto, sala pequeña (referencia: modo Plate de
 * ValhallaVintageVerb: PREDELAY 20 ms, DECAY ~1.9 s, HighFreq 6000 Hz, BassFreq 700 Hz, COLOR 1970s/1980s/Now).
 */
private fun SynthState.applyReverbColor(color: Int) {
    val cutoff = when (color) {
        0 -> fxHzToMidi(10000f) // 1970s: ancho de banda ~10 kHz
        1 -> fxHzToMidi(12000f) // 1980s
        else -> 128f            // NOW: sin recorte (máximo de reverb_pre_high_cutoff)
    }
    setFx("reverb_pre_high_cutoff", cutoff)
}

private fun SynthState.applyReverbMode(mode: Int) {
    if (mode == 1) { // PLATE
        setFx("reverb_size", 0.30f)
        setFx("reverb_decay_time", ln(1.87f) / ln(2f)) // 1.87 s
        setFx("reverb_delay", 0.020f)                  // 20 ms
        setFx("reverb_pre_low_cutoff", 0f)
        setFx("reverb_low_shelf_cutoff", fxHzToMidi(700f))
        setFx("reverb_low_shelf_gain", 0f)
        setFx("reverb_high_shelf_cutoff", fxHzToMidi(6000f))
        setFx("reverb_high_shelf_gain", -4f)
        setFx("reverb_chorus_amount", 0.15f)
        setFx("reverb_chorus_frequency", -2f)
        applyReverbColor(i("reverb_color").coerceIn(0, 2))
    } else { // HALL
        setFx("reverb_size", 0.70f)
        setFx("reverb_decay_time", 2f)                 // 4 s
        setFx("reverb_delay", 0f)
        setFx("reverb_pre_low_cutoff", 0f)
        setFx("reverb_pre_high_cutoff", 110f)
        setFx("reverb_low_shelf_cutoff", 0f)
        setFx("reverb_low_shelf_gain", 0f)
        setFx("reverb_high_shelf_cutoff", 90f)
        setFx("reverb_high_shelf_gain", -1f)
        setFx("reverb_chorus_amount", 0.2236f)
        setFx("reverb_chorus_frequency", -2f)
    }
}

@Composable
private fun ReverbControls(c: Color) {
    val synth = LocalSynth.current
    val mode = synth.i("reverb_mode").coerceIn(0, 1)
    val colorIdx = synth.i("reverb_color").coerceIn(0, 2)
    FxColumn {
        FxChipRow("MODE", fxReverbModeNames, mode, c) {
            synth.setUi("reverb_mode", it.toFloat())
            synth.applyReverbMode(it)
        }
        Txt(
            text = if (mode == 1) "Plate: fast and diffuse attack, bright tone, short pre-delay"
            else "Hall: large space, slower build-up, longer tail",
            size = 8f, color = VC.labelText, weight = FontWeight.Normal,
        )
        if (mode == 1) {
            FxChipRow("COLOR", fxReverbColorNames, colorIdx, c) {
                synth.setUi("reverb_color", it.toFloat())
                synth.applyReverbColor(it)
            }
        }
        KnobRow {
            FxKnob("MIX", "reverb_dry_wet", c, autoOn = "reverb_on")
            FxKnob("TIME", "reverb_decay_time", c)
            FxKnob("SIZE", "reverb_size", c)
            FxKnob("DELAY", "reverb_delay", c)
        }
        KnobRow {
            FxKnob("PRE LOW CUT", "reverb_pre_low_cutoff", c)
            FxKnob("PRE HIGH CUT", "reverb_pre_high_cutoff", c)
            FxKnob("CHORUS AMT", "reverb_chorus_amount", c)
            FxKnob("CHORUS FRQ", "reverb_chorus_frequency", c)
        }
        FxSubHeader("FEEDBACK EQ · LOW", c)
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            FxKnob("CUTOFF", "reverb_low_shelf_cutoff", c)
            FxKnob("GAIN", "reverb_low_shelf_gain", c)
        }
        FxSubHeader("FEEDBACK EQ · HIGH", c)
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            FxKnob("CUTOFF", "reverb_high_shelf_cutoff", c)
            FxKnob("GAIN", "reverb_high_shelf_gain", c)
        }
    }
}

// ───────────────────────── DISTORTION (distortion.h/.cpp + distortion_section.cpp) ─────────────────────────

private const val DIST_MIN_DRIVE = -30f
private const val DIST_MAX_DRIVE = 30f
private const val DIST_PERIOD_SCALE = 1f / 88200f
private const val DIST_MIN_MULT = 32f / 2147483648f // kMinDistortionMult = 32 / INT_MAX
private const val DIST_DRAW_PERCENT = 0.9f          // DistortionViewer::kDrawPercent

/** Distortion::getDriveValue(type, drive_dB). */
private fun distDriveValue(type: Int, db: Float): Float {
    val scale = 1f / (DIST_MAX_DRIVE - DIST_MIN_DRIVE)
    return when (type) {
        4 -> { // bitCrushScale
            val d = max(db - DIST_MIN_DRIVE, 0f) * scale
            (d * d).coerceIn(DIST_MIN_MULT, 1f)
        }
        5 -> { // downSampleScale
            var d = max(db - DIST_MIN_DRIVE, 0f) * scale
            d = -d + 1f
            val inv = 1f / (d * d).coerceIn(DIST_MIN_MULT, 1f)
            max(inv * 0.99f, 1f) * DIST_PERIOD_SCALE
        }
        else -> 2f.pow(db.coerceIn(DIST_MIN_DRIVE, DIST_MAX_DRIVE) / 6.02059991329f) // driveDbScale
    }
}

/** futils::tanh (aproximación racional de Vital). */
private fun distTanh(x: Float): Float {
    val a = abs(x)
    val sq = x * x
    val num = x * (2.45550750702956f + 2.45550750702956f * a + sq * (0.893229853513558f + 0.821226666969744f * a))
    val den = 2.44506634652299f + (2.44506634652299f + sq) * abs(x + 0.814642734961073f * x * a)
    return num / den
}

/** futils::sin1 (fase 0..1). */
private fun distSin1(phase: Float): Float {
    val adj = 0.5f - phase
    val approx = adj * (8f - 16f * abs(adj))
    return approx * (0.776f + 0.224f * abs(approx))
}

private fun distMod(v: Float): Float = v - floor(v)

/** Distortion::getDrivenValue(type, value, drive): cada modo exactamente como en distortion.cpp. */
private fun distDriven(type: Int, value: Float, drive: Float): Float = when (type) {
    0 -> distTanh(value * drive)                                          // Soft Clip
    1 -> (value * drive).coerceIn(-1f, 1f)                                // Hard Clip
    2 -> abs(distMod(value * drive * 0.25f + 0.75f) * -4f + 2f) - 1f      // Linear Fold
    3 -> distSin1(distMod(value * drive * -0.25f + 0.5f))                 // Sine Fold
    4 -> floor(value / drive + 0.5f) * drive                              // Bit Crush
    5 -> {                                                                // Down Sample
        val d = 1.001f - DIST_PERIOD_SCALE / drive
        floor(value / d + 0.5f) * d
    }
    6 -> { val s = value * drive; s / (abs(s) + 1f) }                     // Tube
    7 -> {                                                                // Diode 1
        val s = value * drive
        val p = max(s, 0f)
        (p / (p + 1f) + (s - p)).coerceIn(-1f, 1f)
    }
    8 -> { val s = value * drive; s / (abs(s) + 1f) }                     // Diode 2
    9 -> {                                                                // Zero-Square
        val sgn = if (value > 0f) 1f else if (value < 0f) -1f else 0f
        (value * 0.5f + sgn * drive * 0.1f).coerceIn(-1f, 1f)
    }
    10 -> (value * drive).coerceIn(-0.5f, 1f)                             // Asym
    11 -> {                                                               // Power
        val t = (value * drive).coerceIn(-1f, 1f)
        t * (t * t * -0.5f + 1.5f)
    }
    12 -> abs(value * drive).coerceIn(0f, 1f)                             // Rectify
    else -> value
}

/**
 * Respuesta (y de -1 a 1) del filtro de distorsión: puerto exacto de kDigitalFilterResponseVertexShader
 * con los uniformes de DistortionFilterResponse::loadShader (12 dB, drive = 1, mix = 1).
 */
private fun distFilterResponseY(x: Float, midiCutoff: Float, resonanceUi: Float, blendRaw: Float): Float {
    val cutoff = max(8f + 0.001f, midiCutoff)
    val r = resonanceUi.coerceIn(0f, 1f)
    val q = 0.5f + (16f - 0.5f) * (r * r * r)            // DigitalSvf kDefaultMin/MaxResonance
    val resonance = (1f / q).coerceIn(0f, 2f)
    val blend = (blendRaw - 1f).coerceIn(-1f, 1f)         // setupFilter: pass_blend - 1
    val band = sqrt(1f - blend * blend)
    val low = if (blend < 0f) -blend else 0f
    val high = if (blend < 0f) 0f else blend
    val percent = 0.5f * (x + 1f)
    val note = 8f + percent * (137f - 8f)                 // kMinMidiNote .. kMaxMidiNote
    val g = 2f.pow(min((note - cutoff) / 12f, 8f))
    val g2 = g * g
    val denRe = g2 - 1f
    val denIm = g * resonance
    val numRe = -low + high * g2
    val numIm = band * g
    val mag = sqrt(numRe * numRe + numIm * numIm) / max(1e-9f, sqrt(denRe * denRe + denIm * denIm))
    val db = 8.685889638065037f * ln(max(mag, 1e-9f))
    return 2f * (db + 30f) / 50f - 1f                     // kMinDb = -30, kMaxDb = 20
}

/** Curva de transferencia en tiempo real. Arrastrar en vertical cambia DRIVE (DistortionViewer::mouseDrag). */
@Composable
private fun DistortionTransferGraph(
    type: Int,
    driveUi: Float,
    color: Color,
    active: Boolean,
    onDriveUi: (Float) -> Unit,
) {
    val latestUi by rememberUpdatedState(driveUi)
    val latestSet by rememberUpdatedState(onDriveUi)
    val driveDb = DIST_MIN_DRIVE + driveUi * (DIST_MAX_DRIVE - DIST_MIN_DRIVE)
    val line = if (active) color else VC.powerOff
    Canvas(
        Modifier
            .fillMaxWidth()
            .height(104.dp)
            .clip(RoundedCornerShape(3.dp))
            .background(VC.bodyHeading)
            .pointerInput(Unit) {
                detectDragGestures { change, drag ->
                    change.consume()
                    // drive -= delta.y * rango / ancho  (en UI 0..1: -delta.y / ancho)
                    latestSet((latestUi - drag.y / size.width).coerceIn(0f, 1f))
                }
            },
    ) {
        val w = size.width
        val h = size.height
        val mid = h / 2f
        val drive = distDriveValue(type, driveDb)
        val n = 160
        drawLine(Color.White.copy(alpha = 0.10f), Offset(0f, mid), Offset(w, mid), 1f)
        drawLine(Color.White.copy(alpha = 0.06f), Offset(w / 2f, 0f), Offset(w / 2f, h), 1f)
        val path = Path()
        for (k in 0 until n) {
            val t = k / (n - 1f)
            val v = 2f * t - 1f
            val result = DIST_DRAW_PERCENT * distDriven(type, v, drive)
            val px = t * w
            val py = (1f - result) * mid
            drawLine(line.copy(alpha = 0.18f), Offset(px, mid), Offset(px, py), w / n + 1f) // relleno al centro
            if (k == 0) path.moveTo(px, py) else path.lineTo(px, py)
        }
        drawPath(path, line, style = Stroke(width = 2.5f))
    }
}

@Composable
private fun DistortionFilterGraph(cutoffUi: Float, resonanceUi: Float, blendUi: Float, color: Color, active: Boolean) {
    val line = if (active) color else VC.powerOff
    val midi = FX_SPECS.getValue("distortion_filter_cutoff").let { it.lo + cutoffUi * (it.hi - it.lo) }
    val blend = FX_SPECS.getValue("distortion_filter_blend").let { it.lo + blendUi * (it.hi - it.lo) }
    Canvas(
        Modifier
            .fillMaxWidth()
            .height(72.dp)
            .clip(RoundedCornerShape(3.dp))
            .background(VC.bodyHeading),
    ) {
        val w = size.width
        val h = size.height
        val n = 160
        val path = Path()
        for (k in 0 until n) {
            val t = k / (n - 1f)
            val y = distFilterResponseY(2f * t - 1f, midi, resonanceUi, blend).coerceIn(-1.2f, 1.2f)
            val px = t * w
            val py = (1f - y) * h / 2f
            drawLine(line.copy(alpha = 0.18f), Offset(px, h), Offset(px, py), w / n + 1f) // relleno desde abajo
            if (k == 0) path.moveTo(px, py) else path.lineTo(px, py)
        }
        drawPath(path, line, style = Stroke(width = 2.5f))
    }
}

@Composable
private fun DistortionControls(fx: VitalEffectID) {
    val synth = LocalSynth.current
    val c = fx.color
    val on = synth.fxEnabled(fx)
    val type = synth.i("distortion_type").coerceIn(0, fxDistortionTypeNames.lastIndex)
    val order = synth.i("distortion_filter_order").coerceIn(0, 2)
    val driveSpec = FX_SPECS.getValue("distortion_drive")
    val driveUi = synth.f("distortion_drive", driveSpec.def)
    val cutUi = synth.f("distortion_filter_cutoff", FX_SPECS.getValue("distortion_filter_cutoff").def)
    val resUi = synth.f("distortion_filter_resonance", FX_SPECS.getValue("distortion_filter_resonance").def)
    val blendUi = synth.f("distortion_filter_blend", FX_SPECS.getValue("distortion_filter_blend").def)

    FxColumn {
        FxChipRow("TYPE", fxDistortionTypeNames, type, c) { synth.setI("distortion_type", it) }
        DistortionTransferGraph(type, driveUi, c, on) { ui ->
            synth.setF("distortion_drive", ui, driveSpec.lo + ui * (driveSpec.hi - driveSpec.lo))
        }
        KnobRow {
            FxKnob("DRIVE", "distortion_drive", c)
            FxKnob("MIX", "distortion_mix", c, autoOn = "distortion_on")
        }
        FxChipRow("FILTER", fxDistortionFilterOrderNames, order, c) { synth.setI("distortion_filter_order", it) }
        DistortionFilterGraph(cutUi, resUi, blendUi, c, on && order != 0)
        Row(Modifier.alpha(if (order == 0) 0.55f else 1f).fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            FxKnob("CUTOFF", "distortion_filter_cutoff", c)
            FxKnob("RESONANCE", "distortion_filter_resonance", c)
            FxKnob("BLEND", "distortion_filter_blend", c)
        }
    }
}

// ───────────────────────── Compresor multibanda (EffectsInterfaceView.swift) ─────────────────────────

/** Perilla por banda: valor RAW del motor (umbral dB, ratio, ganancia dB) mapeado a 0..1. */
@Composable
private fun CompKnob(label: String, key: String, lo: Float, hi: Float, color: Color, units: String = "", mult: Float = 1f) {
    val synth = LocalSynth.current
    val raw = synth.f(key, COMP_DEFAULTS[key] ?: lo)
    val span = abs(hi - lo) * mult
    val real = KnobReal(
        lo * mult, hi * mult, units.trim(), if (span >= 100f) 0 else 1, null,
        { (lo + it.coerceIn(0f, 1f) * (hi - lo)) * mult },
        { (((it / mult) - lo) / (hi - lo)).coerceIn(0f, 1f) },
        { fxFormat(it, units) },
    )
    VitalKnob(
        label = label,
        value = ((raw - lo) / (hi - lo)).coerceIn(0f, 1f),
        onValueChange = { v -> synth.setF(key, lo + v.coerceIn(0f, 1f) * (hi - lo)) },
        size = 32.dp,
        color = color,
        valueText = fxFormat(raw * mult, units),
        real = real,
        showsValue = true,
    )
}

private fun compressorBandVisible(bands: Int, band: String): Boolean = when (bands) {
    1 -> band != "high"
    2 -> band != "low"
    3 -> band == "band"
    else -> true
}

@Composable
private fun CompressorBandColumn(band: String, title: String, color: Color, modifier: Modifier) {
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Box(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(3.dp))
                .background(VC.bodyHeading)
                .padding(vertical = 4.dp),
            contentAlignment = Alignment.Center,
        ) { Txt(title, size = 9f, color = VC.bodyText, letterSpacing = 1f) }
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            CompKnob("UP TH", "compressor_${band}_upper_threshold", -80f, 0f, color, " dB")
            CompKnob("UP RT", "compressor_${band}_upper_ratio", 0f, 1f, color, "%", 100f)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            CompKnob("LO TH", "compressor_${band}_lower_threshold", -80f, 0f, color, " dB")
            CompKnob("LO RT", "compressor_${band}_lower_ratio", -1f, 1f, color, "%", 100f)
        }
        CompKnob("GAIN", "compressor_${band}_gain", -30f, 30f, color, " dB")
    }
}

@Composable
private fun CompressorControls(fx: VitalEffectID) {
    val synth = LocalSynth.current
    val bands = synth.i("compressor_enabled_bands").coerceIn(0, 3)
    val c = fx.color

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        // Modo: Multiband / Low / High / Single
        Row(
            Modifier.horizontalScroll(rememberScrollState()),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Txt("MODE", size = 8f, color = VC.labelText, modifier = Modifier.padding(end = 4.dp))
            fxCompressorModeNames.forEachIndexed { idx, name ->
                Chip(name, selected = bands == idx, selectedBg = c, size = 9f, padH = 8.dp, padV = 6.dp) {
                    synth.setI("compressor_enabled_bands", idx)
                }
            }
        }

        KnobRow {
            FxKnob("MIX", "compressor_mix", c)
            FxKnob("ATTACK", "compressor_attack", c)
            FxKnob("RELEASE", "compressor_release", c)
            Spacer(Modifier.width(40.dp))
        }

        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.Top) {
            if (compressorBandVisible(bands, "low")) CompressorBandColumn("low", "LOW", c, Modifier.weight(1f))
            if (compressorBandVisible(bands, "band")) {
                CompressorBandColumn("band", if (bands == 3) "SINGLE" else "BAND", c, Modifier.weight(1f))
            }
            if (compressorBandVisible(bands, "high")) CompressorBandColumn("high", "HIGH", c, Modifier.weight(1f))
        }
    }
}

// ───────────────────────── Tarjeta independiente OTT ─────────────────────────

@Composable
private fun OttCard() {
    val synth = LocalSynth.current
    val color = VitalEffectID.COMPRESSOR.color
    val active = synth.ottActive()
    val shape = RoundedCornerShape(5.dp)

    fun dbText(ui: Float) = String.format(Locale.US, "%+.1f dB", (ui - 0.5f) * 24f)
    fun pctText(ui: Float) = "${(ui * 100f).toInt()}%"

    val time = synth.f("ott_time", 0.5f)
    val upward = synth.f("ott_upward", 0.8f)
    val downward = synth.f("ott_downward", 0.9f)
    val inGain = synth.f("ott_in", 0.5f)
    val outGain = synth.f("ott_out", 0.5f)
    val depth = synth.f("compressor_mix", 1f)

    fun setOttUi(key: String, v: Float) {
        synth.setUi(key, v.coerceIn(0f, 1f))
        if (synth.ottActive()) synth.applyOtt()
    }

    Column(
        Modifier
            .fillMaxWidth()
            .alpha(if (active) 1f else 0.85f)
            .clip(shape)
            .background(VC.widgetBg)
            .border(1.dp, color.copy(alpha = if (active) 0.6f else 0.2f), shape)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(
                Modifier
                    .size(22.dp)
                    .tap { synth.toggleOtt() },
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    Modifier
                        .size(11.dp)
                        .clip(CircleShape)
                        .background(if (active) color else VC.powerOff)
                )
            }
            Txt("OTT", size = 12f, color = VC.bodyText, weight = FontWeight.Black, letterSpacing = 1f)
            Txt("MULTIBAND UPWARD / DOWNWARD", size = 8f, color = VC.labelText, weight = FontWeight.Normal)
            Spacer(Modifier.weight(1f))
            Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                Chip("OFF", selected = !active, selectedBg = VC.powerOff, selectedText = VC.bodyText, size = 9f, padH = 8.dp, padV = 5.dp) {
                    if (active) synth.toggleOtt()
                }
                Chip("ON", selected = active, selectedBg = color, size = 9f, padH = 8.dp, padV = 5.dp) {
                    if (!active) synth.toggleOtt()
                }
            }
        }

        KnobRow {
            VitalKnob(
                label = "DEPTH", value = depth,
                onValueChange = { synth.setF("compressor_mix", it.coerceIn(0f, 1f)) },
                size = 40.dp, color = color, valueText = pctText(depth), real = KnobReal.percent(), showsValue = true,
            )
            VitalKnob(
                label = "TIME", value = time, onValueChange = { setOttUi("ott_time", it) },
                size = 40.dp, color = color, valueText = pctText(time), real = KnobReal.percent(), showsValue = true,
            )
            VitalKnob(
                label = "UPWARD", value = upward, onValueChange = { setOttUi("ott_upward", it) },
                size = 40.dp, color = color, valueText = pctText(upward), real = KnobReal.percent(), showsValue = true,
            )
            VitalKnob(
                label = "DOWNWARD", value = downward, onValueChange = { setOttUi("ott_downward", it) },
                size = 40.dp, color = color, valueText = pctText(downward), real = KnobReal.percent(), showsValue = true,
            )
            VitalKnob(
                label = "IN GAIN", value = inGain, onValueChange = { setOttUi("ott_in", it) },
                size = 40.dp, color = color, valueText = dbText(inGain), real = KnobReal.linear(-12f, 12f, "dB", 1), showsValue = true,
            )
            VitalKnob(
                label = "OUT GAIN", value = outGain, onValueChange = { setOttUi("ott_out", it) },
                size = 40.dp, color = color, valueText = dbText(outGain), real = KnobReal.linear(-12f, 12f, "dB", 1), showsValue = true,
            )
        }
    }
}

// ───────────────────────── Paneles inferiores (AUEffectsExtraPanel) ─────────────────────────

@Composable
private fun FxBlockHeader(text: String, color: Color) {
    Txt(
        text = text,
        size = 9f,
        color = color,
        letterSpacing = 1f,
        modifier = Modifier
            .fillMaxWidth()
            .background(VC.bodyHeading)
            .padding(horizontal = 8.dp, vertical = 5.dp),
    )
}

@Composable
private fun FxTempoStepper(label: String, value: Int, color: Color, onChange: (Int) -> Unit) {
    val maxIdx = max(0, fxTempoNames.size - 1)
    val idx = value.coerceIn(0, maxIdx)
    Row(
        Modifier
            .clip(RoundedCornerShape(3.dp))
            .background(VC.widgetBg),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        KnobLabel(label)
        Box(Modifier.size(20.dp, 22.dp).tap { onChange(max(0, idx - 1)) }, contentAlignment = Alignment.Center) {
            Chevron(0, VC.labelText)
        }
        Txt(fxTempoNames[idx], size = 9f, color = color, mono = true, align = TextAlign.Center, modifier = Modifier.width(34.dp))
        Box(Modifier.size(20.dp, 22.dp).tap { onChange(min(maxIdx, idx + 1)) }, contentAlignment = Alignment.Center) {
            Chevron(1, VC.labelText)
        }
    }
}

@Composable
private fun FxVDivider() {
    Box(
        Modifier
            .width(1.dp)
            .fillMaxHeight()
            .background(Color.White.copy(alpha = 0.08f))
    )
}

@Composable
private fun FxExtraPanel() {
    val synth = LocalSynth.current
    val delayColor = VitalEffectID.DELAY.color
    val flangerColor = VitalEffectID.FLANGER.color
    val phaserColor = VitalEffectID.PHASER.color
    val compColor = VitalEffectID.COMPRESSOR.color
    val distColor = VitalEffectID.DISTORTION.color

    val delayTempo = synth.i("delay_tempo", 9)
    val delayAuxTempo = synth.i("delay_aux_tempo", 9)
    val bands = synth.i("compressor_enabled_bands")
    val filterOrder = synth.i("distortion_filter_order").coerceIn(0, 2)

    Panel(Modifier.fillMaxWidth()) {
        Row(
            Modifier
                .horizontalScroll(rememberScrollState())
                .height(IntrinsicSize.Min),
            verticalAlignment = Alignment.Top,
        ) {
            // DELAY TEMPO (MAIN / AUX) — Vital limita ambos tempos a 4…12
            Column(Modifier.width(150.dp)) {
                FxBlockHeader("DELAY TEMPO", delayColor)
                Column(Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    FxTempoStepper("MAIN", delayTempo, delayColor) {
                        synth.setB("delay_sync", true)
                        synth.setI("delay_tempo", it.coerceIn(4, 12))
                    }
                    FxTempoStepper("AUX", delayAuxTempo, delayColor) {
                        synth.setB("delay_aux_sync", true)
                        synth.setI("delay_aux_tempo", it.coerceIn(4, 12))
                    }
                }
            }
            FxVDivider()

            // FLANGER / PHASER (FLG FREQ / PHS FREQ)
            Column(Modifier.width(140.dp)) {
                FxBlockHeader("FLANGER / PHASER", flangerColor)
                Row(Modifier.padding(8.dp), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    FxKnob(
                        "FLG FREQ", "flanger_frequency", flangerColor, size = 34.dp,
                        modDest = "flanger_frequency", syncOff = "flanger_sync",
                    )
                    FxKnob(
                        "PHS FREQ", "phaser_frequency", phaserColor, size = 34.dp,
                        modDest = "phaser_frequency", syncOff = "phaser_sync",
                    )
                }
            }
            FxVDivider()

            // COMPRESSOR MODE (SINGLE / MULTIBAND OTT)
            Column(Modifier.width(130.dp)) {
                FxBlockHeader("COMPRESSOR MODE", compColor)
                Column(Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Chip(
                        "SINGLE", selected = bands == 3, selectedBg = compColor,
                        modifier = Modifier.fillMaxWidth(), padV = 5.dp,
                    ) { synth.setCompressorModeOtt(false) }
                    Chip(
                        "MULTIBAND (OTT)", selected = bands == 0, selectedBg = compColor,
                        modifier = Modifier.fillMaxWidth(), padV = 5.dp,
                    ) { synth.setCompressorModeOtt(true) }
                }
            }
            FxVDivider()

            // DISTORTION FILTER (OFF / PRE / POST, CUTOFF, RES, BLEND)
            Column(Modifier.width(260.dp)) {
                FxBlockHeader("DISTORTION FILTER", distColor)
                Row(
                    Modifier
                        .padding(8.dp)
                        .alpha(if (filterOrder == 0) 0.55f else 1f),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        fxDistortionFilterOrderNames.forEachIndexed { idx, name ->
                            Chip(
                                name, selected = filterOrder == idx, selectedBg = distColor,
                                modifier = Modifier.width(44.dp), padH = 0.dp, padV = 3.dp,
                            ) { synth.setI("distortion_filter_order", idx) }
                        }
                    }
                    FxKnob("CUTOFF", "distortion_filter_cutoff", distColor, size = 34.dp, modDest = "distortion_filter_cutoff")
                    FxKnob("RES", "distortion_filter_resonance", distColor, size = 34.dp, modDest = "distortion_filter_resonance")
                    FxKnob("BLEND", "distortion_filter_blend", distColor, size = 34.dp, modDest = "distortion_filter_blend")
                }
            }
        }
    }
}
