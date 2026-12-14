package com.vitalsynth

import android.content.Context
import android.util.Base64
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

/* ═════════════════════════════════════════════════════════════════════
 *  VoiceCards.kt — port 1:1 de VitalAU/VitalAUComponents.swift
 *
 *  CONTRATO CON EL MOTOR (SynthEngine.setParam):
 *    · Nombres = parámetros de Vital (osc_1_level, filter_1_cutoff, env_1_attack…).
 *    · Valor 0..1 normalizado, SALVO estos que se envían ya convertidos
 *      (igual que hace VitalAUViewModel en iOS):
 *        - filter_N_cutoff        → nota MIDI 8 … 136 (CUTOFF_MIN/MAX_NOTE de filter_map.py)
 *        - filter_N_keytrack      → -1 … 1
 *        - filter_N_blend         → 0 … 2   (knob × 2; el JNI escribe el valor crudo de Vital)
 *        - osc_N_wave_frame       → 0 … 255 (knob × 256, como WTPos × 256 de mapping.py)
 *        - osc_N_unison_detune    → 0 … 10  (knob × 10, como 10 × UniDet de mapping.py)
 *        - env_N_attack/decay/release → raw 0 … 2.37842 (tiempo = raw^4 s)
 *        - env_N_hold             → raw 0 … 1.41421
 *        - env_N_delay            → raw 0 … 1.41421 (igual que hold)
 *        - env_N_*_power          → -20 … 20 (env_power de mapping.py)
 *        - lfo_N_frequency        → log2(Hz) = -7 … 9
 *        - osc_N_transpose / sample_transpose → semitonos enteros
 *        - osc_N_pan / sample_pan / osc_N_tune → -1 … 1
 *        - random_N_frequency     → log2(Hz) = -7 … 9   (igual que lfo_N_frequency)
 *    · Enteros (modelo, tipo, destino, nº de voces, sync…) viajan como Float entero.
 *
 *  INTEGRACIÓN CON WavetableEditorDialog.kt:
 *    · OSC n abre WavetableEditorDialog(oscillatorIndex = n-1, onDismiss = …) con EDIT.
 *    · [WavetableCache] (definido aquí) lo invalida el diálogo tras cada commit al motor;
 *      la onda del OSC se redibuja leyendo VitalNativeExt.fetchTable(osc).
 *    · SMP: VitalNativeExt.loadNoise(type) → 0 WHITE · 1 PINK · 2 BROWN.
 *
 *  ANILLO DE MODULACIÓN (VitalKnob):
 *    · Lee SynthState.modsByDest, que se sincroniza con engine.listModulationsJSON()
 *      (ver SynthEngine.listModulationsJSON() más abajo) y con lo hecho desde la UI.
 *    · Arrastrar la corona del knob (o tocarla) ajusta el monto; tocar la insignia (E1, L2…)
 *      abre el panel de monto con −/+, deslizador, origen y REMOVE.
 * ═════════════════════════════════════════════════════════════════════ */

// ───────────────────────── Theme (VitalColors) ─────────────────────────

object VC {
    val background = Color(0xFF202326)
    val body = Color(0xFF34373A)
    val bodyHeading = Color(0xFF2C2F32)
    val widgetBg = Color(0xFF16181B)
    val headerBg = Color(0xFF1A1C1F)
    val panelEdge = Color.White.copy(alpha = 0.06f)
    val accent = Color(0xFFAA88FF)
    val accentDim = Color(0xFF6E7276)
    val modTeal = Color(0xFF1DE9B6)
    val gold = Color(0xFFFFB040)          // warmOrange: filtros / curvas doradas
    val bodyText = Color(0xFFDCDFDF)
    val labelText = Color(0xFF787C80)
    val rotaryBody = Color(0xFF222528)
    val rotaryBorder = Color(0xFF44474A)
    val powerOff = Color(0xFF484A4D)
    val modRing = Color(0xFF50E66E)
    val rec = Color(0xFFFF4B4B)
}

// ───────────────────────── State ─────────────────────────

// ───────────────────────── Modulaciones (anillo del knob) ─────────────────────────

/** Una conexión de modulación tal como la muestra el anillo del knob. [amount] está en escala UI (ver [uiModAmount]). */
data class ModConn(
    val source: String,
    val destination: String,
    val amount: Float,
    val bipolar: Boolean = false,
    val bypass: Boolean = false,
)

/** Curva `warp_amount` de mapping.py por tipo de distorsión de Vital (solo para el valor base del knob AMT). */
private fun warpAmountCurve(distType: Int, uiVal: Float): Float {
    val s = kotlin.math.sign(uiVal)
    val a = kotlin.math.abs(uiVal).coerceIn(0f, 1f)
    return s * when (distType) {
        0 -> 0f                               // "Off" → zero en mapping.py
        1, 2 -> kotlin.math.min(1f, 1.3f * a) // Sync / Sync 1/2 Win. (tipo 1) y Sync Window (tipo 2) → sync
        7 -> a.pow(1.8f)                      // FM <- OSC (from B) → fm_osc de mapping.py
        9 -> a.pow(0.8f)                      // FM <- SMP (Noise) → fm
        8 -> kotlin.math.min(1f, 1.8f * a)    // FM <- OSC 3 (FM Sub) → fm_sub
        else -> a                             // same
    }
}

/** wave_frame crudo de Vital (0…255): mapping.py usa WTPos × 256 y Vital lo limita a 255. */
internal fun waveFrameRaw(ui: Float): Float = (ui * 256f).coerceIn(0f, 255f)

/** unison_detune crudo de Vital (0…10): mapping.py usa 10 × UniDet. */
private fun unisonDetuneRaw(ui: Float): Float = ui.coerceIn(0f, 1f) * 10f

/** En OSC 3 el tipo 8 es FM <- OSC 2, así que usa la misma curva que el tipo 7. */
private fun curveDistType(osc: Int, distType: Int): Int = if (osc == 3 && distType == 8) 7 else distType

// Incluye el filtro FX: mismo rango 8…136 (EffectsTabFull: filter_fx_cutoff), así que el monto usa el mismo span de Serum.
private val filterCutoffDestRegex = Regex("filter_(?:[12]|fx)_cutoff")
private val filterFormantXDestRegex = Regex("filter_([12])_formant_x")
internal val filterFormantYDestRegex = Regex("filter_[12]_formant_y")
private val filterBlendTransposeDestRegex = Regex("filter_[12]_blend_transpose")
private val oscDistAmountDestRegex = Regex("osc_([123])_distortion_amount")
private val filterResonanceDestRegex = Regex("filter_([12])_resonance")

/** Marca para [modAmountScale]: la resonancia del filtro es el feedback con signo de un Comb (filter_map.map_resonance). */
private const val COMB_SIGNED_RESONANCE = 1

/** serum_cutoff_span() / 128 de mapping.py: cutoff estándar sobre los 128 (8…136) semitonos de Vital. */
private val CUTOFF_MOD_SCALE: Float = (12.0 * kotlin.math.ln(22050.0 / 8.0) / kotlin.math.ln(2.0) / 128.0).toFloat()

/** filter_map.modulation_routes: Formant usa cutoff_span / (135 - 8) para formant_x. */
private val FORMANT_CUTOFF_MOD_SCALE: Float = (12.0 * kotlin.math.ln(22050.0 / 8.0) / kotlin.math.ln(2.0) / 127.0).toFloat()

/** filter_map.modulation_routes: Comb blend transpose usa cutoff_span / 84 (0…84 semitonos). */
private val BLEND_TRANSPOSE_MOD_SCALE: Float = (12.0 * kotlin.math.ln(22050.0 / 8.0) / kotlin.math.ln(2.0) / 84.0).toFloat()

/** Destino de la modulación de cutoff según los modelos Vital de filter_map.py (Comb y Flange van a cutoff). */
private fun filterCutoffModDestination(filter: Int, model: Int): String = when (model) {
    5 -> "filter_${filter}_formant_x" // MODEL_FORMANT
    else -> "filter_${filter}_cutoff"
}

/**
 * FM <- OSC (tipo 7): ENV 2 -> FM medida contra Serum (C2, FM 57 %, ENV 2 al 5 %, tutorial de Serum). Primera pasada: ×1.3
 * (+1.40 rad en Vital contra +1.80 rad de Serum). Segunda pasada, con el piso estático restado en las tomas del 5/10/15 %:
 * el aporte de la ENV de Serum al 5 % equivale a ~8.6 % en Vital (interpolando 5 %→42 Hz, 10 %→112 Hz), o sea ~×1.7 sobre lo anterior → 1.3 × 1.7 ≈ 2.2.
 * Con 2.2 el monto de pantalla satura el motor (±1) a partir de ~45 %: el FM llega al máximo antes que en Serum.
 * La forma de la caída (curva -2.0 de Serum, coincide) la aplica el motor por conexión env -> FM; ENV y knob DEC CRV siguen lineales.
 * El knob de FM conserva su exponente 1.8 (warpAmountCurve / inversa 1 / 1.8).
 */
private const val FM_OSC_MOD_SCALE = 2.2f

/** Escala del monto de modulación por destino: filter_map.modulation_routes y warp_mod_scale. */
private fun modAmountScale(destination: String, distType: Int): Float = when {
    filterCutoffDestRegex.matches(destination) -> CUTOFF_MOD_SCALE
    filterFormantXDestRegex.matches(destination) -> FORMANT_CUTOFF_MOD_SCALE
    filterBlendTransposeDestRegex.matches(destination) -> BLEND_TRANSPOSE_MOD_SCALE
    oscDistAmountDestRegex.matches(destination) -> when (distType) {
        1, 2 -> 1.3f
        7 -> FM_OSC_MOD_SCALE
        8 -> 1.5f
        else -> 1f
    }
    // filter_map.modulation_routes: resonancia de Comb (estilo % 3 == 0) = 0.5 + 0.5 × res → el monto va × 0.5.
    filterResonanceDestRegex.matches(destination) -> if (distType == COMB_SIGNED_RESONANCE) 0.5f else 1f
    else -> 1f
}

/**
 * Monto en pantalla (-1…1) → monto que recibe el motor. mapping.py multiplica el monto por la escala del destino
 * (cutoff: span de Serum / 128; Formant X: span / 127; Comb blend transpose: span / 84;
 * osc_N_distortion_amount: warp_mod_scale según el tipo) y Vital limita a ±1.
 * [distType] debe venir ya pasado por [curveDistType].
 */
internal fun engineModAmount(ui: Float, destination: String, distType: Int = 0): Float =
    (ui * modAmountScale(destination, distType)).coerceIn(-1f, 1f)

/** Inversa de [engineModAmount]. */
internal fun uiModAmount(engineValue: Float, destination: String, distType: Int = 0): Float =
    (engineValue / modAmountScale(destination, distType)).coerceIn(-1f, 1f)

/** env_1 → E1 · lfo_2 → L2 · random_3 → R3 · macro_control_4 → M4 (AUModSourceDrag.shortName). */
fun modShortName(source: String): String {
    val number = source.substringAfterLast('_', "")
    return when {
        source.startsWith("env_") -> "E$number"
        source.startsWith("lfo_") -> "L$number"
        source.startsWith("random_") -> "R$number"
        source.startsWith("macro_control_") -> "M$number"
        source == "mod_wheel" -> "MW"
        else -> source.take(3).uppercase()
    }
}

/** AUModSourceDrag.longName. */
fun modLongName(source: String): String =
    source.replace("macro_control", "macro").replace("random", "rnd").replace('_', ' ').uppercase()

private fun modPercent(amount: Float): String {
    val p = (amount * 100f).roundToInt()
    return if (p > 0) "+$p %" else "$p %"
}

private object NoWrapper
private val wrapperCache = java.util.WeakHashMap<SynthEngine, Any>()

/** WrapperSynthEngine guarda el VitalEngineWrapper en un campo privado: se lo localiza por tipo. */
private fun wrapperOf(engine: SynthEngine): VitalEngineWrapper? = synchronized(wrapperCache) {
    val cached = wrapperCache[engine]
    if (cached != null) return@synchronized cached as? VitalEngineWrapper
    val found: VitalEngineWrapper? = try {
        var c: Class<*>? = engine.javaClass
        var res: VitalEngineWrapper? = null
        while (c != null && res == null) {
            for (f in c.declaredFields) {
                if (VitalEngineWrapper::class.java.isAssignableFrom(f.type)) {
                    f.isAccessible = true
                    res = f.get(engine) as? VitalEngineWrapper
                    if (res != null) break
                }
            }
            c = c.superclass
        }
        res
    } catch (_: Throwable) {
        null
    }
    wrapperCache[engine] = found ?: NoWrapper
    found
}

/** engine.listModulationsJSON(): array de {source, destination, amount, bipolar, stereo, bypass, power, index}. */
fun SynthEngine.listModulationsJSON(): String = modulationsJsonOrNull() ?: "[]"

/** null = este motor no puede listar modulaciones (p. ej. NoopSynthEngine). */
internal fun SynthEngine.modulationsJsonOrNull(): String? = try {
    wrapperOf(this)?.listModulationsJSON()
} catch (_: Throwable) {
    null
}

val LocalSynth = staticCompositionLocalOf<SynthState> { error("SynthState not provided") }

class SynthState(val engine: SynthEngine) {
    private val values = mutableStateMapOf<String, Float>()

    var armedSource by mutableStateOf<String?>(null)
        private set
    var recording by mutableStateOf(false)
        private set
    var keysOn by mutableStateOf(true)
    var patchName by mutableStateOf("Init")

    /** El motor puede rellenarlo (buffer del sampler) para dibujar la onda SMP. */
    var sampleDisplay by mutableStateOf(FloatArray(0))

    /** Nombre del wavetable cargado por oscilador (vacío = forma básica). */
    val wavetableNames = mutableStateListOf("", "", "")

    /** Origen actual del sampler (WHITE / PINK / BROWN o vacío). */
    var sampleName by mutableStateOf("")

    /** true si el último intento de cargar ruido falló (motor sin JNI de ruido / sin arrancar). */
    var noiseFailed by mutableStateOf(false)

    /** Conexiones de modulación por destino (para el anillo de cada knob). */
    var modsByDest by mutableStateOf<Map<String, List<ModConn>>>(emptyMap())
        private set

    /** Filas creadas/tocadas desde la UI: se conservan aunque el monto llegue a 0 (el motor las desconecta). */
    private val pinnedMods = HashSet<String>()

    /** true mientras se arrastra un monto: el sondeo del motor no pisa lo que se ve en pantalla. */
    var modEditing = false
        private set

    /** La Activity lo asigna; abre el selector de archivos para el OSC (0..2). */
    var requestWavetable: ((Int) -> Unit)? = null

    fun f(name: String, def: Float = 0f): Float = values[name] ?: def
    fun i(name: String, def: Int = 0): Int = (values[name] ?: def.toFloat()).roundToInt()
    fun b(name: String, def: Boolean = false): Boolean = (values[name] ?: if (def) 1f else 0f) >= 0.5f

    /** [ui] es el valor del knob; [engineValue] lo que recibe el motor. */
    fun setF(name: String, ui: Float, engineValue: Float = ui) {
        values[name] = ui
        engine.setParam(name, engineValue)
    }

    fun setI(name: String, v: Int) {
        values[name] = v.toFloat()
        engine.setParam(name, v.toFloat())
    }

    fun setB(name: String, on: Boolean) {
        values[name] = if (on) 1f else 0f
        engine.setParam(name, if (on) 1f else 0f)
    }

    /** Solo UI (no llega al motor). */
    fun setUi(name: String, v: Float) {
        values[name] = v
    }

    fun arm(source: String) {
        armedSource = source
    }

    fun cancelArm() {
        armedSource = null
    }

    private fun modKey(source: String, destination: String) = "$source>$destination"

    fun modsTo(destination: String): List<ModConn> = modsByDest[destination] ?: emptyList()

    /** Monto en pantalla → motor (1:1, igual que route() de mapping.py). */
    private fun engineModAmount(destination: String, uiAmount: Float): Float {
        return engineModAmount(uiAmount, destination, modDistType(destination))
    }

    /** Inversa de [engineModAmount]. */
    private fun uiModAmount(destination: String, engineAmount: Float): Float {
        return uiModAmount(engineAmount, destination, modDistType(destination))
    }

    /**
     * Tipo de warp efectivo (curva) del oscilador dueño de osc_N_distortion_amount (o marca de Comb para la resonancia);
     * 0 para cualquier otro destino. Es la tercera entrada de [engineModAmount] / [uiModAmount]; MATRIX la usa para
     * leer los montos del motor con la misma escala que los anillos de los knobs.
     */
    fun modDistType(destination: String): Int {
        filterResonanceDestRegex.matchEntire(destination)?.groupValues?.get(1)?.toInt()?.let { filter ->
            return if (combSignedResonance(filter)) COMB_SIGNED_RESONANCE else 0
        }
        val osc = oscDistAmountDestRegex.matchEntire(destination)?.groupValues?.get(1)?.toInt() ?: return 0
        return curveDistType(osc, i("osc_${osc}_distortion_type", 0))
    }

    /** filter_map.map_resonance: en Comb (modelo 6) con estilo % 3 == 0 Vital saca el signo del feedback de la resonancia (0.5 = nada). */
    fun combSignedResonance(filter: Int): Boolean =
        i("filter_${filter}_model", 0) == 6 && i("filter_${filter}_style", 0) % 3 == 0

    /** Resonancia en pantalla (0…1) → valor crudo de Vital para el filtro [filter] según su modelo/estilo actuales. */
    fun filterResonanceRaw(filter: Int, ui: Float): Float {
        val r = ui.coerceIn(0f, 1f)
        return if (combSignedResonance(filter)) 0.5f + 0.5f * r else r
    }

    /** Reenvía resonancia y sus modulaciones (y las de Formant X/Y, cuyo signo de Y depende del estilo); llamar tras cambiar modelo o estilo del filtro. */
    fun resyncFilterResonance(filter: Int) {
        val dest = "filter_${filter}_resonance"
        engine.setParam(dest, filterResonanceRaw(filter, f(dest, 0.10f)))
        resendMods(dest)
        syncFormantPosition(filter)
        resendMods("filter_${filter}_formant_x")
    }

    /**
     * filter_map.apply_var / formant_xy_from_cutoff: en Formant el cutoff del knob se traduce a la posición del
     * cuadrado de vocales: t = (nota - 8) / (135 - 8); X = t; Y = t (Formant-I) o 1 - t (Formant-II, estilo AIUO).
     */
    fun syncFormantPosition(filter: Int) {
        if (i("filter_${filter}_model", 0) != 5) return
        val note = cutoffNote(f("filter_${filter}_cutoff", 0.75f))
        val t = ((note - 8f) / (135f - 8f)).coerceIn(0f, 1f)
        engine.setParam("filter_${filter}_formant_x", t)
        engine.setParam("filter_${filter}_formant_y", if (i("filter_${filter}_style", 0) == 1) 1f - t else t)
    }

    /** Cambia el modelo del filtro y mueve las modulaciones del cutoff al destino del modelo nuevo (cutoff ↔ formant_x/y). */
    fun setFilterModel(filter: Int, model: Int) {
        val old = i("filter_${filter}_model", 0)
        val oldDest = filterCutoffModDestination(filter, old)
        val newDest = filterCutoffModDestination(filter, model)
        setI("filter_${filter}_model", model)
        if (oldDest == newDest) return
        for (m in modsTo(oldDest).toList()) {
            removeMod(m.source, oldDest)
            setModAmount(m.source, newDest, m.amount)
        }
    }

    /**
     * filter_map.modulation_routes (rol formant): el cutoff modula formant_x y también formant_y con el mismo paso
     * (span / 127); el signo de Y es negativo en Formant-II (estilo AIUO = 1) y positivo en el resto.
     * Envía la modulación de [destination] y, si es formant_x, la de su compañera formant_y.
     */
    private fun sendModulation(source: String, destination: String, ui: Float) {
        engine.setModulation(source, destination, engineModAmount(destination, ui))
        val filter = filterFormantXDestRegex.matchEntire(destination)?.groupValues?.get(1)?.toInt() ?: return
        val sign = if (i("filter_${filter}_style", 0) == 1) -1f else 1f
        engine.setModulation(source, "filter_${filter}_formant_y", engineModAmount(destination, ui) * sign)
    }

    /** Cambia el tipo de distorsión y reenvía AMT (con la curva del tipo nuevo) y sus modulaciones. */
    fun setDistortionType(osc: Int, distType: Int) {
        setI("osc_${osc}_distortion_type", distType)
        val dest = "osc_${osc}_distortion_amount"
        values[dest]?.let { setF(dest, it, warpAmountCurve(curveDistType(osc, distType), it)) }
        resendMods(dest)
    }

    /** Reenvía las modulaciones activas de [destination] con el tipo y la base actuales. */
    fun resendMods(destination: String) {
        modsTo(destination)
            .filter { it.amount != 0f && !it.bypass }
            .forEach { setModAmount(it.source, it.destination, it.amount) }
    }

    fun beginModEdit() {
        modEditing = true
    }

    fun endModEdit() {
        modEditing = false
    }

    /** Botón LINK + tocar knob: conecta con monto inicial 0.5 (igual que assignModulation en iOS). */
    fun assignMod(destination: String) {
        val src = armedSource ?: return
        armedSource = null
        val existing = modsTo(destination).firstOrNull { it.source == src }
        if (existing != null && existing.amount != 0f) return
        setModAmount(src, destination, 0.5f)
    }

    /** Monto en escala UI (-1…1). 0 desconecta en el motor pero deja la fila para poder volver a subirlo. */
    fun setModAmount(source: String, destination: String, ui: Float) {
        val amount = ui.coerceIn(-1f, 1f)
        pinnedMods.add(modKey(source, destination))
        val list = modsTo(destination)
        val old = list.firstOrNull { it.source == source }
        val row = (old ?: ModConn(source, destination, amount)).copy(amount = amount)
        val newList = if (old == null) list + row else list.map { if (it.source == source) row else it }
        modsByDest = modsByDest + (destination to newList)
        sendModulation(source, destination, amount)
    }

    fun removeMod(source: String, destination: String) {
        pinnedMods.remove(modKey(source, destination))
        val newList = modsTo(destination).filterNot { it.source == source }
        modsByDest = if (newList.isEmpty()) modsByDest - destination else modsByDest + (destination to newList)
        sendModulation(source, destination, 0f)
    }

    /** JSON crudo del motor (null si no se puede leer). Llamar fuera del hilo principal. */
    fun readEngineModulations(): String? = engine.modulationsJsonOrNull()

    /** Sincroniza modsByDest con engine.listModulationsJSON() (misma lógica que refreshModulations de iOS). */
    fun applyEngineModulations(json: String) {
        val arr = try {
            JSONArray(json)
        } catch (_: Throwable) {
            return
        }
        val current = modsByDest.values.flatten()
        val rows = ArrayList<ModConn>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val src = o.optString("source", "")
            val dst = o.optString("destination", "")
            if (src.isEmpty() || dst.isEmpty()) continue
            if (filterFormantYDestRegex.matches(dst)) continue // compañera interna de formant_x (ver sendModulation)
            val engineAmount = o.optDouble("amount", 0.0).toFloat()
            // Si el valor en pantalla produce lo que el motor informa, se conserva (evita saltos por redondeos).
            val kept = current.firstOrNull {
                it.source == src && it.destination == dst &&
                    abs(engineModAmount(dst, it.amount) - engineAmount) < 0.00001f
            }?.amount
            rows += ModConn(
                src, dst, kept ?: uiModAmount(dst, engineAmount),
                bipolar = o.optBoolean("bipolar", false),
                bypass = o.optBoolean("bypass", false),
            )
        }
        val result = rows.filter {
            it.amount != 0f || it.bypass || modKey(it.source, it.destination) in pinnedMods
        }.toMutableList()
        for (old in current) {
            // Si el monto convertido al motor es 0, el motor la desconecta: la fila fijada se conserva.
            if (abs(engineModAmount(old.destination, old.amount)) < 0.00001f &&
                modKey(old.source, old.destination) in pinnedMods &&
                result.none { it.source == old.source && it.destination == old.destination }
            ) result += old
        }
        val grouped = result.groupBy { it.destination }
        if (grouped != modsByDest) modsByDest = grouped
    }

    fun toggleRecording() {
        if (!recording) {
            if (engine.startRecording()) recording = true
        } else {
            engine.stopRecording()
            recording = false
        }
    }

    fun resetToInit() {
        armedSource = null
        engine.resetToInit()
        values.clear()   // los controles vuelven a sus valores por defecto, no a los del patch anterior
        for (i in wavetableNames.indices) wavetableNames[i] = ""
        patchName = "Init"
        pinnedMods.clear()
        modsByDest = emptyMap()
        sampleName = ""
        noiseFailed = false
        sampleDisplay = FloatArray(0)
        for (i in wavetableNames.indices) WavetableCache.invalidate(i)   // redibuja las tablas que dejó INIT
    }

    // ───────────────────────── Compatibilidad con PresetBrowserDialog.kt ─────────────────────────
    // Solo tocan los valores de pantalla (`values`); no envían nada al motor ni cambian ninguna escala.

    /** Foto de los valores de UI (escala de pantalla, no del motor) para guardarla dentro del preset. */
    fun uiSnapshot(): Map<String, Float> {
        val out = LinkedHashMap<String, Float>()
        for ((key, v) in values) if (v.isFinite()) out[key] = v
        return out
    }

    /** Restaura una foto guardada por [uiSnapshot]. Solo UI: no llega al motor (los crudos ya se enviaron). */
    fun restoreUi(saved: Map<String, Float>) {
        for ((key, v) in saved) if (v.isFinite()) values[key] = v
    }

    /**
     * Inversa de las escalas que usan los controles de este archivo: convierte valores CRUDOS del motor
     * (como los que trae un .vital) a la escala de pantalla de cada perilla. Solo toca la UI.
     * Las claves ausentes en [raw] y las que no pertenecen a este archivo quedan como están.
     */
    fun syncUiFromRaw(raw: Map<String, Float>) {
        fun rv(key: String): Float? = raw[key]?.takeIf { it.isFinite() }
        fun put(key: String, ui: Float) {
            if (ui.isFinite()) values[key] = ui
        }
        fun putInt(key: String) {
            rv(key)?.let { put(key, it.roundToInt().toFloat()) }
        }
        fun putLinear(key: String) {
            rv(key)?.let { put(key, it.coerceIn(0f, 1f)) }
        }
        fun putBipolar(key: String) {   // ui × 2 − 1 = raw
            rv(key)?.let { put(key, ((it + 1f) / 2f).coerceIn(0f, 1f)) }
        }
        fun putScaled(key: String, divisor: Float) {   // ui × divisor = raw
            rv(key)?.let { put(key, (it / divisor).coerceIn(0f, 1f)) }
        }
        fun putLog2Rate(key: String) {   // ui × 16 − 7 = log2(Hz)
            rv(key)?.let { put(key, ((it + 7f) / 16f).coerceIn(0f, 1f)) }
        }

        // Osciladores
        for (n in 1..3) {
            fun k(suffix: String) = "osc_${n}_$suffix"
            for (suffix in listOf(
                "on", "destination", "transpose", "waveform", "unison_voices", "spectral_morph_type", "distortion_type",
            )) putInt(k(suffix))
            putLinear(k("level"))
            putBipolar(k("pan"))
            putBipolar(k("tune"))
            putScaled(k("wave_frame"), 256f)        // waveFrameRaw: ui × 256
            putScaled(k("unison_detune"), 10f)      // unisonDetuneRaw: ui × 10
            putLinear(k("unison_blend"))
            putLinear(k("phase"))
            putLinear(k("spectral_morph_amount"))
            // Inversa de warpAmountCurve según el tipo de distorsión efectivo (con tipo 0 el motor siempre recibe 0).
            rv(k("distortion_amount"))?.let { amount ->
                val type = curveDistType(n, rv(k("distortion_type"))?.roundToInt() ?: i(k("distortion_type"), 0))
                if (type == 0) return@let
                val a = abs(amount).coerceIn(0f, 1f)
                val ui = when (type) {
                    1, 2 -> (a / 1.3f).coerceAtMost(1f)
                    7 -> a.pow(1f / 1.8f)
                    9 -> a.pow(1f / 0.8f)
                    8 -> (a / 1.5f).coerceAtMost(1f)
                    else -> a
                }
                put(k("distortion_amount"), kotlin.math.sign(amount) * ui)
            }
        }

        // Sampler
        for (key in listOf("sample_on", "sample_loop", "sample_transpose", "sample_destination")) putInt(key)
        putLinear("sample_level")
        putBipolar("sample_pan")

        // Filtros
        for (n in 1..2) {
            fun k(suffix: String) = "filter_${n}_$suffix"
            for (suffix in listOf("on", "model", "style")) putInt(k(suffix))
            if (n == 2) putInt("filter_2_filter_input")
            val model = rv(k("model"))?.roundToInt() ?: i(k("model"), 0)
            val style = rv(k("style"))?.roundToInt() ?: i(k("style"), 0)
            // Inversa de cutoffNote: nota MIDI → Hz → posición logarítmica 8 Hz … 22.05 kHz.
            rv(k("cutoff"))?.let { note ->
                val hz = 440.0 * 2.0.pow((note.toDouble() - 69.0) / 12.0)
                val knob = kotlin.math.ln(hz / 8.0) / kotlin.math.ln(22050.0 / 8.0)
                put(k("cutoff"), knob.toFloat().coerceIn(0f, 1f))
            }
            // Inversa de filterResonanceRaw: en Comb con estilo % 3 == 0 el crudo es 0.5 + 0.5 × res.
            rv(k("resonance"))?.let { res ->
                val ui = if (model == 6 && style % 3 == 0) (res - 0.5f) / 0.5f else res
                put(k("resonance"), ui.coerceIn(0f, 1f))
            }
            putScaled(k("drive"), 20f)              // ui × 20
            putScaled(k("blend"), 2f)               // filterBlendRaw: ui × 2
            putLinear(k("mix"))
            putBipolar(k("keytrack"))
            rv(k("formant_transpose"))?.let { put(k("formant_transpose"), ((it + 12f) / 24f).coerceIn(0f, 1f)) }
            putScaled(k("blend_transpose"), 84f)    // ui × 84
            // Chip de pendiente: solo cuando (modelo, estilo, blend) coincide con una de las pendientes de FilterSlope.
            rv(k("blend"))?.let { blendRaw ->
                if (model == 0 || model == 2) {
                    val blendUi = (blendRaw / 2f).coerceIn(0f, 1f)
                    FilterSlope.values()
                        .lastOrNull { it.model == model && it.style == style && abs(it.presetBlend - blendUi) < 0.01f }
                        ?.let { put(k("slope_ui"), it.ordinal.toFloat()) }
                }
            }
        }

        // Macros
        for (n in 1..4) putLinear("macro_control_$n")

        // Volumen maestro: el motor lo guarda cuadrático (0…7399.44); la perilla VOL del header es la raíz.
        rv("volume")?.let { put("volume", kotlin.math.sqrt(it.coerceAtLeast(0f) / 7399.4404f).coerceIn(0f, 1f)) }

        // Envolventes: inversas de pow(1.25) con ENV_TIME_MAX y de la curva -17.5 × (ui − 0.5) (+ offsets de ENV 1)
        for (n in 1..6) {
            fun k(stage: String) = "env_${n}_$stage"
            fun timeUi(rawTime: Float): Float = (rawTime.coerceAtLeast(0f) / ENV_TIME_MAX).coerceIn(0f, 1f).pow(1f / 1.25f)
            fun curveUi(rawPower: Float, offset: Float): Float = (0.5f - (rawPower - offset) / 17.5f).coerceIn(0f, 1f)
            for (stage in listOf("delay", "attack", "hold", "decay", "release")) {
                rv(k(stage))?.let { put(k(stage), timeUi(it)) }
            }
            putLinear(k("sustain"))
            rv(k("attack_power"))?.let { put(k("attack_power"), curveUi(it, if (n == 1) 3f else 0f)) }
            rv(k("decay_power"))?.let { put(k("decay_power"), curveUi(it, if (n == 1) 2f else 0f)) }
            rv(k("release_power"))?.let { put(k("release_power"), curveUi(it, if (n == 1) 2f else 0f)) }
        }

        // LFOs
        for (n in 1..8) {
            fun k(suffix: String) = "lfo_${n}_$suffix"
            for (suffix in listOf("smooth_mode", "sync", "tempo", "sync_type")) putInt(k(suffix))
            putLog2Rate(k("frequency"))
            putLinear(k("phase"))
            putLinear(k("amount"))
            putScaled(k("fade_time"), 4f)           // ui × 4
            putScaled(k("delay_time"), 4f)          // ui × 4
        }

        // Random
        for (n in 1..4) {
            fun k(suffix: String) = "random_${n}_$suffix"
            for (suffix in listOf("style", "sync", "tempo", "stereo")) putInt(k(suffix))
            putLog2Rate(k("frequency"))
        }
    }
}

// ───────────────────────── Small helpers ─────────────────────────

private const val TWO_PI = 6.2831855f

@Composable
fun Txt(
    text: String,
    size: Float = 8f,
    color: Color = VC.bodyText,
    weight: FontWeight = FontWeight.Bold,
    mono: Boolean = false,
    letterSpacing: Float = 0f,
    align: TextAlign = TextAlign.Unspecified,
    maxLines: Int = 1,
    modifier: Modifier = Modifier,
) {
    BasicText(
        text = text,
        modifier = modifier,
        style = TextStyle(
            color = color,
            fontSize = size.sp,
            fontWeight = weight,
            fontFamily = if (mono) FontFamily.Monospace else FontFamily.Default,
            letterSpacing = letterSpacing.sp,
            textAlign = align,
        ),
        maxLines = maxLines,
        overflow = TextOverflow.Ellipsis,
    )
}

fun Modifier.tap(onClick: () -> Unit): Modifier = composed {
    clickable(
        interactionSource = remember { MutableInteractionSource() },
        indication = null,
        onClick = onClick,
    )
}

private fun Modifier.widget(): Modifier {
    val shape = RoundedCornerShape(3.dp)
    return this
        .clip(shape)
        .background(VC.widgetBg)
        .border(1.dp, Color.Black.copy(alpha = 0.45f), shape)
}

@Composable
fun Panel(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    val shape = RoundedCornerShape(5.dp)
    Box(
        modifier
            .clip(shape)
            .background(VC.body)
            .border(1.dp, VC.panelEdge, shape)
    ) { content() }
}

@Composable
fun KnobLabel(text: String, modifier: Modifier = Modifier) {
    val shape = RoundedCornerShape(2.dp)
    Txt(
        text = text,
        size = 7f,
        color = Color(0xFFEBEBEB),
        weight = FontWeight.SemiBold,
        letterSpacing = 0.5f,
        modifier = modifier
            .clip(shape)
            .background(Color(0xFF1C1C1C))
            .border(1.dp, Color.White.copy(alpha = 0.08f), shape)
            .padding(horizontal = 5.dp, vertical = 2.dp),
    )
}

@Composable
private fun KnobValue(text: String) {
    Txt(
        text = text,
        size = 8.5f,
        color = VC.bodyText.copy(alpha = 0.85f),
        weight = FontWeight.Medium,
        mono = true,
        modifier = Modifier.height(11.dp),
    )
}

@Composable
private fun ColHeader(text: String) {
    Box(
        Modifier
            .fillMaxWidth()
            .background(VC.bodyHeading)
            .padding(vertical = 5.dp),
        contentAlignment = Alignment.Center,
    ) { KnobLabel(text) }
}

@Composable
private fun VDivider() {
    Box(
        Modifier
            .width(1.dp)
            .fillMaxHeight()
            .background(Color.White.copy(alpha = 0.08f))
    )
}

/** dir: 0 ◀ · 1 ▶ · 2 ▲ · 3 ▼ */
@Composable
fun Chevron(dir: Int, color: Color, modifier: Modifier = Modifier, boxSize: Dp = 8.dp) {
    Canvas(modifier.size(boxSize)) {
        val w = this.size.width
        val h = this.size.height
        val p = Path()
        when (dir) {
            0 -> { p.moveTo(w * 0.7f, h * 0.1f); p.lineTo(w * 0.3f, h * 0.5f); p.lineTo(w * 0.7f, h * 0.9f) }
            1 -> { p.moveTo(w * 0.3f, h * 0.1f); p.lineTo(w * 0.7f, h * 0.5f); p.lineTo(w * 0.3f, h * 0.9f) }
            2 -> { p.moveTo(w * 0.1f, h * 0.7f); p.lineTo(w * 0.5f, h * 0.3f); p.lineTo(w * 0.9f, h * 0.7f) }
            else -> { p.moveTo(w * 0.1f, h * 0.3f); p.lineTo(w * 0.5f, h * 0.7f); p.lineTo(w * 0.9f, h * 0.3f) }
        }
        drawPath(p, color, style = Stroke(1.6.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
}

@Composable
fun Chip(
    text: String,
    selected: Boolean,
    selectedBg: Color,
    modifier: Modifier = Modifier,
    size: Float = 8f,
    padH: Dp = 5.dp,
    padV: Dp = 4.dp,
    selectedText: Color = VC.rotaryBody,
    onClick: () -> Unit,
) {
    Txt(
        text = text,
        size = size,
        color = if (selected) selectedText else VC.labelText,
        align = TextAlign.Center,
        modifier = modifier
            .clip(RoundedCornerShape(2.dp))
            .background(if (selected) selectedBg else VC.bodyHeading)
            .tap(onClick)
            .padding(horizontal = padH, vertical = padV),
    )
}

@Composable
private fun PowerLed(on: Boolean, color: Color, onToggle: () -> Unit) {
    Box(
        Modifier
            .size(16.dp, 28.dp)
            .tap(onToggle),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(if (on) color else VC.powerOff)
        )
    }
}

@Composable
fun LinkButton(source: String, compact: Boolean = false) {
    val synth = LocalSynth.current
    Box(
        Modifier
            .clip(RoundedCornerShape(3.dp))
            .background(VC.modRing)
            .tap { synth.arm(source) }
            .then(if (compact) Modifier.size(18.dp) else Modifier.height(24.dp).padding(horizontal = 8.dp)),
        contentAlignment = Alignment.Center,
    ) {
        if (compact) {
            Canvas(Modifier.size(10.dp)) {
                val w = this.size.width
                val h = this.size.height
                val sw = 1.4.dp.toPx()
                val r = CornerRadius(h * 0.22f)
                drawRoundRect(Color.Black, Offset(0f, h * 0.30f), androidx.compose.ui.geometry.Size(w * 0.62f, h * 0.40f), r, Stroke(sw))
                drawRoundRect(Color.Black, Offset(w * 0.38f, h * 0.30f), androidx.compose.ui.geometry.Size(w * 0.62f, h * 0.40f), r, Stroke(sw))
            }
        } else {
            Txt("LINK", 8f, Color.Black, FontWeight.Black)
        }
    }
}

// ───────────────────────── Knob ─────────────────────────

private fun knobText(v: Float, lo: Float, hi: Float, unit: String): String {
    if (lo == 0f && hi == 1f) return "${(v * 100f).roundToInt()}%"
    var real = lo + v * (hi - lo)
    val span = abs(hi - lo)
    val dec = if (span >= 100f) 0 else if (span >= 10f) 1 else 2
    if (abs(real) < 0.5f * 10f.pow(-dec)) real = 0f
    val body = String.format(Locale.US, if (lo < 0f) "%+.${dec}f" else "%.${dec}f", real)
    return if (unit.isEmpty()) body else "$body $unit"
}

fun percentLabel(v: Float): String = "${(v * 100f).roundToInt()} %"

// ───────────────────────── Valor real + edición exacta (doble tap) ─────────────────────────

/**
 * Rango real de un control: lo que se muestra debajo del knob y lo que se escribe en el diálogo de doble tap.
 * [toReal] lleva el valor del knob (0…1) a la unidad real y [fromReal] hace el camino inverso; la conversión a la escala
 * interna del motor sigue siendo la de cada onValueChange (setF(nombre, ui, valorMotor)), así que aquí solo se vuelve a knob.
 */
class KnobReal(
    val lo: Float,
    val hi: Float,
    val unit: String = "",
    val decimals: Int = 1,
    val hint: String? = null,
    val toReal: (Float) -> Float,
    val fromReal: (Float) -> Float,
    val fmt: ((Float) -> String)? = null,
    /** Texto del diálogo de valor exacto → valor real (null = inválido). Sin parser se acepta solo un número. */
    val parseInput: ((String) -> Float?)? = null,
) {
    fun clamp(real: Float): Float = real.coerceIn(min(lo, hi), max(lo, hi))

    fun format(real: Float): String {
        fmt?.let { return it(real) }
        var r = real
        if (abs(r) < 0.5f * 10f.pow(-decimals)) r = 0f
        val body = String.format(Locale.US, if (lo < 0f) "%+.${decimals}f" else "%.${decimals}f", r)
        return if (unit.isEmpty()) body else "$body $unit"
    }

    companion object {
        fun linear(lo: Float, hi: Float, unit: String = "", decimals: Int = 1, hint: String? = null) = KnobReal(
            lo, hi, unit, decimals, hint,
            { lo + it.coerceIn(0f, 1f) * (hi - lo) },
            { if (hi == lo) 0f else ((it - lo) / (hi - lo)).coerceIn(0f, 1f) },
        )

        fun percent() = linear(0f, 100f, "%", 0)
    }
}

/** Mismo rango que muestra [knobText] cuando el knob no declara un [KnobReal]. */
internal fun defaultKnobReal(lo: Float, hi: Float, unit: String): KnobReal {
    if (lo == 0f && hi == 1f) return KnobReal.percent()
    val span = abs(hi - lo)
    return KnobReal.linear(lo, hi, unit, if (span >= 100f) 0 else if (span >= 10f) 1 else 2)
}

/** Una modulación activa sobre el control: [amountUi] en -1…1 y [apply] recibe el nuevo monto (-1…1). */
class KnobModEdit(val label: String, val amountUi: Float, val apply: (Float) -> Unit)

/** Hz con kHz a partir de 1000 (misma presentación que cutoffLabel). */
internal fun knobHzText(hz: Float): String = when {
    hz < 1f -> String.format(Locale.US, "%.3f Hz", hz)
    hz < 10f -> String.format(Locale.US, "%.2f Hz", hz)
    hz < 100f -> String.format(Locale.US, "%.1f Hz", hz)
    hz < 999.5f -> "${hz.roundToInt()} Hz"
    else -> String.format(Locale.US, "%.1f kHz", hz / 1000f)
}

/** Diálogo con un campo numérico: el valor se limita a [lo]…[hi] antes de aplicarlo. */
@Composable
fun ExactValueDialog(
    title: String,
    unit: String,
    lo: Float,
    hi: Float,
    decimals: Int,
    initial: Float,
    hint: String? = null,
    onApply: (Float) -> Unit,
    onDismiss: () -> Unit,
    parseInput: ((String) -> Float?)? = null,
) {
    val a = min(lo, hi)
    val b = max(lo, hi)
    val start = String.format(Locale.US, "%.${decimals}f", initial.coerceIn(a, b))
    var field by remember { mutableStateOf(TextFieldValue(start, TextRange(0, start.length))) }
    val focus = remember { FocusRequester() }
    val typed = field.text.trim().replace(',', '.')
    val parsed = (if (parseInput != null) parseInput(typed) else typed.toFloatOrNull())?.takeIf { it.isFinite() }
    fun apply() {
        if (parsed != null) {
            onApply(parsed.coerceIn(a, b))
            onDismiss()
        }
    }
    LaunchedEffect(Unit) {
        delay(80)
        try { focus.requestFocus() } catch (_: Throwable) { }
    }
    Dialog(onDismissRequest = onDismiss) {
        Column(
            Modifier
                .clip(RoundedCornerShape(6.dp))
                .background(VC.body)
                .border(1.dp, VC.panelEdge, RoundedCornerShape(6.dp))
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Txt(title, 10f, VC.bodyText)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                BasicTextField(
                    value = field,
                    onValueChange = { field = it },
                    singleLine = true,
                    textStyle = TextStyle(color = VC.bodyText, fontSize = 16.sp, fontFamily = FontFamily.Monospace),
                    cursorBrush = SolidColor(VC.accent),
                    keyboardOptions = KeyboardOptions(keyboardType = if (parseInput != null) KeyboardType.Text else KeyboardType.Decimal, imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { apply() }),
                    modifier = Modifier
                        .weight(1f)
                        .focusRequester(focus)
                        .clip(RoundedCornerShape(3.dp))
                        .background(VC.widgetBg)
                        .padding(horizontal = 8.dp, vertical = 8.dp),
                )
                if (unit.isNotEmpty()) Txt(unit, 11f, VC.labelText)
            }
            val rangeText = String.format(Locale.US, "%.${decimals}f … %.${decimals}f", a, b) + if (unit.isEmpty()) "" else " $unit"
            Txt("RANGO  $rangeText", 8f, VC.labelText, FontWeight.Normal, maxLines = 2)
            if (hint != null) Txt(hint, 7.5f, VC.labelText, FontWeight.Normal, maxLines = 4)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Chip("CANCELAR", false, VC.accent, Modifier.weight(1f), size = 9f, padV = 7.dp) { onDismiss() }
                Chip("APLICAR", parsed != null, VC.accent, Modifier.weight(1f), size = 9f, padV = 7.dp, selectedText = Color.Black) { apply() }
            }
        }
    }
}

/**
 * Doble tap sobre un control. Sin modulaciones abre directo el campo del valor base ([real], min…max).
 * Con modulaciones muestra primero el selector: CONTROL BASE o el ring de cada modulación (monto -100…+100 %).
 */
@Composable
fun KnobExactEdit(
    title: String,
    real: KnobReal,
    norm: Float,
    mods: List<KnobModEdit>,
    onBase: (Float) -> Unit,
    onDismiss: () -> Unit,
) {
    var stage by remember { mutableIntStateOf(if (mods.isEmpty()) -1 else -2) }   // -2 selector · -1 base · ≥0 índice de ring
    when {
        stage == -2 -> Dialog(onDismissRequest = onDismiss) {
            Column(
                Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .background(VC.body)
                    .border(1.dp, VC.panelEdge, RoundedCornerShape(6.dp))
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Txt("EDITAR · $title", 10f, VC.bodyText)
                Txt(
                    "CONTROL BASE   ${real.format(real.toReal(norm))}", 9f, VC.bodyText, mono = true,
                    modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(3.dp)).background(VC.widgetBg)
                        .tap { stage = -1 }.padding(horizontal = 10.dp, vertical = 9.dp),
                )
                mods.forEachIndexed { i, m ->
                    Txt(
                        "RING  ${m.label}   ${String.format(Locale.US, "%+d %%", (m.amountUi * 100f).roundToInt())}", 9f, VC.modRing, mono = true,
                        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(3.dp)).background(VC.widgetBg)
                            .tap { stage = i }.padding(horizontal = 10.dp, vertical = 9.dp),
                    )
                }
                Chip("CANCELAR", false, VC.accent, Modifier.fillMaxWidth(), size = 9f, padV = 7.dp) { onDismiss() }
            }
        }
        stage == -1 -> ExactValueDialog(
            title = title, unit = real.unit, lo = real.lo, hi = real.hi, decimals = real.decimals,
            initial = real.toReal(norm), hint = real.hint,
            onApply = { onBase(real.fromReal(real.clamp(it))) },
            onDismiss = onDismiss,
            parseInput = real.parseInput,
        )
        else -> {
            val m = mods.getOrNull(stage)
            if (m == null) onDismiss() else ExactValueDialog(
                title = "$title · ${m.label}", unit = "%", lo = -100f, hi = 100f, decimals = 0,
                initial = m.amountUi * 100f, hint = "Monto de modulación (ring).",
                onApply = { m.apply((it / 100f).coerceIn(-1f, 1f)) },
                onDismiss = onDismiss,
            )
        }
    }
}

@Composable
fun VitalKnob(
    label: String,
    value: Float,
    onValueChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    size: Dp = 44.dp,
    color: Color = VC.accent,
    modDestination: String? = null,
    valueText: String? = null,
    minValue: Float = 0f,
    maxValue: Float = 1f,
    unit: String = "",
    showsValue: Boolean = false,
    compactValue: Boolean = false,
    real: KnobReal? = null,
) {
    val synth = LocalSynth.current
    val density = LocalDensity.current.density
    val latestValue by rememberUpdatedState(value)
    val latestChange by rememberUpdatedState(onValueChange)
    val latestDest by rememberUpdatedState(modDestination)
    val armed = synth.armedSource != null && modDestination != null
    val spec = real ?: defaultKnobReal(minValue, maxValue, unit)
    val text = valueText ?: (if (real != null) real.format(real.toReal(value)) else knobText(value, minValue, maxValue, unit))
    val v = value.coerceIn(0f, 1f)

    // Anillo de modulación: conexiones hacia este destino (solo recompone si cambian las suyas).
    val conns by remember(modDestination) {
        derivedStateOf { modDestination?.let { synth.modsTo(it) } ?: emptyList() }
    }
    var selectedSource by remember(modDestination) { mutableStateOf<String?>(null) }
    val active = conns.firstOrNull { it.source == selectedSource }
        ?: conns.firstOrNull { it.amount != 0f }
        ?: conns.firstOrNull()
    val latestActive by rememberUpdatedState(active)
    var showAmount by remember { mutableStateOf(false) }
    var editOpen by remember { mutableStateOf(false) }

    Column(
        modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Box(Modifier.size(size)) {
            Canvas(
                Modifier
                    .fillMaxSize()
                    .pointerInput(Unit) {
                        detectTapGestures(onTap = { pos ->
                            val d = latestDest
                            val a = latestActive
                            if (d != null && synth.armedSource != null) {
                                synth.assignMod(d)
                            } else if (d != null && a != null) {
                                // Tocar la corona mueve el extremo del rango a esa posición (iOS).
                                val cx = this.size.width / 2f
                                val cy = this.size.height / 2f
                                if (hypot(pos.x - cx, pos.y - cy) >= 0.62f * cx) {
                                    val degrees = atan2(pos.x - cx, -(pos.y - cy)) * 180f / PI.toFloat()
                                    val position = ((degrees + 135f) / 270f).coerceIn(0f, 1f)
                                    val offset = position - latestValue.coerceIn(0f, 1f)
                                    val amount = if (a.bipolar) abs(offset) * 2f * (if (a.amount < 0f) -1f else 1f) else offset
                                    selectedSource = a.source
                                    synth.setModAmount(a.source, d, amount)
                                }
                            }
                        }, onDoubleTap = { editOpen = true })
                    }
                    .pointerInput(Unit) {
                        var acc = 0f
                        var ringMode = false
                        var ringSource = ""
                        var ringStart = 0f
                        detectVerticalDragGestures(
                            onDragStart = { pos ->
                                val a = latestActive
                                val cx = this.size.width / 2f
                                val cy = this.size.height / 2f
                                // Corona exterior = monto de modulación; centro = valor del knob.
                                ringMode = a != null && latestDest != null &&
                                    hypot(pos.x - cx, pos.y - cy) >= 0.62f * cx
                                if (ringMode && a != null) {
                                    ringSource = a.source
                                    ringStart = a.amount
                                    acc = 0f
                                    selectedSource = a.source
                                    synth.beginModEdit()
                                } else {
                                    acc = latestValue
                                }
                            },
                            onDragEnd = {
                                if (ringMode) synth.endModEdit()
                                ringMode = false
                            },
                            onDragCancel = {
                                if (ringMode) synth.endModEdit()
                                ringMode = false
                            },
                            onVerticalDrag = { change, dy ->
                                change.consume()
                                if (ringMode) {
                                    val d = latestDest
                                    if (d != null) {
                                        acc += -dy / (200f * density)
                                        synth.setModAmount(ringSource, d, ringStart + acc)
                                    }
                                } else {
                                    acc = (acc - dy / (200f * density)).coerceIn(0f, 1f)
                                    latestChange(acc)
                                }
                            },
                        )
                    }
            ) {
                val sw = 3.dp.toPx()
                val w = this.size.width
                val arcTopLeft = Offset(sw / 2f, sw / 2f)
                val arcSize = Size(w - sw, w - sw)
                drawArc(VC.rotaryBorder, 135f, 270f, false, arcTopLeft, arcSize, style = Stroke(sw, cap = StrokeCap.Round))
                if (v > 0f) {
                    drawArc(color, 135f, 270f * v, false, arcTopLeft, arcSize, style = Stroke(sw, cap = StrokeCap.Round))
                }
                val bodyR = w / 2f - 5.dp.toPx()
                drawCircle(VC.rotaryBody, bodyR)
                drawCircle(VC.rotaryBorder, bodyR, style = Stroke(1.dp.toPx()))
                val ang = ((v * 270f - 135f) * PI.toFloat() / 180f)
                val rr = w / 2f - 9.dp.toPx()
                drawCircle(
                    Color.White,
                    1.5.dp.toPx(),
                    Offset(center.x + rr * sin(ang), center.y - rr * cos(ang)),
                )
                if (armed) drawCircle(VC.modRing, w / 2f - 1.dp.toPx(), style = Stroke(2.dp.toPx()))

                // Anillo verde de modulación activa (ModRingLayer de iOS).
                val a = active
                if (a != null) {
                    val ringR = w / 2f + 2.5.dp.toPx()
                    val rs = 2.5.dp.toPx()
                    val tl = Offset(center.x - ringR, center.y - ringR)
                    val sz = Size(ringR * 2f, ringR * 2f)
                    val fade = if (a.bypass) 0.35f else 1f
                    drawArc(VC.modRing.copy(alpha = 0.22f * fade), 135f, 270f, false, tl, sz, style = Stroke(rs, cap = StrokeCap.Round))
                    val end = if (a.bipolar) v + a.amount / 2f else v + a.amount
                    val start = if (a.bipolar) v - a.amount / 2f else v
                    val low = min(start, end).coerceIn(0f, 1f)
                    val high = max(start, end).coerceIn(0f, 1f)
                    if (high > low) {
                        drawArc(VC.modRing.copy(alpha = fade), 135f + 270f * low, 270f * (high - low), false, tl, sz, style = Stroke(rs, cap = StrokeCap.Round))
                    }
                    val endAng = (end.coerceIn(0f, 1f) * 270f - 135f) * PI.toFloat() / 180f
                    drawCircle(
                        VC.modRing.copy(alpha = fade), 2.25.dp.toPx(),
                        Offset(center.x + ringR * sin(endAng), center.y - ringR * cos(endAng)),
                    )
                }
            }

            if (editOpen) {
                KnobExactEdit(
                    title = label.ifEmpty { modDestination?.replace('_', ' ')?.uppercase() ?: "VALOR" },
                    real = spec,
                    norm = value,
                    mods = if (modDestination == null) emptyList() else conns.map { c ->
                        KnobModEdit("${modShortName(c.source)} ${modLongName(c.source)}", c.amount) { amt ->
                            synth.beginModEdit()
                            selectedSource = c.source
                            synth.setModAmount(c.source, modDestination, amt)
                            synth.endModEdit()
                        }
                    },
                    onBase = { latestChange(it) },
                    onDismiss = { editOpen = false },
                )
            }
            if (active != null) {
                KnobModBadge(
                    text = modShortName(active.source) + if (conns.size > 1) "+${conns.size - 1}" else "",
                    bypass = active.bypass,
                    modifier = Modifier.align(Alignment.TopEnd),
                ) { showAmount = true }
                if (showAmount && modDestination != null) {
                    ModAmountPopup(
                        destination = modDestination,
                        conns = conns,
                        active = active,
                        onSelect = { selectedSource = it },
                        onRemoved = { showAmount = false; selectedSource = null },
                        onDismiss = { showAmount = false },
                    )
                }
            }
        }
        // Doble tap sobre la etiqueta o el valor = mismo editor exacto que el doble tap sobre el knob.
        val labelTap = Modifier.pointerInput(Unit) { detectTapGestures(onDoubleTap = { editOpen = true }) }
        if (showsValue && compactValue && label.isNotEmpty()) {
            Row(labelTap, horizontalArrangement = Arrangement.spacedBy(3.dp), verticalAlignment = Alignment.CenterVertically) {
                KnobLabel(label)
                KnobValue(text)
            }
        } else if (label.isNotEmpty() || showsValue) {
            Column(labelTap, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (label.isNotEmpty()) KnobLabel(label)
                if (showsValue) KnobValue(text)
            }
        }
    }
}

/** Insignia verde (E1, L2, R3…): al tocarla se abre el panel de monto. */
@Composable
private fun KnobModBadge(text: String, bypass: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Txt(
        text = text,
        size = 6.5f,
        color = Color.Black,
        weight = FontWeight.Black,
        mono = true,
        modifier = modifier
            .clip(RoundedCornerShape(2.dp))
            .background(VC.modRing.copy(alpha = if (bypass) 0.5f else 1f))
            .tap(onClick)
            .padding(horizontal = 2.5.dp, vertical = 1.5.dp),
    )
}

/** Coloca el popup bajo el ancla; si no cabe, lo sube. Siempre dentro de la ventana. */
private class BelowAnchorProvider(private val gapPx: Int) : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize,
    ): IntOffset {
        val x = (anchorBounds.left + anchorBounds.width / 2 - popupContentSize.width / 2)
            .coerceIn(0, max(0, windowSize.width - popupContentSize.width))
        var y = anchorBounds.bottom + gapPx
        if (y + popupContentSize.height > windowSize.height) y = anchorBounds.top - gapPx - popupContentSize.height
        return IntOffset(x, y.coerceAtLeast(0))
    }
}

/** Controles del monto: origen, −/+, deslizador -100…+100 %, a cero y quitar. */
@Composable
private fun ModAmountPopup(
    destination: String,
    conns: List<ModConn>,
    active: ModConn,
    onSelect: (String) -> Unit,
    onRemoved: () -> Unit,
    onDismiss: () -> Unit,
) {
    val s = LocalSynth.current
    val gap = with(LocalDensity.current) { 4.dp.roundToPx() }
    val shape = RoundedCornerShape(5.dp)
    Popup(
        popupPositionProvider = remember(gap) { BelowAnchorProvider(gap) },
        onDismissRequest = onDismiss,
        properties = PopupProperties(focusable = true),
    ) {
        Column(
            Modifier
                .width(204.dp)
                .clip(shape)
                .background(VC.headerBg)
                .border(1.dp, VC.panelEdge, shape)
                .padding(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Txt(
                    destination.uppercase().replace('_', ' '), 8f, VC.labelText,
                    letterSpacing = 0.6f, modifier = Modifier.weight(1f),
                )
                Txt("✕", 10f, VC.labelText, modifier = Modifier.tap(onDismiss).padding(horizontal = 4.dp))
            }
            if (conns.size > 1) {
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                    conns.forEach { c ->
                        Chip(
                            "${modShortName(c.source)} ${modPercent(c.amount)}", c.source == active.source, VC.modRing,
                            size = 7f, padH = 4.dp, padV = 3.dp, selectedText = Color.Black,
                        ) { onSelect(c.source) }
                    }
                }
            }
            Txt("MOD AMOUNT · " + modLongName(active.source), 8f, VC.modRing, letterSpacing = 0.4f)
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SmallButton("−5", Modifier.size(30.dp, 24.dp)) {
                    s.setModAmount(active.source, destination, active.amount - 0.05f)
                }
                Txt(
                    modPercent(active.amount), 13f, VC.modRing, mono = true,
                    align = TextAlign.Center, modifier = Modifier.weight(1f),
                )
                SmallButton("+5", Modifier.size(30.dp, 24.dp)) {
                    s.setModAmount(active.source, destination, active.amount + 0.05f)
                }
            }
            ModAmountSlider(active.amount) { s.setModAmount(active.source, destination, it) }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                SmallButton("0 %", Modifier.weight(1f).height(24.dp)) {
                    s.setModAmount(active.source, destination, 0f)
                }
                Txt(
                    "REMOVE", 8f, VC.rec, mono = true, align = TextAlign.Center,
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(2.dp))
                        .background(VC.bodyHeading)
                        .tap {
                            s.removeMod(active.source, destination)
                            onRemoved()
                        }
                        .padding(vertical = 6.dp),
                )
            }
        }
    }
}

@Composable
private fun ModAmountSlider(amount: Float, onChange: (Float) -> Unit) {
    val s = LocalSynth.current
    val latestChange by rememberUpdatedState(onChange)
    Canvas(
        Modifier
            .fillMaxWidth()
            .height(26.dp)
            .pointerInput(Unit) {
                detectTapGestures { pos ->
                    val a = ((pos.x / this.size.width) * 2f - 1f).coerceIn(-1f, 1f)
                    latestChange((a * 100f).roundToInt() / 100f)
                }
            }
            .pointerInput(Unit) {
                detectHorizontalDragGestures(
                    onDragStart = { s.beginModEdit() },
                    onDragEnd = { s.endModEdit() },
                    onDragCancel = { s.endModEdit() },
                    onHorizontalDrag = { change, _ ->
                        change.consume()
                        val a = ((change.position.x / this.size.width) * 2f - 1f).coerceIn(-1f, 1f)
                        latestChange((a * 100f).roundToInt() / 100f)
                    },
                )
            }
    ) {
        val w = this.size.width
        val h = this.size.height
        val cy = h / 2f
        val th = 4.dp.toPx()
        val pad = 8.dp.toPx()
        val x0 = pad
        val x1 = w - pad
        val xc = (x0 + x1) / 2f
        val xv = xc + amount.coerceIn(-1f, 1f) * (x1 - x0) / 2f
        drawRoundRect(VC.widgetBg, Offset(x0, cy - th / 2f), Size(x1 - x0, th), CornerRadius(th / 2f))
        drawRoundRect(
            VC.modRing.copy(alpha = 0.85f),
            Offset(min(xc, xv), cy - th / 2f), Size(abs(xv - xc), th), CornerRadius(th / 2f),
        )
        drawLine(Color.White.copy(alpha = 0.25f), Offset(xc, cy - 7.dp.toPx()), Offset(xc, cy + 7.dp.toPx()), 1.dp.toPx())
        drawCircle(VC.modRing, 6.dp.toPx(), Offset(xv, cy))
        drawCircle(Color.Black.copy(alpha = 0.35f), 6.dp.toPx(), Offset(xv, cy), style = Stroke(1.dp.toPx()))
    }
}

// ───────────────────────── Drawing helpers ─────────────────────────

private fun DrawScope.drawCurve(
    pts: List<Offset>,
    color: Color,
    fillAlpha: Float,
    fillBaseY: Float,
    mainW: Float = 1.5f,
    glowW: Float = 5f,
    glowAlpha: Float = 0.22f,
    mainAlpha: Float = 0.9f,
) {
    if (pts.size < 2) return
    val line = Path()
    pts.forEachIndexed { i, p -> if (i == 0) line.moveTo(p.x, p.y) else line.lineTo(p.x, p.y) }
    if (fillAlpha > 0f) {
        val fill = Path()
        pts.forEachIndexed { i, p -> if (i == 0) fill.moveTo(p.x, p.y) else fill.lineTo(p.x, p.y) }
        fill.lineTo(pts.last().x, fillBaseY)
        fill.lineTo(pts.first().x, fillBaseY)
        fill.close()
        drawPath(fill, color.copy(alpha = fillAlpha))
    }
    drawPath(line, color.copy(alpha = glowAlpha), style = Stroke(glowW.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
    drawPath(line, color.copy(alpha = mainAlpha), style = Stroke(mainW.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
}

/** Forma básica del oscilador (0 SAW · 1 SIN · 2 TRI · 3 SQ), como WavetableView. */
@Composable
fun WavetableView(waveShape: Int, color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier.widget()) {
        val w = this.size.width
        val h = this.size.height
        val mid = h * 0.5f
        val amp = mid * 0.72f
        val steps = max(2, (w * 2).toInt())
        val pts = ArrayList<Offset>(steps + 1)
        for (i in 0..steps) {
            val t = i / steps.toFloat()
            val phase = (t * 3f) % 1f
            val y = when (waveShape) {
                0 -> mid + (phase * 2f - 1f) * amp
                1 -> mid - sin(phase * TWO_PI) * amp
                2 -> mid - (if (phase < 0.5f) phase * 4f - 1f else 3f - phase * 4f) * amp
                else -> mid - (if (phase < 0.5f) 1f else -1f) * amp
            }
            pts.add(Offset(t * w, y))
        }
        drawCurve(pts, color, 0.18f, h, mainW = 1.5f, glowAlpha = 0.2f, mainAlpha = 0.9f)
    }
}

// ───────────────────────── WavetableCache + onda dinámica ─────────────────────────

/**
 * Cache de miniaturas (hasta 8 cortes de 256 puntos) de la tabla que tiene cada oscilador en el motor.
 * Lo invalida WavetableEditorDialog tras cada commit (WavetableCache.invalidate(osc), osc = 0…2);
 * las vistas de OSC observan [version] y vuelven a leer VitalNativeExt.fetchTable(osc).
 */
/**
 * Un único candado para TODO acceso nativo a tablas (applyTable y fetchTable): antes cada uno iba por su lado y,
 * al elegir una tabla, la lectura de miniaturas se solapaba con la escritura en el motor.
 */
private val wavetableNativeLock = Mutex()

object WavetableCache {
    private const val MAX_SLICES = 8
    private val versions = mutableStateListOf(0, 0, 0)
    private val slices = mutableStateMapOf<Int, List<FloatArray>>()

    fun version(osc: Int): Int = if (osc in 0..2) versions[osc] else 0

    fun slices(osc: Int): List<FloatArray> = slices[osc] ?: emptyList()

    fun invalidate(osc: Int) {
        if (osc !in 0..2) return
        versions[osc] = versions[osc] + 1
    }

    /** Lee la tabla del motor y rehace los cortes. false si el motor aún no tiene tabla. */
    suspend fun load(osc: Int): Boolean {
        if (osc !in 0..2) return false
        val built: List<FloatArray>? = try {
            withContext(Dispatchers.Default) {
                val flat = wavetableNativeLock.withLock { VitalNativeExt.fetchTable(osc) }
                if (flat == null || flat.size < WT_SIZE) null else buildSlices(flat)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
        if (built == null) return false
        slices[osc] = built
        return true
    }

    private fun buildSlices(flat: FloatArray): List<FloatArray> {
        val frames = max(1, min(WT_MAX_FRAMES, flat.size / WT_SIZE))
        val count = min(MAX_SLICES, frames)
        return List(count) { i ->
            val frame = if (count == 1) 0 else i * (frames - 1) / (count - 1)
            val base = frame * WT_SIZE
            FloatArray(WT_DISPLAY) { j -> flat[base + j * (WT_SIZE - 1) / (WT_DISPLAY - 1)] }
        }
    }
}

/** Pila de cortes en perspectiva (Wavetable3DView de iOS). */
@Composable
fun Wavetable3DView(frames: List<FloatArray>, color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier.widget()) {
        val n = frames.size
        if (n == 0) return@Canvas
        val w = this.size.width
        val h = this.size.height
        val depthY = if (n > 1) h * 0.28f / (n - 1) else 0f
        val depthX = if (n > 1) w * 0.12f / (n - 1) else 0f
        val drawW = w - depthX * (n - 1)
        val amp = (h - depthY * (n - 1)) * 0.40f
        val frontMY = if (n > 1) h * 0.70f else h * 0.5f
        val cols = max(2, drawW.toInt())
        for (fi in 0 until n) {
            val slice = frames[fi]
            val ns = slice.size
            if (ns < 2) continue
            val t = fi / max(n - 1, 1).toFloat()
            val depth = (n - 1 - fi).toFloat()
            val origX = depth * depthX
            val midY = frontMY - depth * depthY
            val opacity = 0.25f + 0.75f * t
            val path = Path()
            for (si in 0..cols) {
                val pct = si / cols.toFloat()
                val sIdx = min((pct * (ns - 1)).toInt(), ns - 1)
                val px = origX + pct * drawW
                val py = midY - slice[sIdx] * amp
                if (si == 0) path.moveTo(px, py) else path.lineTo(px, py)
            }
            drawPath(path, color.copy(alpha = opacity * 0.22f), style = Stroke(4.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
            drawPath(
                path, color.copy(alpha = opacity),
                style = Stroke((if (fi == n - 1) 1.5f else 1.0f).dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
            )
        }
    }
}

/**
 * Onda del oscilador leída del motor vía WavetableCache. Mientras no haya tabla
 * (motor arrancando / JNI sin parche) cae a la forma básica [fallbackShape].
 */
@Composable
fun DynamicWavetableView(
    osc: Int,
    fallbackShape: Int,
    color: Color,
    refreshKey: Any? = null,
    modifier: Modifier = Modifier,
) {
    val version = WavetableCache.version(osc)
    LaunchedEffect(osc, version, refreshKey) {
        var tries = 0
        while (!WavetableCache.load(osc) && tries < 20) {
            tries++
            delay(500)
        }
    }
    val frames = WavetableCache.slices(osc)
    if (frames.isEmpty()) WavetableView(fallbackShape, color, modifier) else Wavetable3DView(frames, color, modifier)
}

// ───────────────────────── Wavetables embebidas (.vitaltable) ─────────────────────────

private class EmbeddedWt(val label: String, val file: String, val fallbackWaveform: Int?)

/** Base shapes (SAW SIN TRI SQ) + estos archivos de assets/Wavetables. */
private val embeddedWavetables = listOf(
    EmbeddedWt("Basic Shapes", "Basic Shapes.vitaltable", 4),
    EmbeddedWt("Analog Basic Shapes", "Analog_Basic_Shapes.vitaltable", null),
)

private class ParsedTable(val flat: FloatArray, val frames: Int)

private fun resampleCycle(src: FloatArray, target: Int): FloatArray {
    if (src.size == target) return src
    val out = FloatArray(target)
    val last = src.size - 1
    for (i in 0 until target) {
        val p = i.toFloat() * last / (target - 1)
        val i0 = p.toInt().coerceIn(0, last)
        val i1 = min(i0 + 1, last)
        val f = p - i0
        out[i] = src[i0] * (1f - f) + src[i1] * f
    }
    return out
}

/**
 * Formato Vital: groups[].components[].keyframes[] = {position 0…255, wave_data = base64 de float32 LE × 2048}.
 * Se interpolan linealmente los keyframes hasta la última posición (como hace Vital al cargar).
 */
private fun parseVitalTable(bytes: ByteArray): ParsedTable? {
    try {
        val root = JSONObject(String(bytes, Charsets.UTF_8))
        val groups = root.optJSONArray("groups") ?: return null
        val keys = ArrayList<Pair<Int, FloatArray>>()
        loop@ for (g in 0 until groups.length()) {
            val comps = groups.optJSONObject(g)?.optJSONArray("components") ?: continue
            for (c in 0 until comps.length()) {
                val kfs = comps.optJSONObject(c)?.optJSONArray("keyframes") ?: continue
                for (i in 0 until kfs.length()) {
                    val kf = kfs.optJSONObject(i) ?: continue
                    val b64 = kf.optString("wave_data", "")
                    if (b64.isEmpty()) continue
                    val raw = Base64.decode(b64, Base64.DEFAULT)
                    val n = raw.size / 4
                    if (n < 2) continue
                    val cycle = FloatArray(n)
                    ByteBuffer.wrap(raw, 0, n * 4).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(cycle)
                    keys += kf.optDouble("position", 0.0).roundToInt() to resampleCycle(cycle, WT_SIZE)
                }
                if (keys.isNotEmpty()) break@loop
            }
        }
        if (keys.isEmpty()) return null
        keys.sortBy { it.first }
        val total = if (keys.size == 1) 1 else (keys.last().first + 1).coerceIn(2, WT_MAX_FRAMES)
        val flat = FloatArray(total * WT_SIZE)
        for (f in 0 until total) {
            val out = f * WT_SIZE
            val first = keys.first()
            val last = keys.last()
            when {
                f <= first.first -> System.arraycopy(first.second, 0, flat, out, WT_SIZE)
                f >= last.first -> System.arraycopy(last.second, 0, flat, out, WT_SIZE)
                else -> {
                    var j = 0
                    while (j < keys.size - 2 && keys[j + 1].first <= f) j++
                    val (p0, a) = keys[j]
                    val (p1, b) = keys[j + 1]
                    val t = (f - p0).toFloat() / max(1, p1 - p0)
                    for (x in 0 until WT_SIZE) flat[out + x] = a[x] * (1f - t) + b[x] * t
                }
            }
        }
        return ParsedTable(flat, total)
    } catch (_: Throwable) {
        return null
    }
}

private object EmbeddedWavetables {
    private fun readBytes(ctx: Context, file: String): ByteArray? {
        val names = listOf(file, file.replace(' ', '_')).distinct()
        val dir = File(ctx.filesDir, "Wavetables")
        for (nm in names) {
            val f = File(dir, nm)
            if (f.isFile) return try { f.readBytes() } catch (_: Throwable) { null }
        }
        for (nm in names) {
            for (path in listOf("Wavetables/$nm", nm)) {
                try {
                    return ctx.assets.open(path).use { it.readBytes() }
                } catch (_: Throwable) {
                }
            }
        }
        return null
    }

    /** Parsea el archivo y empuja la tabla entera con VitalNativeExt.applyTable (misma vía que el editor). */
    suspend fun load(ctx: Context, osc: Int, wt: EmbeddedWt): Boolean = withContext(Dispatchers.Default) {
        val bytes = readBytes(ctx.applicationContext, wt.file) ?: return@withContext false
        val table = parseVitalTable(bytes) ?: return@withContext false
        wavetableNativeLock.withLock { VitalNativeExt.applyTable(osc, table.flat, table.frames) }
    }
}

/**
 * Carga por etiqueta (la que guarda un preset en "wavetables") la tabla en el oscilador [osc] (1…3, como lo
 * llama PresetBrowserDialog). Usa las embebidas de [embeddedWavetables] y, si la etiqueta no es una de ellas,
 * busca `<etiqueta>.vitaltable` en filesDir/Wavetables o assets/Wavetables (tablas importadas).
 * true si la tabla llegó al motor; invalida [WavetableCache] para que la onda se redibuje.
 */
suspend fun loadEmbeddedWavetableByLabel(context: Context, osc: Int, label: String): Boolean {
    if (osc !in 1..3 || label.isBlank()) return false
    if ('/' in label || '\\' in label) return false   // el nombre viene de un archivo externo: nada de rutas
    val wt = embeddedWavetables.firstOrNull { it.label.equals(label, ignoreCase = true) }
        ?: EmbeddedWt(label, if (label.endsWith(".vitaltable", ignoreCase = true)) label else "$label.vitaltable", null)
    val ok = EmbeddedWavetables.load(context, osc - 1, wt)
    if (ok) WavetableCache.invalidate(osc - 1)
    return ok
}

/**
 * Índice de forma que entiende el motor (osc_N_waveform) para cargar la tabla [label] cuando no hay JNI de tabla
 * completa (p. ej. 4 = "Basic Shapes"), o null si esa etiqueta no tiene respaldo.
 */
fun embeddedWavetableFallback(label: String): Int? =
    embeddedWavetables.firstOrNull { it.label.equals(label, ignoreCase = true) }?.fallbackWaveform

@Composable
private fun WtMenuHeader(text: String) {
    Txt(text, 7f, VC.labelText, letterSpacing = 0.8f, modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp))
}

@Composable
private fun WtMenuItem(label: String, hint: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .background(if (selected) VC.accent.copy(alpha = 0.16f) else Color.Transparent)
            .tap(onClick)
            .padding(horizontal = 10.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Txt(label, 9f, if (selected) VC.accent else VC.bodyText, FontWeight.SemiBold, modifier = Modifier.weight(1f))
        if (hint.isNotEmpty()) Txt(hint, 7f, VC.labelText, FontWeight.Normal)
    }
}

@Composable
private fun WavetableChoiceMenu(selected: Int, onChoose: (Int) -> Unit, onDismiss: () -> Unit) {
    val gap = with(LocalDensity.current) { 4.dp.roundToPx() }
    val shape = RoundedCornerShape(5.dp)
    Popup(
        popupPositionProvider = remember(gap) { BelowAnchorProvider(gap) },
        onDismissRequest = onDismiss,
        properties = PopupProperties(focusable = true),
    ) {
        Column(
            Modifier
                .width(220.dp)
                .clip(shape)
                .background(VC.headerBg)
                .border(1.dp, VC.panelEdge, shape)
                .padding(vertical = 4.dp)
        ) {
            WtMenuHeader("BASE SHAPES")
            waveNames.forEachIndexed { i, name -> WtMenuItem(name, "", selected == i) { onChoose(i) } }
            WtMenuHeader("EMBEDDED WAVETABLES")
            embeddedWavetables.forEachIndexed { j, e ->
                WtMenuItem(e.label, e.file, selected == j + waveNames.size) { onChoose(j + waveNames.size) }
            }
        }
    }
}

@Composable
fun SampleWaveformView(samples: FloatArray, active: Boolean, modifier: Modifier = Modifier) {
    val color = VC.accent
    Canvas(modifier.widget()) {
        val w = this.size.width
        val h = this.size.height
        val mid = h * 0.5f
        val amp = mid * 0.78f
        drawLine(Color.White.copy(alpha = 0.06f), Offset(0f, mid), Offset(w, mid), 1.dp.toPx())
        if (samples.isEmpty()) {
            val steps = w.toInt().coerceAtLeast(2)
            val pts = ArrayList<Offset>(steps + 1)
            for (i in 0..steps) {
                val t = i / steps.toFloat()
                val n = sin(t * 40f) * 0.08f + sin(t * 97f) * 0.04f
                pts.add(Offset(t * w, mid - n * amp))
            }
            drawCurve(pts, color, 0f, h, mainW = 1f, glowW = 1f, glowAlpha = 0f, mainAlpha = 0.25f)
            return@Canvas
        }
        val n = samples.size
        val cols = w.toInt().coerceAtLeast(2)
        val pts = ArrayList<Offset>(cols)
        for (i in 0 until cols) {
            val idx = min(n - 1, i * n / cols)
            pts.add(Offset(i.toFloat(), mid - samples[idx] * amp))
        }
        drawCurve(
            pts, color, if (active) 0.22f else 0.08f, mid,
            mainW = 1.4f, glowW = 4f,
            glowAlpha = if (active) 0.25f else 0.1f,
            mainAlpha = if (active) 0.95f else 0.4f,
        )
    }
}

@Composable
fun FilterCurveView(cutoff: Float, resonance: Float, color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier.widget()) {
        val w = this.size.width
        val h = this.size.height
        for (t in listOf(0.25f, 0.5f, 0.75f)) {
            drawLine(Color.White.copy(alpha = 0.05f), Offset(t * w, 0f), Offset(t * w, h), 1.dp.toPx())
            drawLine(Color.White.copy(alpha = 0.05f), Offset(0f, t * h), Offset(w, t * h), 1.dp.toPx())
        }
        val steps = w.toInt().coerceAtLeast(2)
        val pts = ArrayList<Offset>(steps + 1)
        for (i in 0..steps) {
            val t = i / steps.toFloat()
            val dist = t - cutoff
            val peak = resonance * 2.2f * exp(-dist * dist / 0.0025f)
            val roll = if (dist > 0f) -dist * 4.8f else 0f
            val gain = (0.5f + (roll + peak) / 3.5f).coerceIn(0f, 1f)
            pts.add(Offset(t * w, h * (1f - gain * 0.85f + 0.05f)))
        }
        drawCurve(pts, color, 0.45f, h)
        val cx = cutoff * w
        drawLine(
            color.copy(alpha = 0.35f), Offset(cx, 0f), Offset(cx, h), 1.dp.toPx(),
            pathEffect = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 3.dp.toPx())),
        )
    }
}

@Composable
fun EnvelopeShapeView(
    attack: Float, hold: Float, decay: Float, sustain: Float, release: Float,
    decayPower: Float, color: Color, modifier: Modifier = Modifier,
) {
    Canvas(modifier.widget()) {
        val w = this.size.width
        val h = this.size.height
        val pad = h * 0.1f
        val sustainHold = 0.18f
        val total = attack + hold + decay + release + sustainHold + 0.001f
        val xA = attack / total * w
        val xH = xA + hold / total * w
        val xD = xH + decay / total * w
        val xS = xD + sustainHold / total * w
        val xR = min(w, xS + release / total * w)
        val yT = pad
        val yB = h - pad
        val yS = yT + (yB - yT) * (1f - sustain)
        val pts = ArrayList<Offset>()
        pts.add(Offset(0f, yB)); pts.add(Offset(0f, yB))
        pts.add(Offset(xA, yT)); pts.add(Offset(xH, yT))
        val steps = 28
        for (k in 1..steps) {
            val t = k / steps.toFloat()
            val p = if (abs(decayPower) < 0.01f) t else (exp(decayPower * t) - 1f) / (exp(decayPower) - 1f)
            pts.add(Offset(xH + (xD - xH) * t, yT + (yS - yT) * p))
        }
        pts.add(Offset(xS, yS)); pts.add(Offset(xR, yB))
        drawCurve(pts, color, 0.12f, yB, mainW = 2f, glowAlpha = 0.25f, mainAlpha = 0.95f)
    }
}

/** Forma del LFO (códigos iOS: 1 TRI · 2 SQ · 3 SIN · 4 SAW). */
@Composable
fun LfoShapePreview(shape: Int, smooth: Boolean, color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier.widget()) {
        val w = this.size.width
        val h = this.size.height
        val mid = h * 0.5f
        val amp = h * 0.36f
        for (t in listOf(0.25f, 0.5f, 0.75f)) {
            drawLine(Color.White.copy(alpha = 0.05f), Offset(t * w, 0f), Offset(t * w, h), 1.dp.toPx())
        }
        drawLine(Color.White.copy(alpha = 0.08f), Offset(0f, mid), Offset(w, mid), 1.dp.toPx())
        val steps = max(2, w.toInt())
        val pts = ArrayList<Offset>(steps + 1)
        for (i in 0..steps) {
            val t = i / steps.toFloat()
            val raw = when (shape) {
                2 -> if (t < 0.5f) 1f else -1f
                3 -> sin(t * TWO_PI)
                4 -> 2f * t - 1f
                else -> if (t < 0.5f) 4f * t - 1f else 3f - 4f * t
            }
            val vv = if (smooth && shape == 2) sin(t * TWO_PI).coerceIn(-1f, 1f) else raw
            pts.add(Offset(t * w, mid - vv * amp))
        }
        drawCurve(pts, color, 0.12f, mid, mainW = 1.6f)
    }
}

// ───────────────────────── Vertical title strip ─────────────────────────

@Composable
fun VitalVerticalTitle(
    title: String, isOn: Boolean, onToggle: () -> Unit,
    color: Color = VC.accent, compact: Boolean = false,
) {
    Column(
        Modifier
            .width(24.dp)
            .fillMaxHeight()
            .background(VC.bodyHeading),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            Modifier
                .padding(top = if (compact) 4.dp else 6.dp)
                .size(20.dp, if (compact) 20.dp else 24.dp)
                .tap(onToggle),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                Modifier
                    .size(if (compact) 9.dp else 8.dp)
                    .clip(CircleShape)
                    .background(if (isOn) color else VC.powerOff)
            )
        }
        if (compact) Spacer(Modifier.height(4.dp)) else Spacer(Modifier.weight(1f))
        Box(Modifier.size(18.dp, if (compact) 36.dp else 72.dp), contentAlignment = Alignment.Center) {
            Txt(
                title, if (compact) 9f else 10f,
                if (isOn) VC.bodyText else VC.labelText,
                letterSpacing = 1.2f,
                modifier = Modifier.wrapContentSize(unbounded = true).rotate(-90f),
            )
        }
        if (!compact) Spacer(Modifier.weight(1f))
    }
}

// ───────────────────────── Oscillator section ─────────────────────────

private val waveNames = listOf("SAW", "SIN", "TRI", "SQ")
private val destNames = listOf("F1", "F2", "F1+2", "FX", "OUT")
private val noiseNames = listOf("WHITE", "PINK", "BROWN")
private val spectralMorphNames = listOf(
    "NONE", "VOC", "FORM", "HARM", "INH", "SMEAR", "RAND", "LP", "HP", "DISP", "SHEP", "SKEW",
)

/** Mismo mapeo A/B que ProducersModule en iOS. */
private fun distortionNames(osc: Int): List<String> {
    val n = osc - 1
    val firstIdx = if (n == 0) 1 else 0
    val secondIdx = if (n == 1) 2 else firstIdx + 1
    val a = "OSC ${firstIdx + 1}"
    val b = "OSC ${secondIdx + 1}"
    return listOf(
        "NONE", "SYNC", "FORM", "QUANT", "BEND", "SQZ", "PULSE",
        "FM <- $a", "FM <- $b", "FM <- SMP",
        "RM <- $a", "RM <- $b", "RM <- SMP",
    )
}

@Composable
private fun TypeBrowser(names: List<String>, selected: Int, color: Color, onSelect: (Int) -> Unit) {
    Row(
        Modifier
            .padding(horizontal = 4.dp)
            .fillMaxWidth()
            .clip(RoundedCornerShape(3.dp))
            .background(VC.widgetBg),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(16.dp, 28.dp).tap { onSelect(max(0, selected - 1)) },
            contentAlignment = Alignment.Center,
        ) { Chevron(0, VC.labelText) }
        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
            Txt(names[min(selected, names.size - 1)], 8f, color, align = TextAlign.Center)
        }
        Box(
            Modifier.size(16.dp, 28.dp).tap { onSelect(min(names.size - 1, selected + 1)) },
            contentAlignment = Alignment.Center,
        ) { Chevron(1, VC.labelText) }
    }
}

@Composable
private fun SmallButton(text: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Box(
        modifier
            .clip(RoundedCornerShape(2.dp))
            .background(VC.bodyHeading)
            .tap(onClick),
        contentAlignment = Alignment.Center,
    ) { Txt(text, 8f, VC.bodyText, mono = true) }
}

@Composable
fun OscillatorSection(n: Int) {
    val s = LocalSynth.current
    fun k(suffix: String) = "osc_${n}_$suffix"
    val isOn = s.b(k("on"), n == 1)
    val waveform = s.i(k("waveform"), 0)
    val distortionType = s.i(k("distortion_type"), 0)
    val isOsc3FmSource = distortionNames(n).getOrNull(distortionType) == "FM <- OSC 3"
    val semis = s.f(k("transpose"), 0f).roundToInt()
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()

    // FM <- OSC 3 necesita la tabla multipista Basic Shapes; el INIT puede
    // dejar OSC 3 con una tabla Saw de un solo frame, donde WT POS no cambia la onda.
    suspend fun ensureOsc3BasicShapes() {
        if (s.wavetableNames[2] == "Basic Shapes") return
        val loaded = EmbeddedWavetables.load(ctx, 2, embeddedWavetables[0])
        if (!loaded) s.setI("osc_3_waveform", 4)
        s.wavetableNames[2] = "Basic Shapes"
        WavetableCache.invalidate(2)
    }

    LaunchedEffect(n, isOsc3FmSource) {
        if (isOsc3FmSource) {
            // mapping.py ("FM (Sub)"): el sub conserva su propio nivel/destino. Solo si OSC 3 estaba apagado se lo
            // enciende como modulador silencioso (nivel 0, a FX); si ya suena no se le toca nada.
            if (!s.b("osc_3_on", false)) {
                s.setB("osc_3_on", true)
                s.setF("osc_3_level", 0f)
                s.setI("osc_3_destination", 3)
                // mapping.py: el sub arranca siempre en la misma fase (phase 0, random_phase 0).
                s.setF("osc_3_phase", 0f)
                s.setF("osc_3_random_phase", 0f)
                ensureOsc3BasicShapes()
            }
        }
    }
    val octText = if (semis != 0 && semis % 12 == 0) {
        val o = semis / 12
        if (o > 0) "(+$o oct)" else "($o oct)"
    } else " "
    val semiText = if (semis > 0) "+$semis st" else "$semis st"
    val wtName = s.wavetableNames[n - 1]
    val hScroll = rememberScrollState()
    var editing by remember { mutableStateOf(false) }
    var menuOpen by remember { mutableStateOf(false) }
    var loadError by remember { mutableStateOf(false) }
    val loadJob = remember { arrayOfNulls<kotlinx.coroutines.Job>(1) }

    // 0..3 = formas base · 4.. = .vitaltable embebidas · -1 = tabla importada con otro nombre
    val selected = if (wtName.isEmpty()) {
        min(waveform, waveNames.size - 1)
    } else {
        embeddedWavetables.indexOfFirst { it.label == wtName }.let { if (it >= 0) it + waveNames.size else -1 }
    }
    val shownName = (if (wtName.isEmpty()) waveNames[min(waveform, waveNames.size - 1)] else wtName) +
        if (loadError) " (ERR)" else ""

    fun choose(idx: Int) {
        val i = idx.coerceIn(0, waveNames.size + embeddedWavetables.size - 1)
        menuOpen = false
        loadError = false
        loadJob[0]?.cancel()   // una sola carga en vuelo: gana la última elección
        if (i < waveNames.size) {
            // Cancelar no interrumpe un applyTable ya en marcha: sin el candado, esa carga podía terminar
            // después y dejar en el motor una tabla distinta de la forma que muestra la pantalla.
            loadJob[0] = scope.launch {
                wavetableNativeLock.withLock {
                    s.wavetableNames[n - 1] = ""
                    s.setI(k("waveform"), i)
                }
                WavetableCache.invalidate(n - 1)
            }
        } else {
            val wt = embeddedWavetables[i - waveNames.size]
            loadJob[0] = scope.launch {
                val ok = EmbeddedWavetables.load(ctx, n - 1, wt)
                val fb = wt.fallbackWaveform
                if (ok) {
                    s.wavetableNames[n - 1] = wt.label
                } else if (fb != null) {
                    // Sin JNI de tabla completa: el motor carga "Basic Shapes" por el índice de forma 4 (0..3 = SAW/SIN/TRI/SQ nativos).
                    s.setI(k("waveform"), fb)
                    s.wavetableNames[n - 1] = wt.label
                } else {
                    loadError = true
                }
                WavetableCache.invalidate(n - 1)
            }
        }
    }

    fun setSemis(v: Int) {
        val c = v.coerceIn(-48, 48)
        if (c != s.f(k("transpose"), 0f).roundToInt()) s.setF(k("transpose"), c.toFloat())
    }

    Row(
        Modifier
            .fillMaxWidth()
            .height(if (isOsc3FmSource) 172.dp else 148.dp)
            .clip(RoundedCornerShape(5.dp))
            .background(VC.body)
            .border(1.dp, VC.panelEdge, RoundedCornerShape(5.dp))
    ) {
        VitalVerticalTitle("OSC $n", isOn, { s.setB(k("on"), !isOn) })

        Row(
            Modifier
                .weight(1f)
                .fillMaxHeight()
                .horizontalScroll(hScroll)
        ) {
            // 1 · LEVEL / PAN + destino
            Column(Modifier.width(68.dp).fillMaxHeight()) {
                ColHeader("LEVEL / PAN")
                Column(Modifier.padding(top = 6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    VitalKnob(
                        "LEVEL", s.f(k("level"), 0.7071f), { s.setF(k("level"), it) },
                        size = 28.dp, modDestination = k("level"), showsValue = true, compactValue = true,
                    )
                    VitalKnob(
                        "PAN", s.f(k("pan"), 0.5f), { s.setF(k("pan"), it, it * 2f - 1f) },
                        size = 28.dp, modDestination = k("pan"),
                        minValue = -100f, maxValue = 100f, unit = "%", showsValue = true, compactValue = true,
                    )
                }
                Spacer(Modifier.weight(1f))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(1.dp)) {
                    val dest = s.i(k("destination"), 0)
                    destNames.forEachIndexed { idx, name ->
                        Txt(
                            name, 6f,
                            if (dest == idx) Color.Black else VC.labelText,
                            align = TextAlign.Center,
                            modifier = Modifier
                                .weight(1f)
                                .background(if (dest == idx) VC.accent else VC.bodyHeading)
                                .tap { s.setI(k("destination"), idx) }
                                .padding(vertical = 4.dp),
                        )
                    }
                }
            }

            // 2 · PITCH (transpose + tune)
            Column(Modifier.width(100.dp).fillMaxHeight(), horizontalAlignment = Alignment.CenterHorizontally) {
                ColHeader("PITCH")
                Column(Modifier.padding(top = 4.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    KnobLabel("TRANS")
                    val density = LocalDensity.current.density
                    val semisNow by rememberUpdatedState(semis)
                    var transEdit by remember { mutableStateOf(false) }
                    Column(
                        Modifier
                            .width(90.dp)
                            .clip(RoundedCornerShape(3.dp))
                            .background(VC.widgetBg)
                            .padding(vertical = 2.dp)
                            .pointerInput(Unit) {
                                var start = 0
                                var acc = 0f
                                detectVerticalDragGestures(
                                    onDragStart = { start = semisNow; acc = 0f },
                                    onVerticalDrag = { change, dy ->
                                        change.consume()
                                        acc += dy
                                        setSemis(start + (-acc / (8f * density)).roundToInt())
                                    },
                                )
                            }
                            .pointerInput(Unit) { detectTapGestures(onDoubleTap = { transEdit = true }) },
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        if (transEdit) {
                            ExactValueDialog(
                                title = "OSC $n · TRANS", unit = "st", lo = -48f, hi = 48f, decimals = 0, initial = semis.toFloat(),
                                onApply = { setSemis(it.roundToInt()) }, onDismiss = { transEdit = false },
                            )
                        }
                        val c = if (isOn) VC.accent else VC.labelText
                        Txt(semiText, 12f, c, mono = true)
                        Txt(octText, 8f, c, FontWeight.SemiBold, mono = true)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                        SmallButton("-12", Modifier.size(22.dp)) { setSemis(semis - 12) }
                        SmallButton("-1", Modifier.size(22.dp)) { setSemis(semis - 1) }
                        SmallButton("+1", Modifier.size(22.dp)) { setSemis(semis + 1) }
                        SmallButton("+12", Modifier.size(22.dp)) { setSemis(semis + 12) }
                    }
                }
                Spacer(Modifier.height(6.dp))
                VitalKnob(
                    "TUNE", s.f(k("tune"), 0.5f), { s.setF(k("tune"), it, it * 2f - 1f) },
                    size = 28.dp, modDestination = k("tune"),
                    showsValue = true, real = KnobReal.linear(-100f, 100f, "ct", 0),
                )
            }
            VDivider()

            // 3 · Wavetable: selector embebido + onda leída de WavetableCache + EDIT
            Column(Modifier.width(260.dp).fillMaxHeight()) {
                Row(Modifier.fillMaxWidth().background(VC.bodyHeading), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(24.dp, 22.dp).tap { choose(max(0, selected - 1)) }, contentAlignment = Alignment.Center) {
                        Chevron(0, VC.labelText, boxSize = 9.dp)
                    }
                    Box(
                        Modifier.weight(1f).height(22.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Row(
                            Modifier.fillMaxSize().tap { menuOpen = true },
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(3.dp, Alignment.CenterHorizontally),
                        ) {
                            Txt(shownName, 9f, if (loadError) VC.rec else VC.bodyText, FontWeight.SemiBold)
                            Chevron(3, VC.labelText, boxSize = 7.dp)
                        }
                        if (menuOpen) {
                            WavetableChoiceMenu(selected, onChoose = { choose(it) }, onDismiss = { menuOpen = false })
                        }
                    }
                    Box(
                        Modifier.size(24.dp, 22.dp).tap { choose(min(waveNames.size + embeddedWavetables.size - 1, selected + 1)) },
                        contentAlignment = Alignment.Center,
                    ) { Chevron(1, VC.labelText, boxSize = 9.dp) }
                    Txt(
                        "EDIT", 8f, VC.accent,
                        modifier = Modifier
                            .padding(end = 4.dp)
                            .clip(RoundedCornerShape(2.dp))
                            .background(VC.widgetBg)
                            .tap { editing = true }
                            .padding(horizontal = 6.dp, vertical = 3.dp),
                    )
                }
                Row(
                    Modifier
                        .weight(1f)
                        .padding(horizontal = 4.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    DynamicWavetableView(
                        osc = n - 1,
                        fallbackShape = waveform,
                        color = if (isOn) VC.accent else VC.accentDim,
                        refreshKey = wtName,
                        modifier = Modifier.weight(1f).fillMaxHeight().alpha(if (isOn) 1f else 0.4f),
                    )
                    VitalKnob(
                        "WT POS", s.f(k("wave_frame"), 0f), { s.setF(k("wave_frame"), it, waveFrameRaw(it)) },
                        size = 26.dp, color = VC.modTeal, modDestination = k("wave_frame"),
                        showsValue = true,
                        real = KnobReal(0f, 255f, "fr", 0, null, { waveFrameRaw(it) }, { (it / 256f).coerceIn(0f, 1f) }),
                    )
                }
            }
            if (editing) {
                WavetableEditorDialog(
                    oscillatorIndex = n - 1,
                    onDismiss = {
                        editing = false
                        WavetableCache.invalidate(n - 1)
                    },
                )
            }
            VDivider()

            // 4 · Unison
            Column(Modifier.width(118.dp).fillMaxHeight(), horizontalAlignment = Alignment.CenterHorizontally) {
                ColHeader("UNISON")
                val voices = s.i(k("unison_voices"), 1)
                Row(
                    Modifier.padding(top = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        Modifier.size(20.dp).clip(RoundedCornerShape(2.dp)).background(VC.bodyHeading)
                            .tap { s.setI(k("unison_voices"), max(1, voices - 1)) },
                        contentAlignment = Alignment.Center,
                    ) { Txt("−", 12f, VC.labelText, FontWeight.Normal) }
                    Txt("${voices}v", 10f, VC.bodyText, modifier = Modifier.width(28.dp), align = TextAlign.Center)
                    Box(
                        Modifier.size(20.dp).clip(RoundedCornerShape(2.dp)).background(VC.bodyHeading)
                            .tap { s.setI(k("unison_voices"), min(16, voices + 1)) },
                        contentAlignment = Alignment.Center,
                    ) { Txt("+", 12f, VC.labelText, FontWeight.Normal) }
                }
                Row(
                    Modifier.padding(top = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                    verticalAlignment = Alignment.Bottom,
                ) {
                    val det = s.f(k("unison_detune"), 0.25f)
                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(1.dp)) {
                        VitalKnob("DETUNE", det, { s.setF(k("unison_detune"), it, unisonDetuneRaw(it)) }, size = 42.dp, modDestination = k("unison_detune"))
                        Txt(percentLabel(det), 8f, VC.accent, mono = true)
                    }
                    val bl = s.f(k("unison_blend"), 0.8f)
                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(1.dp)) {
                        VitalKnob("BLEND", bl, { s.setF(k("unison_blend"), it) }, size = 30.dp, modDestination = k("unison_blend"))
                        Txt(percentLabel(bl), 8f, VC.accent, mono = true)
                    }
                }
            }
            VDivider()

            // 5 · Phase (+ DIRECT OUT en OSC 3)
            Column(Modifier.width(78.dp).fillMaxHeight(), horizontalAlignment = Alignment.CenterHorizontally) {
                ColHeader("PHASE")
                Spacer(Modifier.height(14.dp))
                VitalKnob("PHASE", s.f(k("phase"), 0.5f), { s.setF(k("phase"), it) }, size = 48.dp, modDestination = k("phase"), showsValue = true, real = KnobReal.linear(0f, 360f, "°", 0))
                Spacer(Modifier.weight(1f))
                if (n == 3) {
                    val direct = s.i("osc_3_destination", 0) == 4
                    Txt(
                        "DIRECT OUT", 8f,
                        if (direct) Color.Black else VC.labelText,
                        align = TextAlign.Center,
                        modifier = Modifier
                            .padding(horizontal = 5.dp)
                            .padding(bottom = 6.dp)
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(3.dp))
                            .background(if (direct) VC.accent else VC.widgetBg)
                            .tap { s.setI("osc_3_destination", if (direct) 0 else 4) }
                            .padding(vertical = 6.dp),
                    )
                }
            }
            VDivider()

            // 6 · Spectral morph
            Column(Modifier.width(88.dp).fillMaxHeight(), horizontalAlignment = Alignment.CenterHorizontally) {
                ColHeader("SPECTRAL")
                Spacer(Modifier.height(4.dp))
                TypeBrowser(spectralMorphNames, s.i(k("spectral_morph_type"), 0), VC.modTeal) {
                    s.setI(k("spectral_morph_type"), it)
                }
                Spacer(Modifier.height(4.dp))
                VitalKnob(
                    "AMT", s.f(k("spectral_morph_amount"), 0.5f), { s.setF(k("spectral_morph_amount"), it) },
                    size = 28.dp, color = VC.modTeal, modDestination = k("spectral_morph_amount"),
                    showsValue = true,
                )
            }
            VDivider()

            // 7 · Distortion
            Column(Modifier.width(88.dp).fillMaxHeight(), horizontalAlignment = Alignment.CenterHorizontally) {
                ColHeader("DISTORT")
                Spacer(Modifier.height(4.dp))
                TypeBrowser(distortionNames(n), distortionType, VC.gold) { distType ->
                    s.setDistortionType(n, distType)
                    // FM <- SMP: si el sampler estaba apagado se enciende como modulador silencioso (nivel 0, a FX), igual
                    // que OSC 3. Si no, su ruido se suma a la mezcla y queda sonando aunque solo se pase por este tipo.
                    if (distType == 9 && !s.b("sample_on")) {
                        s.setB("sample_on", true)
                        s.setF("sample_level", 0f)
                        s.setI("sample_destination", 3)
                    }
                    if (distType in 7..9 && s.f(k("distortion_amount"), 0.5f) == 0.5f) {
                        s.setF(k("distortion_amount"), 0f)
                        s.resendMods(k("distortion_amount"))
                    }
                }
                if (isOsc3FmSource) {
                    // Basic Shapes: SIN / TRI / SAW / SQR en frames 0 / 85 / 170 / 255 (en pantalla frame / 256; al motor frame crudo, como mapping.py).
                    Row(
                        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(1.dp),
                    ) {
                        listOf("SIN", "TRI", "SAW", "SQR").forEachIndexed { index, label ->
                            val frame = listOf(0f, 85f, 170f, 255f)[index]
                            Chip(
                                label,
                                s.wavetableNames[2] == "Basic Shapes" &&
                                    kotlin.math.abs(s.f("osc_3_wave_frame", 0f) * 256f - frame) < 5f,
                                VC.gold,
                                size = 6f,
                                padH = 2.dp,
                                padV = 3.dp,
                            ) {
                                scope.launch {
                                    ensureOsc3BasicShapes()
                                    s.setF("osc_3_wave_frame", frame / 256f, waveFrameRaw(frame / 256f))
                                }
                            }
                        }
                    }
                    Row(
                        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(1.dp),
                    ) {
                        listOf(-24, -12, 0, 12, 24).forEach { octave ->
                            val label = if (octave > 0) "+$octave" else octave.toString()
                            Chip(
                                label,
                                s.f("osc_3_transpose", 0f).roundToInt() == octave,
                                VC.gold,
                                size = 6f,
                                padH = 2.dp,
                                padV = 3.dp,
                            ) { s.setF("osc_3_transpose", octave.toFloat()) }
                        }
                    }
                }
                Spacer(Modifier.height(4.dp))
                val amt = s.f(k("distortion_amount"), 0f)
                VitalKnob(
                    "AMT", amt, {
                        s.setF(k("distortion_amount"), it, warpAmountCurve(curveDistType(n, distortionType), it))
                        s.resendMods(k("distortion_amount"))
                    },
                    size = 28.dp, color = VC.gold, modDestination = k("distortion_amount"),
                    valueText = percentLabel(amt),
                )
                Txt(percentLabel(amt), 8f, VC.gold, mono = true)
            }
        }
    }
}

// ───────────────────────── Sample section ─────────────────────────

@Composable
fun SampleSection() {
    val s = LocalSynth.current
    val on = s.b("sample_on")
    val loop = s.b("sample_loop", true)
    val trans = s.f("sample_transpose", 0f).roundToInt()
    val density = LocalDensity.current.density
    val transNow by rememberUpdatedState(trans)
    var transEdit by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    /** type: 0 WHITE · 1 PINK · 2 BROWN → VitalNativeExt.loadNoise(type) devuelve el display (256 pts). */
    fun loadNoise(type: Int, name: String) {
        scope.launch {
            val display = withContext(Dispatchers.Default) { VitalNativeExt.loadNoise(type) }
            if (display != null) {
                s.noiseFailed = false
                s.sampleName = name
                s.sampleDisplay = display
                s.setB("sample_on", true)
                s.setB("sample_loop", true)
            } else {
                s.noiseFailed = true
            }
        }
    }

    Panel(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().height(92.dp)) {
            VitalVerticalTitle("SMP", on, { s.setB("sample_on", !on) }, compact = true)
            SampleWaveformView(
                s.sampleDisplay, on,
                Modifier
                    .padding(horizontal = 6.dp, vertical = 6.dp)
                    .width(220.dp)
                    .fillMaxHeight(),
            )
            Row(
                Modifier
                    .weight(1f)
                    .horizontalScroll(rememberScrollState())
                    .padding(end = 12.dp, top = 6.dp, bottom = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                VitalKnob(
                    "LEVEL", s.f("sample_level", 0.7071f), { s.setF("sample_level", it) },
                    size = 36.dp, modDestination = "sample_level", showsValue = true,
                )
                VitalKnob(
                    "PAN", s.f("sample_pan", 0.5f), { s.setF("sample_pan", it, it * 2f - 1f) },
                    size = 36.dp, modDestination = "sample_pan",
                    minValue = -100f, maxValue = 100f, unit = "%", showsValue = true,
                )
                Txt(
                    "LOOP", 9f, if (loop) Color(0xFFEBEBEB) else VC.labelText,
                    modifier = Modifier
                        .clip(RoundedCornerShape(2.dp))
                        .background(if (loop) VC.accent.copy(alpha = 0.85f) else Color(0xFF1C1C1C))
                        .tap { s.setB("sample_loop", !loop) }
                        .padding(horizontal = 8.dp, vertical = 5.dp),
                )
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    KnobLabel("NOISE")
                    Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                        noiseNames.forEachIndexed { type, name ->
                            Chip(
                                name, s.sampleName == name, VC.accent,
                                size = 7f, padH = 5.dp, padV = 4.dp, selectedText = Color.Black,
                            ) { loadNoise(type, name) }
                        }
                    }
                    if (s.noiseFailed) Txt("NOISE NOT AVAILABLE", 6.5f, VC.rec, FontWeight.Medium)
                }
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                    modifier = Modifier.pointerInput(Unit) {
                        var start = 0
                        var acc = 0f
                        detectVerticalDragGestures(
                            onDragStart = { start = transNow; acc = 0f },
                            onVerticalDrag = { change, dy ->
                                change.consume()
                                acc += dy
                                val v = (start + (-acc / (8f * density)).roundToInt()).coerceIn(-48, 48)
                                s.setF("sample_transpose", v.toFloat())
                            },
                        )
                    }.pointerInput(Unit) { detectTapGestures(onDoubleTap = { transEdit = true }) },
                ) {
                    if (transEdit) {
                        ExactValueDialog(
                            title = "SMP · TRANS", unit = "st", lo = -48f, hi = 48f, decimals = 0, initial = trans.toFloat(),
                            onApply = { s.setF("sample_transpose", it.roundToInt().coerceIn(-48, 48).toFloat()) },
                            onDismiss = { transEdit = false },
                        )
                    }
                    KnobLabel("TRANS")
                    Txt(
                        "$trans", 11f, VC.bodyText, mono = true,
                        modifier = Modifier
                            .clip(RoundedCornerShape(3.dp))
                            .background(VC.widgetBg)
                            .padding(horizontal = 6.dp, vertical = 3.dp),
                    )
                }
            }
        }
    }
}

// ───────────────────────── Filter section ─────────────────────────

/**
 * Tipos de filtro de voz de filter_map.py expresables con (modelo, estilo, blend):
 * Low/High/Band/Peak/Notch y MG Low (escalera). [presetBlend] va en pantalla 0…1 (blend de Vital 0…2 / 2); al motor se envía × 2.
 * [model] fija el modelo de Vital: filter_map.py (_svf/_ladder) usa Analog (0) para Low/High/Band/Notch/Peak y Ladder (2) para MG Low
 * (-1 conservaría el modelo elegido en los chips); filter_map.py no aplica ningún offset de cutoff
 * por pendiente, por eso [cutoffOffset] vale 0 en todos. Los 6 primeros conservan su orden (slope_ui).
 */
enum class FilterSlope(
    val title: String, val style: Int, val presetBlend: Float, val cutoffOffset: Float, val model: Int = -1,
) {
    LOW6("Low 6", 0, 0f, 0f, 0),
    LOW12("Low 12", 0, 0f, 0f, 0),
    LOW18("Low 18", 1, 0f, 0f, 0),
    LOW24("Low 24", 1, 0f, 0f, 0),
    NOTCH("Notch", 2, 0.5f, 0f, 0),
    BAND("Band", 0, 0.5f, 0f, 0),
    BAND24("Band 24", 1, 0.5f, 0f, 0),
    HIGH6("High 6", 0, 1f, 0f, 0),
    HIGH12("High 12", 0, 1f, 0f, 0),
    HIGH18("High 18", 1, 1f, 0f, 0),
    HIGH24("High 24", 1, 1f, 0f, 0),
    PEAK("Peak", 4, 0.5f, 0f, 0),
    MG_LOW6("MG Low 6", 0, 0f, 0f, 2),
    MG_LOW12("MG Low 12", 0, 0f, 0f, 2),
    MG_LOW18("MG Low 18", 1, 0f, 0f, 2),
    MG_LOW24("MG Low 24", 1, 0f, 0f, 2),
}

private const val CUTOFF_MIN_NOTE = 8.0f
private const val FILTER_BLEND_RAW_MAX = 2f
private const val CUTOFF_MAX_NOTE = 136.0f

/** [FilterSlope.presetBlend] (0…1 en pantalla) → blend crudo de Vital (0…2). */
private fun filterBlendRaw(ui: Float): Float = ui.coerceIn(0f, 1f) * FILTER_BLEND_RAW_MAX

/** Estilos por modelo (STYLE_COUNTS de filter_map.py): Diode/Formant/Phaser 2, Comb 6, resto 5. */
private fun maxFilterStyle(model: Int): Int = when (model) {
    4, 5, 7 -> 1
    6 -> 5
    else -> 4
}

private val filterModelNames = listOf("ANL", "DIR", "LAD", "DIG", "DIO", "FMT", "CMB", "PHS")

/** STYLE_NAMES de filter_map.py en el orden de Vital (índice = filter_N_style). */
private fun filterStyleNames(model: Int): List<String> = when (model) {
    4 -> listOf("LOW SHELF", "LOW CUT")
    5 -> listOf("AOIE", "AIUO")
    6 -> listOf("LH COMB", "LH FLANGE+", "LH FLANGE-", "BAND COMB", "BAND FLG+", "BAND FLG-")
    7 -> listOf("POSITIVE", "NEGATIVE")
    else -> listOf("12 dB", "24 dB", "NOTCH BLEND", "NOTCH SPREAD", "B/P/N")
}

/** Serum cutoff: logarithmic 8 Hz..22.05 kHz, then converted to Vital's MIDI-note unit. */
private fun cutoffNote(knob: Float): Float {
    val n = knob.coerceIn(0f, 1f).toDouble()
    val hz = 8.0 * (22050.0 / 8.0).pow(n)
    val note = 69.0 + 12.0 * (hz / 440.0).let { kotlin.math.ln(it) / kotlin.math.ln(2.0) }
    return note.toFloat().coerceIn(CUTOFF_MIN_NOTE, CUTOFF_MAX_NOTE)
}

private fun engineCutoff(knob: Float, slope: FilterSlope): Float =
    (cutoffNote(knob) + slope.cutoffOffset).coerceIn(CUTOFF_MIN_NOTE, CUTOFF_MAX_NOTE)

/** Cutoff real (Hz): 8 Hz…22.05 kHz logarítmico como [cutoffNote]; el diálogo acepta 20 Hz…20 kHz. */
private val cutoffReal = KnobReal(
    20f, 20000f, "Hz", 0, null,
    { (8.0 * (22050.0 / 8.0).pow(it.coerceIn(0f, 1f).toDouble())).toFloat() },
    { (kotlin.math.ln(it.coerceAtLeast(8f) / 8.0) / kotlin.math.ln(22050.0 / 8.0)).toFloat().coerceIn(0f, 1f) },
    ::knobHzText,
)

private fun cutoffLabel(knob: Float): String {
    val n = knob.coerceIn(0f, 1f).toDouble()
    val hz = (8.0 * (22050.0 / 8.0).pow(n)).coerceIn(20.0, 20000.0)
    return if (hz < 999.5) "${hz.roundToInt()} Hz" else String.format(Locale.US, "%.1f kHz", hz / 1000.0)
}

@Composable
fun FilterSection(n: Int, modifier: Modifier = Modifier) {
    val s = LocalSynth.current
    fun k(suffix: String) = "filter_${n}_$suffix"
    val on = s.b(k("on"), n == 1)   // jni_bridge: filter_1_on = 1, filter_2_on = 0 al iniciar
    val cutoff = s.f(k("cutoff"), 0.75f)
    val res = s.f(k("resonance"), 0.10f)
    val drive = s.f(k("drive"), 0f)
    val blend = s.f(k("blend"), 0f)
    val mix = s.f(k("mix"), 1f)
    val keytrack = s.f(k("keytrack"), 0.5f)
    val model = s.i(k("model"), 0)
    val slope = FilterSlope.values()[s.i(k("slope_ui"), FilterSlope.LOW12.ordinal).coerceIn(0, FilterSlope.values().size - 1)]

    fun selectSlope(item: FilterSlope) {
        val targetModel = if (item.model >= 0) item.model else s.i(k("model"), 0)
        s.setUi(k("slope_ui"), item.ordinal.toFloat())
        if (item.model >= 0) s.setFilterModel(n, item.model)
        s.setI(k("style"), min(item.style, maxFilterStyle(targetModel)))
        s.resyncFilterResonance(n)
        s.setF(k("blend"), item.presetBlend, filterBlendRaw(item.presetBlend))
        s.engine.setParam(k("cutoff"), engineCutoff(s.f(k("cutoff"), 0.75f), item))
    }

    Panel(modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth()) {
            // Cabecera: LED + título + modelos
            Row(
                Modifier.fillMaxWidth().background(VC.bodyHeading).padding(horizontal = 8.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                PowerLed(on, VC.gold) { s.setB(k("on"), !on) }
                Txt("FILTER $n", 10f, VC.bodyText, letterSpacing = 1.2f)
                Row(
                    Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    filterModelNames.forEachIndexed { idx, name ->
                        Chip(name, model == idx, VC.gold, size = 7f, padH = 4.dp, padV = 3.dp) {
                            s.setFilterModel(n, idx)
                            val cap = maxFilterStyle(idx)
                            if (s.i(k("style"), 0) > cap) s.setI(k("style"), cap)
                            s.resyncFilterResonance(n)
                        }
                    }
                }
            }
            Column(Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                // Slope selector  ‹ Low 6 | Low 12 | … | Band ›
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(3.dp)).background(VC.widgetBg),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    val all = FilterSlope.values()
                    Box(
                        Modifier.size(18.dp, 20.dp).tap { selectSlope(all[(slope.ordinal - 1 + all.size) % all.size]) },
                        contentAlignment = Alignment.Center,
                    ) { Chevron(0, VC.labelText) }
                    Row(
                        Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        all.forEach { item ->
                            Chip(item.title, slope == item, VC.gold, padH = 5.dp, padV = 4.dp) { selectSlope(item) }
                        }
                    }
                    Box(
                        Modifier.size(18.dp, 20.dp).tap { selectSlope(all[(slope.ordinal + 1) % all.size]) },
                        contentAlignment = Alignment.Center,
                    ) { Chevron(1, VC.labelText) }
                }

                // STYLE del modelo elegido (Diode / Formant / Comb / Phaser no tenían forma de elegirlo salvo por la pendiente)
                // + VAR: formant_transpose en Formant, blend_transpose (filtro de realimentación) en Comb (filter_map.apply_var).
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val styleNames = filterStyleNames(model)
                    val style = s.i(k("style"), 0).coerceIn(0, styleNames.size - 1)
                    fun setStyle(v: Int) {
                        s.setI(k("style"), v.coerceIn(0, styleNames.size - 1))
                        s.resyncFilterResonance(n)   // Comb: signo de la resonancia; Formant: signo de Y
                    }
                    Row(
                        Modifier.weight(1f).clip(RoundedCornerShape(3.dp)).background(VC.widgetBg),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        KnobLabel("STYLE")
                        Box(Modifier.size(20.dp, 22.dp).tap { setStyle(style - 1) }, contentAlignment = Alignment.Center) {
                            Chevron(0, VC.labelText)
                        }
                        Txt(styleNames[style], 8f, VC.gold, mono = true, align = TextAlign.Center, modifier = Modifier.weight(1f))
                        Box(Modifier.size(20.dp, 22.dp).tap { setStyle(style + 1) }, contentAlignment = Alignment.Center) {
                            Chevron(1, VC.labelText)
                        }
                    }
                    if (model == 5) {
                        val ft = s.f(k("formant_transpose"), 0.5f)
                        FilterKnob("SHIFT", ft, String.format(Locale.US, "%+.0f st", ft * 24f - 12f), null, real = KnobReal.linear(-12f, 12f, "st", 1)) {
                            s.setF(k("formant_transpose"), it, it * 24f - 12f)
                        }
                    } else if (model == 6) {
                        val bt = s.f(k("blend_transpose"), 0.5f)
                        FilterKnob("FB CUT", bt, String.format(Locale.US, "+%.0f st", bt * 84f), null, real = KnobReal.linear(0f, 84f, "st", 1)) {
                            s.setF(k("blend_transpose"), it, it * 84f)
                        }
                    }
                }

                // Curva dorada
                FilterCurveView(
                    cutoff, res, VC.gold,
                    Modifier.fillMaxWidth().height(60.dp).alpha(if (on) 1f else 0.45f),
                )

                // Knobs con lectura numérica
                Row(Modifier.fillMaxWidth().padding(horizontal = 2.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                    FilterKnob(
                        "CUTOFF", cutoff, cutoffLabel(cutoff),
                        filterCutoffModDestination(n, model),
                        real = cutoffReal,
                    ) {
                        s.setF(k("cutoff"), it, engineCutoff(it, slope))
                        s.syncFormantPosition(n)
                    }
                    FilterKnob("RES", res, percentLabel(res), k("resonance")) { s.setF(k("resonance"), it, s.filterResonanceRaw(n, it)) }
                    FilterKnob("DRIVE", drive, String.format(Locale.US, "%.1f dB", drive * 20f), k("drive"), real = KnobReal.linear(0f, 20f, "dB", 1)) { s.setF(k("drive"), it, it * 20f) }
                    FilterKnob("BLEND", blend, percentLabel(blend), k("blend")) { s.setF(k("blend"), it, filterBlendRaw(it)) }
                    FilterKnob("MIX", mix, percentLabel(mix), k("mix")) { s.setF(k("mix"), it) }
                    FilterKnob("KEYTRK", keytrack, percentLabel(keytrack * 2f - 1f), k("keytrack"), real = KnobReal.linear(-100f, 100f, "%", 0)) {
                        s.setF(k("keytrack"), it, it * 2f - 1f)
                    }
                }

                // Entradas O1 O2 O3 SMP al filtro n. Destino de Vital: 0 = F1, 1 = F2, 2 = F1+2, 3 = FX, 4 = OUT.
                // Cada botón cambia solo el bit de este filtro y conserva el del otro (antes F1+2 pasaba a FX y el filtro 2 no tenía entradas).
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                    val destinationInputs = listOf(
                        "O1" to "osc_1_destination",
                        "O2" to "osc_2_destination",
                        "O3" to "osc_3_destination",
                        "SMP" to "sample_destination",
                    )
                    destinationInputs.forEach { (label, key) ->
                        val dest = s.i(key, 0)
                        val toF1 = dest == 0 || dest == 2
                        val toF2 = dest == 1 || dest == 2
                        val isOn = if (n == 1) toF1 else toF2
                        Txt(
                            label, 8f,
                            if (isOn) VC.rotaryBody else VC.labelText,
                            align = TextAlign.Center,
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(2.dp))
                                .background(if (isOn) VC.gold else VC.bodyHeading)
                                .tap {
                                    val a = if (n == 1) !isOn else toF1
                                    val b = if (n == 2) !isOn else toF2
                                    s.setI(key, if (a && b) 2 else if (a) 0 else if (b) 1 else 3)
                                }
                                .padding(vertical = 4.dp),
                        )
                    }
                    if (n == 2) {
                        val key = "filter_2_filter_input"
                        val isOn = s.b(key)
                        Txt(
                            "F1", 8f, if (isOn) VC.rotaryBody else VC.labelText,
                            align = TextAlign.Center,
                            modifier = Modifier.weight(1f).clip(RoundedCornerShape(2.dp))
                                .background(if (isOn) VC.gold else VC.bodyHeading)
                                .tap { s.setB(key, !isOn) }.padding(vertical = 4.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun FilterKnob(label: String, value: Float, readout: String, dest: String?, real: KnobReal? = null, onChange: (Float) -> Unit) {
    Column(
        Modifier.width(44.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        VitalKnob(label, value, onChange, size = 32.dp, color = VC.gold, modDestination = dest, valueText = readout, real = real)
        Txt(readout, 8f, VC.bodyText, mono = true)
    }
}

// ───────────────────────── Macros + Pitch/Mod (columna izquierda) ─────────────────────────

@Composable
fun WheelControl(
    label: String, value: Float, onChange: (Float) -> Unit,
    springReturn: Boolean, color: Color, modifier: Modifier = Modifier,
    valueText: String? = null, real: KnobReal? = null,
) {
    val density = LocalDensity.current.density
    val scope = rememberCoroutineScope()
    val latestValue by rememberUpdatedState(value)
    val latestChange by rememberUpdatedState(onChange)
    var editOpen by remember { mutableStateOf(false) }
    val wheelTap = Modifier.pointerInput(Unit) { detectTapGestures(onDoubleTap = { editOpen = true }) }

    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(3.dp)) {
        if (editOpen && real != null) {
            ExactValueDialog(
                title = label, unit = real.unit, lo = real.lo, hi = real.hi, decimals = real.decimals,
                initial = real.toReal(value), hint = real.hint,
                onApply = { latestChange(real.fromReal(real.clamp(it))) },
                onDismiss = { editOpen = false },
            )
        }
        Txt(label, 7f, VC.labelText, letterSpacing = 0.5f, modifier = wheelTap)
        Canvas(
            Modifier
                .width(48.dp)
                .weight(1f)
                .clip(RoundedCornerShape(6.dp))
                .background(Color(0xFF0F0F0F))
                .border(1.dp, Color.White.copy(alpha = 0.12f), RoundedCornerShape(6.dp))
                .then(wheelTap)
                .pointerInput(Unit) {
                    var acc = 0f
                    detectVerticalDragGestures(
                        onDragStart = { acc = latestValue },
                        onDragEnd = {
                            if (springReturn) {
                                scope.launch {
                                    animate(
                                        initialValue = latestValue, targetValue = 0.5f,
                                        animationSpec = spring(dampingRatio = 0.6f, stiffness = 400f),
                                    ) { v, _ -> latestChange(v.coerceIn(0f, 1f)) }
                                }
                            }
                        },
                        onVerticalDrag = { change, dy ->
                            change.consume()
                            acc = (acc - dy / (160f * density)).coerceIn(0f, 1f)
                            latestChange(acc)
                        },
                    )
                }
        ) {
            val w = this.size.width
            val h = this.size.height
            val v = value.coerceIn(0f, 1f)
            val inset = 4.dp.toPx()
            val bodyW = w - inset * 2f
            drawRoundRect(
                Brush.horizontalGradient(listOf(Color(0xFF1A1A1A), Color(0xFF525252), Color(0xFF383838), Color(0xFF1A1A1A))),
                Offset(inset, inset), androidx.compose.ui.geometry.Size(bodyW, h - inset * 2f), CornerRadius(5.dp.toPx()),
            )
            // Estrías que se desplazan con el valor
            val spacing = 7.dp.toPx()
            val offset = (v * spacing * 2f) % spacing
            var y = -offset
            while (y < h) {
                if (y > inset && y < h - inset) {
                    drawLine(Color.White.copy(alpha = 0.10f), Offset(inset + 2.dp.toPx(), y), Offset(w - inset - 2.dp.toPx(), y), 1.dp.toPx())
                }
                y += spacing
            }
            // Relleno de valor
            val fillH = max(2.dp.toPx(), (h - inset * 2f) * v)
            drawRect(color.copy(alpha = 0.30f), Offset(inset, h - inset - fillH), androidx.compose.ui.geometry.Size(bodyW, fillH))
            // Agarre
            val thumbH = 8.dp.toPx()
            val travel = h - inset * 2f - thumbH
            val ty = inset + (1f - v) * travel
            drawRoundRect(color.copy(alpha = 0.9f), Offset(inset, ty), androidx.compose.ui.geometry.Size(bodyW, thumbH), CornerRadius(thumbH / 2f))
        }
        if (valueText != null) Txt(valueText, 7f, VC.accent, mono = true, modifier = wheelTap)
    }
}

/** Acceso rápido: etiqueta + LINK compacto; igual que MACRO n (arma la fuente y se toca el anillo de un knob). */
@Composable
private fun QuickLinkRow(label: String, source: String) {
    val s = LocalSynth.current
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Txt(
            label, 7f, VC.bodyText,
            modifier = Modifier
                .clip(RoundedCornerShape(2.dp))
                .background(VC.bodyHeading)
                .tap { s.arm(source) }
                .padding(horizontal = 5.dp, vertical = 2.dp),
        )
        LinkButton(source, compact = true)
    }
}

@Composable
fun MacrosColumn() {
    val s = LocalSynth.current

    // Mantiene los anillos de modulación al día con engine.listModulationsJSON()
    // (presets, MATRIX, otras pantallas…). No pisa un ajuste de monto en curso.
    LaunchedEffect(s) {
        while (true) {
            val json = withContext(Dispatchers.Default) { s.readEngineModulations() }
            if (json != null && !s.modEditing) s.applyEngineModulations(json)
            delay(1200)
        }
    }
    Column(
        Modifier
            .width(64.dp)
            .fillMaxHeight()
            .background(VC.headerBg)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Spacer(Modifier.height(8.dp))
        Txt("MACRO", 7f, VC.labelText, letterSpacing = 0.6f)
        Spacer(Modifier.height(4.dp))
        for (i in 0 until 4) {
            if (i > 0) Spacer(Modifier.height(14.dp))
            val key = "macro_control_${i + 1}"
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Box {
                    VitalKnob("", s.f(key, 0f), { s.setF(key, it) }, size = 34.dp, color = VC.modTeal, showsValue = true)
                    Box(Modifier.align(Alignment.TopEnd).padding(start = 22.dp)) { LinkButton(key, compact = true) }
                }
                Txt(
                    "MACRO ${i + 1}", 7f, VC.bodyText,
                    modifier = Modifier
                        .clip(RoundedCornerShape(2.dp))
                        .background(VC.bodyHeading)
                        .tap { s.arm(key) }
                        .padding(horizontal = 5.dp, vertical = 2.dp),
                )
            }
        }
        Spacer(Modifier.height(16.dp))

        Txt("MOD SRC", 7f, VC.labelText, letterSpacing = 0.6f)
        Spacer(Modifier.height(4.dp))
        QuickLinkRow("VEL", "velocity")
        Spacer(Modifier.height(4.dp))
        QuickLinkRow("NOTE", "note")
        Spacer(Modifier.height(4.dp))
        QuickLinkRow("MOD", "mod_wheel")
        Spacer(Modifier.height(4.dp))
        QuickLinkRow("AT", "aftertouch")
        Spacer(Modifier.height(16.dp))

        var pitch by remember { mutableFloatStateOf(0.5f) }
        var mod by remember { mutableFloatStateOf(0f) }
        // Rango real del bend: el que tenga pitch_bend_range en el motor (Advanced · BEND), 2 st por defecto.
        val bendRange = (wrapperOf(s.engine)?.getParameter("pitch_bend_range") ?: 2f).takeIf { it > 0f } ?: 2f
        val pitchReal = KnobReal(
            -bendRange, bendRange, "st", 2, null,
            { (it.coerceIn(0f, 1f) * 2f - 1f) * bendRange },
            { ((it / bendRange + 1f) / 2f).coerceIn(0f, 1f) },
        )
        WheelControl(
            "PITCH", pitch, { pitch = it; s.engine.pitchBend(it) }, true, VC.gold, Modifier.height(90.dp),
            valueText = pitchReal.format(pitchReal.toReal(pitch)), real = pitchReal,
        )
        Spacer(Modifier.height(4.dp))
        WheelControl(
            "MOD", mod, { mod = it; s.engine.modWheel(it) }, false, VC.modTeal, Modifier.height(90.dp),
            valueText = KnobReal.percent().let { it.format(it.toReal(mod)) }, real = KnobReal.percent(),
        )
        Spacer(Modifier.height(8.dp))
    }
}

// ───────────────────────── Columna derecha: ENV / LFO / RND ─────────────────────────

private const val ENV_TIME_MAX = 2.37842f
private const val ENV_HOLD_MAX = 1.4142135f
private val randomStyleNames = listOf("PERLIN", "S&H", "SMOOTH", "WALK")
private val tempoNames = listOf(
    "FRZ", "32/1", "16/1", "8/1", "4/1", "2/1", "1/1", "1/2", "1/4", "1/8", "1/16", "1/32", "1/64",
)
private val lfoTargetNames = listOf(
    "F1 CUT", "F2 CUT", "O1 VOL", "O2 VOL", "O3 VOL", "O1 FRAME", "O2 FRAME", "O3 FRAME",
    "MASTER", "REVERB", "DELAY",
)

private fun envTimeText(knob: Float, maxRaw: Float): String {
    val raw = kotlin.math.min(maxRaw, ENV_TIME_MAX * knob.coerceIn(0f, 1f).pow(1.25f))
    val sec = raw.toDouble().pow(4.0)
    if (sec < 1.0) return "${(sec * 1000.0).roundToInt()} ms"
    return if (sec < 10.0) String.format(Locale.US, "%.2f s", sec) else String.format(Locale.US, "%.1f s", sec)
}

/** "500" / "500ms" / "1.5s" → valor en la unidad del control; [msScale] y [sScale] convierten desde ms y s. */
private fun parseTime(text: String, msScale: Float, sScale: Float, defaultScale: Float): Float? {
    val t = text.trim().lowercase(Locale.US)
    val (number, scale) = when {
        t.endsWith("ms") -> t.dropLast(2) to msScale
        t.endsWith("s") -> t.dropLast(1) to sScale
        else -> t to defaultScale
    }
    return number.trim().toFloatOrNull()?.let { it * scale }
}

/** Tiempos de ENV en ms: raw = min(máx, 2.37842 × knob^1.25) y tiempo = raw^4 s (ver envTimeText). */
private fun envTimeReal(maxRaw: Float) = KnobReal(
    0f, maxRaw.toDouble().pow(4.0).toFloat() * 1000f, "ms", 0, null,
    { (min(maxRaw, ENV_TIME_MAX * it.coerceIn(0f, 1f).pow(1.25f)).toDouble().pow(4.0) * 1000.0).toFloat() },
    { ms ->
        val raw = (ms.coerceAtLeast(0f) / 1000f).toDouble().pow(0.25).toFloat().coerceAtMost(maxRaw)
        (raw / ENV_TIME_MAX).pow(0.8f).coerceIn(0f, 1f)
    },
    parseInput = { parseTime(it, msScale = 1f, sScale = 1000f, defaultScale = 1f) },
)

/** Curvas de ENV: potencia cruda de Vital = envPowerRaw(knob, offset); -8.75 + offset … 8.75 + offset. */
private fun envCurveReal(offset: Float) = KnobReal(
    -8.75f + offset, 8.75f + offset, "", 1, null,
    { envPowerRaw(it.coerceIn(0f, 1f), offset) },
    { (0.5f - (it - offset) / 17.5f).coerceIn(0f, 1f) },
)

/** RATE del LFO / RND en Hz: log2(Hz) = knob × 16 − 7 (0.0078 … 512 Hz). */
private val lfoHzReal = KnobReal(
    2f.pow(-7f), 512f, "Hz", 3, null,
    { 2.0.pow(it.coerceIn(0f, 1f).toDouble() * 16.0 - 7.0).toFloat() },
    { ((kotlin.math.ln(it.coerceAtLeast(2f.pow(-7f)).toDouble()) / kotlin.math.ln(2.0) + 7.0) / 16.0).toFloat().coerceIn(0f, 1f) },
    ::knobHzText,
)

/** RATE del LFO sincronizado: el knob recorre las divisiones 1…[tempoMax] de [tempoNames]. */
private fun lfoTempoReal(tempoMax: Int) = KnobReal(
    1f, tempoMax.toFloat(), "", 0,
    "Divisiones: " + (1 until tempoNames.size).joinToString(" · ") { "$it = ${tempoNames[it]}" },
    { 1f + (it.coerceIn(0f, 1f) * (tempoMax - 1)).roundToInt() },
    { ((it.roundToInt() - 1) / (tempoMax - 1).toFloat()).coerceIn(0f, 1f) },
)

/** RISE / DELAY del LFO: segundos = knob × 4. */
private val lfoSecondsReal = KnobReal(
    0f, 4f, "s", 2, null,
    { it.coerceIn(0f, 1f) * 4f },
    { (it / 4f).coerceIn(0f, 1f) },
    parseInput = { parseTime(it, msScale = 0.001f, sScale = 1f, defaultScale = 1f) },
)

private fun lfoHzText(knob: Float): String {
    val hz = 2.0.pow(knob.toDouble() * 16.0 - 7.0)
    return when {
        hz < 1.0 -> String.format(Locale.US, "%.3f Hz", hz)
        hz < 10.0 -> String.format(Locale.US, "%.2f Hz", hz)
        hz < 100.0 -> String.format(Locale.US, "%.1f Hz", hz)
        else -> String.format(Locale.US, "%.0f Hz", hz)
    }
}

@Composable
fun ModulationSidePanel() {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(5.dp)) {
        EnvPanel()
        LfoPanel()
        RandomPanel()
    }
}

// ───────────────────────── ENV / LFO estilo Serum ─────────────────────────
// Lo que muestra cada control es lo que hace el motor: tiempos = raw^4 s (ENV_TIME_MAX / ENV_HOLD_MAX de Vital),
// curvas = potencia cruda de Vital (-17.5 × (knob − 0.5), + offsets de ENV 1 ya calibrados), RISE/DELAY del LFO =
// segundos de lfo_N_fade_time / lfo_N_delay_time (mapping.py: 4 s a fondo). No son valores medidos de un video.

private fun envPowerRaw(ui: Float, offset: Float): Float = -17.5f * (ui - 0.5f) + offset

private fun secondsText(sec: Float): String = when {
    sec < 0.0005f -> "0 ms"
    sec < 1f -> "${(sec * 1000f).roundToInt()} ms"
    sec < 10f -> String.format(Locale.US, "%.2f s", sec)
    else -> String.format(Locale.US, "%.1f s", sec)
}

/** Envolvente con DELAY y las tres curvas (attack / decay / release) tal como las calcula Vital (powerScale). */
@Composable
private fun SerumEnvelopeView(
    dly: Float, attack: Float, hold: Float, decay: Float, sustain: Float, release: Float,
    attackPower: Float, decayPower: Float, releasePower: Float,
    color: Color, modifier: Modifier = Modifier,
) {
    Canvas(modifier.widget()) {
        val w = this.size.width
        val h = this.size.height
        val pad = h * 0.1f
        val sustainHold = 0.18f
        val total = dly + attack + hold + decay + release + sustainHold + 0.001f
        val xD = dly / total * w
        val xA = xD + attack / total * w
        val xH = xA + hold / total * w
        val xDec = xH + decay / total * w
        val xS = xDec + sustainHold / total * w
        val xR = min(w, xS + release / total * w)
        val yT = pad
        val yB = h - pad
        val yS = yT + (yB - yT) * (1f - sustain)
        val steps = 20
        val pts = ArrayList<Offset>()
        pts.add(Offset(0f, yB)); pts.add(Offset(xD, yB))
        for (i in 1..steps) {
            val t = i / steps.toFloat()
            pts.add(Offset(xD + (xA - xD) * t, yB + (yT - yB) * serumPowerScale(t, attackPower)))
        }
        pts.add(Offset(xH, yT))
        for (i in 1..steps) {
            val t = i / steps.toFloat()
            pts.add(Offset(xH + (xDec - xH) * t, yT + (yS - yT) * serumPowerScale(t, decayPower)))
        }
        pts.add(Offset(xS, yS))
        for (i in 1..steps) {
            val t = i / steps.toFloat()
            pts.add(Offset(xS + (xR - xS) * t, yS + (yB - yS) * serumPowerScale(t, releasePower)))
        }
        drawCurve(pts, color, 0.12f, yB, mainW = 2f, glowAlpha = 0.25f, mainAlpha = 0.95f)
    }
}

@Composable
private fun EnvPanel() {
    val s = LocalSynth.current
    var tab by remember { mutableIntStateOf(0) }
    val n = tab + 1
    fun k(stage: String) = "env_${n}_$stage"
    val dly = s.f(k("delay"), 0f)
    val attack = s.f(k("attack"), 0.1733f)   // 5 ms, igual que jni_bridge.cpp
    val hold = s.f(k("hold"), 0f)
    val decay = s.f(k("decay"), 0.42f)
    val sustain = s.f(k("sustain"), 1f)
    val release = s.f(k("release"), 0.3088f)   // 90 ms, default de Vital
    val attackCurve = s.f(k("attack_power"), 0.5f)
    val decayCurve = s.f(k("decay_power"), 0.5f)
    val releaseCurve = s.f(k("release_power"), 0.5f)
    val atkOff = if (n == 1) 3f else 0f
    val decRelOff = if (n == 1) 2f else 0f
    val atkPow = envPowerRaw(attackCurve, atkOff)
    val decPow = envPowerRaw(decayCurve, decRelOff)
    val relPow = envPowerRaw(releaseCurve, decRelOff)

    Panel(Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth()) {
            Row(
                Modifier.fillMaxWidth().background(VC.bodyHeading).padding(horizontal = 8.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                    for (i in 0 until 6) {
                        Chip("ENV ${i + 1}", tab == i, VC.modTeal) { tab = i }
                    }
                }
                LinkButton("env_$n")
            }
            Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SerumEnvelopeView(
                    dly, attack, hold, decay, sustain, release, atkPow, decPow, relPow, VC.modTeal,
                    Modifier.fillMaxWidth().height(78.dp),
                )
                Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                    VitalKnob(
                        "DLY", dly, {
                            val raw = min(ENV_HOLD_MAX, ENV_TIME_MAX * it.coerceIn(0f, 1f).pow(1.25f))
                            s.setF(k("delay"), it, raw)
                        },
                        size = 34.dp, color = VC.modTeal, modDestination = k("delay"),
                        valueText = envTimeText(dly, ENV_HOLD_MAX), showsValue = true, real = envTimeReal(ENV_HOLD_MAX),
                    )
                    VitalKnob(
                        "ATK", attack, {
                            val raw = min(ENV_TIME_MAX, ENV_TIME_MAX * it.coerceIn(0f, 1f).pow(1.25f))
                            s.setF(k("attack"), it, raw)
                        },
                        size = 34.dp, color = VC.modTeal, modDestination = k("attack"),
                        valueText = envTimeText(attack, ENV_TIME_MAX), showsValue = true, real = envTimeReal(ENV_TIME_MAX),
                    )
                    VitalKnob(
                        "HLD", hold, {
                            val raw = min(ENV_HOLD_MAX, ENV_TIME_MAX * it.coerceIn(0f, 1f).pow(1.25f))
                            s.setF(k("hold"), it, raw)
                        },
                        size = 34.dp, color = VC.modTeal, modDestination = k("hold"),
                        valueText = envTimeText(hold, ENV_HOLD_MAX), showsValue = true, real = envTimeReal(ENV_HOLD_MAX),
                    )
                    VitalKnob(
                        "DEC", decay, {
                            val raw = min(ENV_TIME_MAX, ENV_TIME_MAX * it.coerceIn(0f, 1f).pow(1.25f))
                            s.setF(k("decay"), it, raw)
                        },
                        size = 34.dp, color = VC.modTeal, modDestination = k("decay"),
                        valueText = envTimeText(decay, ENV_TIME_MAX), showsValue = true, real = envTimeReal(ENV_TIME_MAX),
                    )
                    VitalKnob(
                        "SUS", sustain, { s.setF(k("sustain"), it) },
                        size = 34.dp, color = VC.modTeal, modDestination = k("sustain"), showsValue = true,
                    )
                    VitalKnob(
                        "REL", release, {
                            val raw = min(ENV_TIME_MAX, ENV_TIME_MAX * it.coerceIn(0f, 1f).pow(1.25f))
                            s.setF(k("release"), it, raw)
                        },
                        size = 34.dp, color = VC.modTeal, modDestination = k("release"),
                        valueText = envTimeText(release, ENV_TIME_MAX), showsValue = true, real = envTimeReal(ENV_TIME_MAX),
                    )
                }
                Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), horizontalArrangement = Arrangement.spacedBy(18.dp)) {
                    VitalKnob(
                        "ATK CRV", attackCurve, { s.setF(k("attack_power"), it, envPowerRaw(it, atkOff)) },
                        size = 34.dp, color = VC.gold, showsValue = true,
                        valueText = String.format(Locale.US, "%+.1f", atkPow), real = envCurveReal(atkOff),
                    )
                    VitalKnob(
                        "DEC CRV", decayCurve, { s.setF(k("decay_power"), it, envPowerRaw(it, decRelOff)) },
                        size = 34.dp, color = VC.gold, showsValue = true,
                        valueText = String.format(Locale.US, "%+.1f", decPow), real = envCurveReal(decRelOff),
                    )
                    VitalKnob(
                        "REL CRV", releaseCurve, { s.setF(k("release_power"), it, envPowerRaw(it, decRelOff)) },
                        size = 34.dp, color = VC.gold, showsValue = true,
                        valueText = String.format(Locale.US, "%+.1f", relPow), real = envCurveReal(decRelOff),
                    )
                }
            }
        }
    }
}

// ── LFO ──

private fun serumReadLfoPoints(w: VitalEngineWrapper?, lfo: Int): FloatArray =
    try { w?.getLfoPoints(lfo) ?: FloatArray(0) } catch (_: Throwable) { FloatArray(0) }

private fun serumReadLfoPowers(w: VitalEngineWrapper?, lfo: Int): FloatArray =
    try { w?.getLfoPowers(lfo) ?: FloatArray(0) } catch (_: Throwable) { FloatArray(0) }

/**
 * Editor de nodos: tocar un hueco agrega un nodo, arrastrar mueve el nodo, doble toque lo borra y arrastrar el rombo
 * del tramo cambia su curva (potencia de Vital: p = 2·ln(1/g − 1) con g = progreso a mitad de tramo).
 * La orientación de Y y el signo de la potencia salen de SerumBridge.lfoCalibration (medido contra el motor).
 */
@Composable
private fun SerumLfoNodeEditor(lfo: Int, version: Int, color: Color, modifier: Modifier = Modifier) {
    val s = LocalSynth.current
    val density = LocalDensity.current.density
    val wrapper = remember(s.engine) { wrapperOf(s.engine) }
    val calib = remember { try { SerumBridge.lfoCalibration() } catch (_: Throwable) { null } }
    val valueIsOneMinusY = calib == null || calib.size < 2 || calib[0] > 0.5f
    val powerSign = if (calib != null && calib.size >= 2 && calib[1] < 0f) -1f else 1f
    var gridX by remember { mutableIntStateOf(8) }
    var gridY by remember { mutableIntStateOf(4) }
    var snap by remember { mutableStateOf(true) }
    var reload by remember { mutableIntStateOf(0) }
    var pts by remember(lfo, version, reload) { mutableStateOf(serumReadLfoPoints(wrapper, lfo)) }
    var pows by remember(lfo, version, reload) { mutableStateOf(serumReadLfoPowers(wrapper, lfo)) }
    var dragNode by remember { mutableIntStateOf(-1) }
    var dragCurve by remember { mutableIntStateOf(-1) }
    val padPx = 6f * density

    fun toPx(x: Float, y: Float, w: Float, h: Float): Offset {
        val sy = if (valueIsOneMinusY) y else 1f - y
        return Offset(padPx + x * (w - 2f * padPx), padPx + sy * (h - 2f * padPx))
    }

    fun fromPx(o: Offset, w: Float, h: Float): Pair<Float, Float> {
        val x = ((o.x - padPx) / (w - 2f * padPx)).coerceIn(0f, 1f)
        val sy = ((o.y - padPx) / (h - 2f * padPx)).coerceIn(0f, 1f)
        return Pair(x, if (valueIsOneMinusY) sy else 1f - sy)
    }

    fun snapped(v: Float, div: Int): Float = if (snap) (v * div).roundToInt() / div.toFloat() else v

    fun nearestNode(o: Offset, w: Float, h: Float, r: Float): Int {
        var best = -1
        var bestD = r
        for (i in 0 until pts.size / 2) {
            val p = toPx(pts[i * 2], pts[i * 2 + 1], w, h)
            val d = hypot(p.x - o.x, p.y - o.y)
            if (d <= bestD) { bestD = d; best = i }
        }
        return best
    }

    fun handlePos(seg: Int, w: Float, h: Float): Offset? {
        if (seg < 0 || seg >= pts.size / 2 - 1) return null
        val x0 = pts[seg * 2]
        val y0 = pts[seg * 2 + 1]
        val x1 = pts[seg * 2 + 2]
        val y1 = pts[seg * 2 + 3]
        if (x1 - x0 < 0.02f || abs(y1 - y0) < 0.02f) return null
        val p = pows.getOrElse(seg) { 0f } * powerSign
        val g = serumPowerScale(0.5f, p)
        return toPx(x0 + (x1 - x0) * 0.5f, y0 + (y1 - y0) * g, w, h)
    }

    fun nearestHandle(o: Offset, w: Float, h: Float, r: Float): Int {
        for (seg in 0 until pts.size / 2 - 1) {
            val hp = handlePos(seg, w, h) ?: continue
            if (hypot(hp.x - o.x, hp.y - o.y) <= r) return seg
        }
        return -1
    }

    Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Canvas(
            Modifier
                .fillMaxWidth()
                .height(112.dp)
                .widget()
                .pointerInput(lfo, version) {
                    detectTapGestures(
                        onDoubleTap = { off ->
                            val w = this.size.width.toFloat()
                            val h = this.size.height.toFloat()
                            val i = nearestNode(off, w, h, 18f * density)
                            if (i > 0 && i < pts.size / 2 - 1) {
                                wrapper?.removeLfoPoint(lfo, i)
                                reload++
                            }
                        },
                        onTap = { off ->
                            val w = this.size.width.toFloat()
                            val h = this.size.height.toFloat()
                            if (pts.size >= 4 && nearestNode(off, w, h, 16f * density) < 0 && nearestHandle(off, w, h, 14f * density) < 0) {
                                val raw = fromPx(off, w, h)
                                val x = snapped(raw.first, gridX)
                                val y = snapped(raw.second, gridY)
                                var after = 0
                                for (i in 0 until pts.size / 2) if (pts[i * 2] <= x) after = i
                                wrapper?.addLfoPoint(lfo, after, x, y)
                                reload++
                            }
                        },
                    )
                }
                .pointerInput(lfo, version) {
                    detectDragGestures(
                        onDragStart = { off ->
                            val w = this.size.width.toFloat()
                            val h = this.size.height.toFloat()
                            dragNode = nearestNode(off, w, h, 20f * density)
                            dragCurve = if (dragNode >= 0) -1 else nearestHandle(off, w, h, 18f * density)
                        },
                        onDragEnd = { dragNode = -1; dragCurve = -1 },
                        onDragCancel = { dragNode = -1; dragCurve = -1 },
                        onDrag = { change, _ ->
                            change.consume()
                            val w = this.size.width.toFloat()
                            val h = this.size.height.toFloat()
                            val raw = fromPx(change.position, w, h)
                            if (dragNode >= 0) {
                                wrapper?.setLfoPoint(lfo, dragNode, snapped(raw.first, gridX), snapped(raw.second, gridY))
                                pts = serumReadLfoPoints(wrapper, lfo)
                            } else if (dragCurve >= 0 && dragCurve < pts.size / 2 - 1) {
                                val ya = pts[dragCurve * 2 + 1]
                                val yb = pts[dragCurve * 2 + 3]
                                if (abs(yb - ya) > 0.001f) {
                                    val g = ((raw.second - ya) / (yb - ya)).coerceIn(0.02f, 0.98f)
                                    val p = (2f * kotlin.math.ln(1f / g - 1f)).coerceIn(-20f, 20f)
                                    wrapper?.setLfoPower(lfo, dragCurve, p * powerSign)
                                    pows = serumReadLfoPowers(wrapper, lfo)
                                }
                            }
                        },
                    )
                }
        ) {
            val w = this.size.width
            val h = this.size.height
            for (i in 0..gridX) {
                val x = padPx + i / gridX.toFloat() * (w - 2f * padPx)
                drawLine(Color.White.copy(alpha = if (i * 2 == gridX) 0.14f else 0.05f), Offset(x, 0f), Offset(x, h), 1.dp.toPx())
            }
            for (j in 0..gridY) {
                val y = padPx + j / gridY.toFloat() * (h - 2f * padPx)
                drawLine(Color.White.copy(alpha = if (j * 2 == gridY) 0.14f else 0.05f), Offset(0f, y), Offset(w, y), 1.dp.toPx())
            }
            val n = pts.size / 2
            if (n >= 2) {
                val path = Path()
                val first = toPx(pts[0], pts[1], w, h)
                path.moveTo(first.x, first.y)
                for (seg in 0 until n - 1) {
                    val x0 = pts[seg * 2]
                    val y0 = pts[seg * 2 + 1]
                    val x1 = pts[seg * 2 + 2]
                    val y1 = pts[seg * 2 + 3]
                    val p = pows.getOrElse(seg) { 0f } * powerSign
                    if (x1 - x0 < 0.0001f) {
                        val e = toPx(x1, y1, w, h)
                        path.lineTo(e.x, e.y)
                    } else {
                        val steps = 18
                        for (st in 1..steps) {
                            val t = st / steps.toFloat()
                            val o = toPx(x0 + (x1 - x0) * t, y0 + (y1 - y0) * serumPowerScale(t, p), w, h)
                            path.lineTo(o.x, o.y)
                        }
                    }
                }
                drawPath(path, color.copy(alpha = 0.25f), style = Stroke(5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
                drawPath(path, color, style = Stroke(1.6.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
                for (seg in 0 until n - 1) {
                    val hp = handlePos(seg, w, h) ?: continue
                    val r = 3.5.dp.toPx()
                    drawRect(
                        if (seg == dragCurve) VC.gold else VC.gold.copy(alpha = 0.7f),
                        Offset(hp.x - r, hp.y - r), Size(2f * r, 2f * r),
                    )
                }
                for (i in 0 until n) {
                    val p = toPx(pts[i * 2], pts[i * 2 + 1], w, h)
                    drawCircle(if (i == dragNode) Color.White else color, if (i == dragNode) 6.dp.toPx() else 4.5.dp.toPx(), p)
                    drawCircle(Color.Black.copy(alpha = 0.5f), 4.5.dp.toPx(), p, style = Stroke(1.dp.toPx()))
                }
            }
        }
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Txt("X", 7f, VC.labelText)
            listOf(4, 8, 16, 32).forEach { g ->
                Chip("$g", gridX == g, VC.modTeal, size = 7f, padH = 4.dp, padV = 3.dp, selectedText = Color.Black) { gridX = g }
            }
            Txt("Y", 7f, VC.labelText)
            listOf(2, 4, 8, 16).forEach { g ->
                Chip("$g", gridY == g, VC.modTeal, size = 7f, padH = 4.dp, padV = 3.dp, selectedText = Color.Black) { gridY = g }
            }
            Chip("SNAP", snap, VC.modTeal, size = 7f, padH = 4.dp, padV = 3.dp, selectedText = Color.Black) { snap = !snap }
            Chip("FLIP H", false, VC.modTeal, size = 7f, padH = 4.dp, padV = 3.dp) {
                wrapper?.flipLfoHorizontal(lfo); reload++
            }
            Chip("FLIP V", false, VC.modTeal, size = 7f, padH = 4.dp, padV = 3.dp) {
                wrapper?.flipLfoVertical(lfo); reload++
            }
        }
    }
}

/** Formas oficiales de Serum 2 (BASIC / SIDECHAIN / RHYTHMIC / AUDIOTENT) → se cargan en el LFO como nodos editables. */
@Composable
private fun SerumLfoShapeBrowser(lfo: Int, smooth: Boolean, onApplied: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    var cat by remember { mutableIntStateOf(0) }
    var current by remember(lfo) { mutableStateOf("") }
    val shapes = remember(cat) { SerumLfoLibrary.inCategory(SerumLfoLibrary.categories[cat]) }
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(2.dp), verticalAlignment = Alignment.CenterVertically) {
            Chip(if (open) "SHAPES ▴" else "SHAPES ▾", open, VC.modTeal, size = 7f, padH = 4.dp, padV = 3.dp, selectedText = Color.Black) { open = !open }
            if (current.isNotEmpty()) Txt(current, 8f, VC.modTeal, mono = true)
        }
        if (open) {
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                SerumLfoLibrary.categories.forEachIndexed { i, name ->
                    Chip(name, cat == i, VC.modTeal, size = 7f, padH = 4.dp, padV = 3.dp, selectedText = Color.Black) { cat = i }
                }
            }
            LazyColumn(Modifier.fillMaxWidth().height(104.dp).widget()) {
                items(shapes) { shape ->
                    Txt(
                        shape.name, 8f, if (shape.name == current) VC.modTeal else VC.bodyText,
                        modifier = Modifier.fillMaxWidth().tap {
                            val ok = try { SerumBridge.applyLfoShape(lfo, shape.xyc, smooth) } catch (_: Throwable) { false }
                            if (ok) { current = shape.name; onApplied() }
                        }.padding(horizontal = 8.dp, vertical = 5.dp),
                    )
                }
            }
        }
    }
}

// Serum: TRIG / ENV / OFF  ·  BPM / TRIP / DOT / HZ. Valores de Vital: sync_type 0 Trigger · 2 Envelope · 1 Sync (marcha libre);
// lfo_N_sync 1 tempo · 3 triplet · 2 dotted · 0 Hz.
private val serumLfoModes = listOf("TRIG" to 0, "ENV" to 2, "OFF" to 1)
private val serumLfoTimes = listOf("BPM" to 1, "TRIP" to 3, "DOT" to 2, "HZ" to 0)

@Composable
private fun LfoPanel() {
    val s = LocalSynth.current
    var tab by remember { mutableIntStateOf(0) }
    var shapeVersion by remember { mutableIntStateOf(0) }
    val n = tab + 1
    fun k(suffix: String) = "lfo_${n}_$suffix"
    val smooth = s.b(k("smooth_mode"))
    val rate = s.f(k("frequency"), 0.5f)        // log2(Hz) = 1, igual que random_N_frequency
    val sync = s.i(k("sync"), 1)
    val tempo = s.i(k("tempo"), 8)              // 1/4, default de Vital (igual que RND)
    val syncType = s.i(k("sync_type"), 0)
    val scope = rememberCoroutineScope()
    val isHz = sync == 0 || sync == 4
    val tempoMax = tempoNames.size - 1
    val tempoIdx = tempo.coerceIn(1, tempoMax)
    val rateDest = if (sync in 1..3) k("tempo") else k("frequency")

    Panel(Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth()) {
            Row(
                Modifier.fillMaxWidth().background(VC.bodyHeading).padding(horizontal = 8.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                    for (i in 0 until 8) {
                        Chip("LFO ${i + 1}", tab == i, VC.modTeal) { tab = i }
                    }
                }
                LinkButton("lfo_$n")
            }
            Column(Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                SerumLfoNodeEditor(tab, shapeVersion, VC.modTeal)
                SerumLfoShapeBrowser(tab, smooth) { shapeVersion++ }

                Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                    listOf("TRI" to 1, "SIN" to 3, "SQ" to 2, "SAW" to 4).forEach { (name, code) ->
                        Chip(name, false, VC.modTeal, size = 7f, padH = 4.dp, padV = 3.dp) {
                            s.setUi(k("shape_ui"), code.toFloat())
                            s.engine.setLfoShape(tab, code)
                            shapeVersion++
                        }
                    }
                    Chip("SMOOTH", smooth, VC.modTeal, size = 7f, padH = 4.dp, padV = 3.dp, selectedText = Color.Black) {
                        s.setB(k("smooth_mode"), !smooth)
                    }
                }

                Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.Top) {
                    val rateText = when {
                        sync == 0 -> lfoHzText(rate)
                        sync == 4 -> "KEY"
                        else -> (tempoNames.getOrNull(tempoIdx) ?: "") + (if (sync == 2) " D" else if (sync == 3) " T" else "")
                    }
                    // En BPM / TRIP / DOT el knob recorre las divisiones (1/64 … 32/1); en HZ, la frecuencia.
                    // mapping.py: la modulación de RATE va a lfo_N_tempo con el LFO sincronizado y a lfo_N_frequency en Hz.
                    VitalKnob(
                        "RATE",
                        if (isHz) rate else (tempoIdx - 1) / (tempoMax - 1).toFloat(),
                        { v ->
                            if (isHz) s.setF(k("frequency"), v, v * 16f - 7f)
                            else s.setI(k("tempo"), (1 + (v * (tempoMax - 1)).roundToInt()).coerceIn(1, tempoMax))
                        },
                        size = 32.dp, color = VC.modTeal,
                        modDestination = rateDest,
                        valueText = rateText, showsValue = true,
                        real = if (isHz) lfoHzReal else lfoTempoReal(tempoMax),
                    )
                    VitalKnob("PHASE", s.f(k("phase"), 0f), { s.setF(k("phase"), it) }, size = 32.dp, color = VC.modTeal, modDestination = k("phase"), showsValue = true, real = KnobReal.linear(0f, 360f, "°", 0))
                    VitalKnob("AMT", s.f(k("amount"), if (n == 1) 0.3f else 0f), { s.setF(k("amount"), it) }, size = 32.dp, color = VC.modTeal, showsValue = true)
                    Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                        serumLfoModes.forEach { (name, type) ->
                            Chip(name, syncType == type, VC.modTeal, size = 7f, padH = 4.dp, padV = 3.dp, selectedText = Color.Black) {
                                s.setI(k("sync_type"), type)
                            }
                        }
                    }
                }

                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                    serumLfoTimes.forEach { (name, code) ->
                        Chip(name, sync == code, VC.modTeal, size = 7f, padH = 4.dp, padV = 3.dp, selectedText = Color.Black) {
                            s.setI(k("sync"), code)
                        }
                    }
                }

                // LFO -> LFO RATE: otro LFO modula la velocidad de este (lfo_M -> lfo_N_frequency / lfo_N_tempo).
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(2.dp), verticalAlignment = Alignment.CenterVertically) {
                    Txt("RATE MOD", 7f, VC.labelText)
                    for (i in 1..8) {
                        if (i == n) continue
                        val src = "lfo_$i"
                        val conn = s.modsTo(rateDest).firstOrNull { it.source == src }
                        val active = conn != null && conn.amount != 0f
                        Chip("L$i", active, VC.modRing, size = 7f, padH = 4.dp, padV = 3.dp, selectedText = Color.Black) {
                            if (active) s.removeMod(src, rateDest) else s.setModAmount(src, rateDest, 0.5f)
                        }
                    }
                }
                val rateMod = s.modsTo(rateDest).firstOrNull { it.source.startsWith("lfo_") && it.amount != 0f }
                if (rateMod != null) {
                    Column(Modifier.fillMaxWidth().padding(horizontal = 4.dp)) {
                        Txt("L${rateMod.source.substringAfterLast('_')} → RATE  ${modPercent(rateMod.amount)}", 8f, VC.modRing, mono = true)
                        ModAmountSlider(rateMod.amount) { s.setModAmount(rateMod.source, rateDest, it) }
                    }
                }

                // RISE (fade_time) y DELAY (delay_time): mapping.py los lleva a lfo_N_fade_time / lfo_N_delay_time, 4 s a fondo.
                Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    val fade = s.f(k("fade_time"), 0f)
                    val dly = s.f(k("delay_time"), 0f)
                    VitalKnob(
                        "DELAY", dly, { s.setF(k("delay_time"), it, it * 4f) },
                        size = 28.dp, color = VC.modTeal, modDestination = k("delay_time"),
                        valueText = secondsText(dly * 4f), showsValue = true, real = lfoSecondsReal,
                    )
                    VitalKnob(
                        "RISE", fade, { s.setF(k("fade_time"), it, it * 4f) },
                        size = 28.dp, color = VC.modTeal, modDestination = k("fade_time"),
                        valueText = secondsText(fade * 4f), showsValue = true, real = lfoSecondsReal,
                    )
                }

                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                    lfoTargetNames.forEachIndexed { idx, name ->
                        // Encendido = hay modulación lfo_N → destino en el motor (modsByDest, igual que RATE MOD).
                        val src = "lfo_$n"
                        val dest = lfoTargetDestinations[idx]
                        val active = s.modsTo(dest).any { it.source == src && it.amount != 0f }
                        Chip(name, active, VC.modTeal, size = 7f, padH = 4.dp, padV = 3.dp, selectedText = Color.Black) {
                            s.setUi(k("target"), idx.toFloat())
                            s.engine.setLfoTarget(tab, idx)
                            // Releer el motor ya (sin esperar el refresco periódico) y, si conectó, llevar AMT a 0.35.
                            scope.launch {
                                val json = withContext(Dispatchers.Default) { s.readEngineModulations() } ?: return@launch
                                s.applyEngineModulations(json)
                                if (s.modsTo(dest).any { it.source == src && it.amount != 0f }) s.setF(k("amount"), 0.35f)
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun syncedRateText(rate: Float, sync: Int, tempo: Int): String = when {
    sync == 0 -> lfoHzText(rate)
    sync == 4 -> "KEY"
    else -> (tempoNames.getOrNull(tempo) ?: "") + (if (sync == 2) " D" else if (sync == 3) " T" else "")
}

@Composable
private fun TempoStepper(value: Int, color: Color, onChange: (Int) -> Unit) {
    Row(
        Modifier.clip(RoundedCornerShape(3.dp)).background(VC.widgetBg),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        KnobLabel("TEMPO")
        Box(Modifier.size(20.dp, 22.dp).tap { onChange(max(0, value - 1)) }, contentAlignment = Alignment.Center) {
            Chevron(0, VC.labelText)
        }
        Txt(tempoNames.getOrNull(value) ?: "", 9f, color, mono = true, align = TextAlign.Center, modifier = Modifier.width(34.dp))
        Box(Modifier.size(20.dp, 22.dp).tap { onChange(min(tempoNames.size - 1, value + 1)) }, contentAlignment = Alignment.Center) {
            Chevron(1, VC.labelText)
        }
    }
}

/** RND 1–4: STYLE · RATE · SYNC (SEC/TEMPO/DOT/TRIP/KEY + TEMPO) · STEREO (random_N_*). */
@Composable
private fun RandomPanel() {
    val s = LocalSynth.current
    var tab by remember { mutableIntStateOf(0) }
    val n = tab + 1
    fun k(suffix: String) = "random_${n}_$suffix"
    val style = s.i(k("style"), 0)
    val rate = s.f(k("frequency"), 0.5f)           // 0.5 → log2(Hz) = 1
    val sync = s.i(k("sync"), 1)
    val tempo = s.i(k("tempo"), 8).coerceIn(0, tempoNames.size - 1)
    val stereo = s.b(k("stereo"))

    Panel(Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth()) {
            Row(
                Modifier.fillMaxWidth().background(VC.bodyHeading).padding(horizontal = 8.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                    for (i in 0 until 4) {
                        Chip("RND ${i + 1}", tab == i, VC.gold) { tab = i }
                    }
                }
                LinkButton("random_$n")
            }
            Column(Modifier.fillMaxWidth().padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    // STYLE
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Txt("STYLE", 7f, VC.labelText, FontWeight.Normal)
                        Row(
                            Modifier.clip(RoundedCornerShape(3.dp)).background(VC.widgetBg),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(Modifier.size(18.dp, 22.dp).tap { s.setI(k("style"), max(0, style - 1)) }, contentAlignment = Alignment.Center) {
                                Chevron(0, VC.labelText)
                            }
                            Txt(
                                randomStyleNames[min(style, randomStyleNames.size - 1)], 9f, VC.gold,
                                align = TextAlign.Center, modifier = Modifier.width(56.dp),
                            )
                            Box(Modifier.size(18.dp, 22.dp).tap { s.setI(k("style"), min(randomStyleNames.size - 1, style + 1)) }, contentAlignment = Alignment.Center) {
                                Chevron(1, VC.labelText)
                            }
                        }
                    }
                    // RATE (log2 Hz como lfo_N_frequency; en modos TEMPO el valor lo da TEMPO)
                    VitalKnob(
                        "RATE", rate, { s.setF(k("frequency"), it, it * 16f - 7f) },
                        size = 32.dp, color = VC.gold,
                        modDestination = if (sync in 1..3) k("tempo") else k("frequency"),
                        valueText = syncedRateText(rate, sync, tempo), showsValue = true,
                        real = KnobReal(
                            lfoHzReal.lo, lfoHzReal.hi, lfoHzReal.unit, lfoHzReal.decimals,
                            if (sync in 1..3) "En TEMPO / DOT / TRIP la velocidad audible la da el selector TEMPO; este valor es la frecuencia base." else null,
                            lfoHzReal.toReal, lfoHzReal.fromReal, lfoHzReal.fmt,
                        ),
                    )
                    // STEREO
                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Txt("STEREO", 7f, VC.labelText, FontWeight.Normal)
                        Chip(
                            if (stereo) "ON" else "OFF", stereo, VC.gold,
                            size = 9f, padH = 10.dp, padV = 5.dp,
                        ) { s.setB(k("stereo"), !stereo) }
                    }
                }

                // SYNC
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Txt("SYNC", 7f, VC.labelText, FontWeight.Normal)
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                        listOf("SEC", "TEMPO", "DOT", "TRIP", "KEY").forEachIndexed { idx, name ->
                            Chip(name, sync == idx, VC.gold, size = 7f, padH = 5.dp, padV = 4.dp) {
                                s.setI(k("sync"), idx)
                            }
                        }
                    }
                }

                if (sync in 1..3) {
                    TempoStepper(tempo, VC.gold) { s.setI(k("tempo"), it) }
                }
            }
        }
    }
}

// ───────────────────────── Teclado fino ─────────────────────────

private val WHITE_PCS = setOf(0, 2, 4, 5, 7, 9, 11)
private val BLACK_PCS = setOf(1, 3, 6, 8, 10)

private fun hitNote(x: Float, y: Float, w: Float, h: Float, whites: List<Int>, blacks: List<Int>): Int? {
    if (w <= 0f || x < 0f || y < 0f || x > w || y > h || whites.isEmpty()) return null
    val ww = w / whites.size
    val bw = ww * 0.58f
    val bh = h * 0.58f
    if (y <= bh) {
        for (note in blacks) {
            val bx = whites.count { it < note } * ww - bw * 0.5f
            if (x >= bx && x <= bx + bw) return note
        }
    }
    return whites[min((x / ww).toInt(), whites.size - 1)]
}

@Composable
fun VitalKeyboard(
    modifier: Modifier = Modifier,
    onNoteOn: (Int, Float) -> Unit,
    onNoteOff: (Int) -> Unit,
    onAllNotesOff: () -> Unit,
) {
    var octaveShift by remember { mutableIntStateOf(0) }
    var active by remember { mutableStateOf(setOf<Int>()) }
    val lowest = 48 + octaveShift * 12
    val highest = 72 + octaveShift * 12
    val whites = remember(lowest) { (lowest..highest).filter { it % 12 in WHITE_PCS } }
    val blacks = remember(lowest) { (lowest..highest).filter { it % 12 in BLACK_PCS } }

    Row(modifier.background(VC.headerBg)) {
        // Tira de octava
        Column(
            Modifier.width(40.dp).fillMaxHeight().background(VC.headerBg),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterVertically),
        ) {
            Box(
                Modifier.size(28.dp, 18.dp).clip(RoundedCornerShape(2.dp)).background(VC.bodyHeading)
                    .tap { if (octaveShift < 2) { onAllNotesOff(); active = emptySet(); octaveShift += 1 } },
                contentAlignment = Alignment.Center,
            ) { Chevron(2, if (octaveShift < 2) VC.accent else VC.labelText, boxSize = 9.dp) }
            Txt("C${lowest / 12 - 1}", 8f, VC.bodyText, mono = true)
            Box(
                Modifier.size(28.dp, 18.dp).clip(RoundedCornerShape(2.dp)).background(VC.bodyHeading)
                    .tap { if (octaveShift > -2) { onAllNotesOff(); active = emptySet(); octaveShift -= 1 } },
                contentAlignment = Alignment.Center,
            ) { Chevron(3, if (octaveShift > -2) VC.accent else VC.labelText, boxSize = 9.dp) }
        }

        Canvas(
            Modifier
                .weight(1f)
                .fillMaxHeight()
                .background(VC.widgetBg)
                .pointerInput(lowest) {
                    val held = HashMap<Long, Int>()
                    fun release(note: Int) {
                        if (held.values.none { it == note }) {
                            active = active - note
                            onNoteOff(note)
                        }
                    }
                    awaitPointerEventScope {
                        while (true) {
                            val event = awaitPointerEvent()
                            for (ch in event.changes) {
                                val id = ch.id.value
                                val prev = held[id]
                                if (ch.pressed) {
                                    val note = hitNote(
                                        ch.position.x, ch.position.y,
                                        this.size.width.toFloat(), this.size.height.toFloat(),
                                        whites, blacks,
                                    )
                                    if (note != prev) {
                                        if (prev != null) { held.remove(id); release(prev) }
                                        if (note != null) {
                                            held[id] = note
                                            if (note !in active) {
                                                active = active + note
                                                onNoteOn(note, if (note % 12 in BLACK_PCS) 0.82f else 0.78f)
                                            }
                                        }
                                    }
                                    ch.consume()
                                } else if (prev != null) {
                                    held.remove(id)
                                    release(prev)
                                    ch.consume()
                                }
                            }
                        }
                    }
                }
        ) {
            val w = this.size.width
            val h = this.size.height
            val ww = w / max(whites.size, 1)
            val bw = ww * 0.58f
            val bh = h * 0.58f
            val corner = CornerRadius(4.dp.toPx())

            whites.forEachIndexed { idx, note ->
                val pressed = note in active
                val x = idx * ww
                drawRoundRect(
                    Brush.verticalGradient(
                        if (pressed) listOf(Color(0xFFB8B8B8), Color(0xFFD1D1D1), Color(0xFFC7C7C7))
                        else listOf(Color(0xFFF7F7F7), Color(0xFFE8E8E8), Color(0xFFD6D6D6)),
                        startY = 0f, endY = h,
                    ),
                    Offset(x, 0f), androidx.compose.ui.geometry.Size(ww - 1.dp.toPx(), h), corner,
                )
                if (pressed) {
                    val ph = h * 0.22f
                    drawRoundRect(
                        VC.accent.copy(alpha = 0.45f),
                        Offset(x, h - ph), androidx.compose.ui.geometry.Size(ww - 1.dp.toPx(), ph), CornerRadius(3.dp.toPx()),
                    )
                }
                drawRect(
                    Color.Black.copy(alpha = 0.18f),
                    Offset(x, h - 5.dp.toPx()), androidx.compose.ui.geometry.Size(ww - 1.dp.toPx(), 5.dp.toPx()),
                )
            }
            blacks.forEach { note ->
                val pressed = note in active
                val bx = whites.count { it < note } * ww - bw * 0.5f
                drawRoundRect(
                    Brush.verticalGradient(
                        if (pressed) listOf(Color(0xFF595959), Color(0xFF1F1F1F))
                        else listOf(Color(0xFF474747), Color(0xFF0F0F0F)),
                        startY = 0f, endY = bh,
                    ),
                    Offset(bx, 0f), androidx.compose.ui.geometry.Size(bw, bh), CornerRadius(3.dp.toPx()),
                )
                if (pressed) {
                    val ph = bh * 0.25f
                    drawRoundRect(
                        VC.accent.copy(alpha = 0.55f),
                        Offset(bx, bh - ph), androidx.compose.ui.geometry.Size(bw, ph), CornerRadius(2.dp.toPx()),
                    )
                }
            }
        }
    }
}
