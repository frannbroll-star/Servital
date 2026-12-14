package com.vitalsynth

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.graphics.Typeface
import android.view.WindowManager
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import org.json.JSONArray
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.io.PrintStream
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin

/* ═════════════════════════════════════════════════════════════════════
 *  Motor de sonido visto desde la UI (contrato de valores: ver VoiceCards.kt).
 * ═════════════════════════════════════════════════════════════════════ */
interface SynthEngine {
    fun setParam(name: String, value: Float) {}
    fun getParam(name: String): Float = 0f
    fun noteOn(note: Int, velocity: Float) {}
    fun noteOff(note: Int) {}
    fun allNotesOff() {}
    /** 0..1, centro 0.5 */
    fun pitchBend(value: Float) {}
    /** 0..1 */
    fun modWheel(value: Float) {}
    fun resetToInit() {}
    /** Códigos iOS: 1 TRI · 2 SQ · 3 SIN · 4 SAW */
    fun setLfoShape(index: Int, shape: Int) {}
    fun setLfoTarget(index: Int, target: Int) {}
    /**
     * Destino real (ya resuelto según el modelo del filtro: cutoff o formant_x) de la ruta rápida que controla el knob AMT
     * del LFO [index] (0-based); null si no hay ninguna conectada desde los chips.
     */
    fun lfoQuickDestination(index: Int): String? = null
    /** amount == 0 desconecta la modulación. */
    fun setModulation(source: String, destination: String, amount: Float) {}
    /** Asignación rápida desde el botón LINK (amount inicial 0.5). */
    fun connectModulation(source: String, destination: String) = setModulation(source, destination, 0.5f)
    fun loadWavetable(oscillator: Int, uri: Uri) {}
    /** Miniatura procedural de un ciclo (shape: 0 SAW · 1 SIN · 2 TRI · 3 SQ). */
    fun getWavetableThumbnail(oscIndex: Int, shape: Int = 0): FloatArray = proceduralWavetable(shape)
    /** true si la grabación .wav arrancó. */
    fun startRecording(): Boolean = false
    fun stopRecording() {}

    // ── Presets: acceso al estado CRUDO del motor (sin las conversiones de la UI) ──
    /** Nombres de todos los controles del motor. */
    fun parameterNames(): List<String> = emptyList()
    fun getRawParam(name: String): Float = 0f
    fun setRawParam(name: String, value: Float) {}
    /** Forma del LFO [index] (0-based) como JSON. */
    fun lfoStateJson(index: Int): String? = null
    fun applyLfoStateJson(index: Int, json: String): Boolean = false
    /** Reconecta una modulación con todos sus atributos (amount crudo del motor, power ±1). */
    fun restoreModulation(
        source: String, destination: String, amount: Float,
        bipolar: Boolean, stereo: Boolean, bypass: Boolean, power: Float,
    ) {}
    /** .vital real: carga LFOs y modulaciones del JSON completo del preset. */
    fun loadPresetModulationsAndLfos(json: String): Boolean = false
}

fun proceduralWavetable(shape: Int, points: Int = 256): FloatArray = FloatArray(points) { i ->
    val phase = i / points.toFloat()
    when (shape) {
        0 -> phase * 2f - 1f
        1 -> sin(phase * 2f * PI.toFloat())
        2 -> if (phase < 0.5f) phase * 4f - 1f else 3f - phase * 4f
        else -> if (phase < 0.5f) 1f else -1f
    }
}

object NoopSynthEngine : SynthEngine

/** Cantidad de LFOs de Vital (vital::kNumLfos). */
private const val LFO_ROUTE_COUNT = 8

/** Máximo crudo del parámetro "volume" de Vital. */
private const val VOLUME_MAX = 7399.4404f

/** Destinos de los chips de objetivo del LFO (mismo orden que lfoTargetNames en VoiceCards.kt). */
internal val lfoTargetDestinations = listOf(
    "filter_1_cutoff", "filter_2_cutoff",
    "osc_1_level", "osc_2_level", "osc_3_level",
    "osc_1_wave_frame", "osc_2_wave_frame", "osc_3_wave_frame",
    "volume", "reverb_dry_wet", "delay_dry_wet",
)

/** Monto en pantalla (0…1) con el que un chip de objetivo conecta la ruta rápida del LFO. */
internal const val LFO_QUICK_AMOUNT = 0.35f

/** filter_N_model = 5 es Formant en Vital (filter_map.MODEL_FORMANT): ahí el cutoff no suena y el recorrido va a formant_x. */
internal const val FILTER_MODEL_FORMANT = 5

private val lfoCutoffDestRegex = Regex("filter_([12])_cutoff")
private val lfoFormantXDestRegex = Regex("filter_([12])_formant_x")

/**
 * Destino real de un chip de [lfoTargetDestinations]: F1 CUT / F2 CUT pasan a filter_N_formant_x cuando el filtro N está en
 * Formant ([filterModel] devuelve el modelo del filtro 1 o 2); el resto de los destinos no cambia.
 */
internal fun lfoRouteDestination(base: String, filterModel: (Int) -> Int): String {
    val filter = lfoCutoffDestRegex.matchEntire(base)?.groupValues?.get(1)?.toInt() ?: return base
    return if (filterModel(filter) == FILTER_MODEL_FORMANT) "filter_${filter}_formant_x" else base
}

object SynthHost {
    @Volatile
    var engine: SynthEngine = NoopSynthEngine
}

// ───────────────────────── Adaptador → VitalEngineWrapper ─────────────────────────

class WrapperSynthEngine(
    context: Context,
    private val wrapper: VitalEngineWrapper,
) : SynthEngine {

    private val appContext = context.applicationContext
    private var recordingUri: Uri? = null

    /**
     * Destino activo (el de lfoTargetDestinations, sin resolver el modelo del filtro) y monto de la ruta rápida de cada LFO
     * (chips de objetivo + knob AMT). Se resuelve con [lfoDestination] cada vez, así AMT sigue a F1/F2 CUT si el filtro
     * cambia entre cutoff y Formant.
     */
    private val lfoTargetDest = arrayOfNulls<String>(LFO_ROUTE_COUNT)
    private val lfoAmount = FloatArray(LFO_ROUTE_COUNT) { if (it == 0) 0.3f else 0f }
    private val lfoAmountRegex = Regex("lfo_([1-8])_amount")

    override fun setParam(name: String, value: Float) {
        // lfo_N_amount no es un parámetro de Vital: es el monto de la ruta LFO N → objetivo elegido.
        val amountMatch = lfoAmountRegex.matchEntire(name)
        if (amountMatch != null) {
            setLfoAmount(amountMatch.groupValues[1].toInt() - 1, value)
            return
        }
        // osc_N_waveform no existe en Vital: 0 SAW · 1 SIN · 2 TRI · 3 SQ se generan en Kotlin (mismo orden que
        // waveNames de VoiceCards) y 4 es la tabla "Basic Shapes" (EmbeddedWt.fallbackWaveform).
        if (name == "osc_1_waveform" || name == "osc_2_waveform" || name == "osc_3_waveform") {
            val oscIndex = name.removePrefix("osc_").substringBefore('_').toInt() - 1
            val shape = value.roundToInt()
            if (shape in 0..3) {
                wrapper.loadBasicShape(oscIndex, shape)
            } else if (shape == 4) {
                Thread { wrapper.loadWavetable(oscIndex, "Basic Shapes") }.start()
            }
            return
        }
        // "volume" en Vital es crudo 0…7399.44 con escala cuadrática (default 0.8601² × máx).
        val raw = if (name == "volume") value.coerceIn(0f, 1f).let { it * it * VOLUME_MAX } else value
        wrapper.setParameter(name, raw)
    }
    override fun getParam(name: String): Float {
        // Lectura pura y tolerante: nombres desconocidos o valores no finitos devuelven 0 (nunca lanzan).
        val raw = try { wrapper.getParameter(name) } catch (_: Throwable) { 0f }
        if (!raw.isFinite()) return 0f
        return if (name == "volume") kotlin.math.sqrt(raw.coerceAtLeast(0f) / VOLUME_MAX) else raw
    }

    override fun parameterNames(): List<String> = wrapper.parameterNames()

    override fun getRawParam(name: String): Float {
        val raw = try { wrapper.getParameter(name) } catch (_: Throwable) { 0f }
        return if (raw.isFinite()) raw else 0f
    }

    override fun setRawParam(name: String, value: Float) {
        if (value.isFinite()) wrapper.setParameter(name, value)
    }

    override fun lfoStateJson(index: Int): String? = wrapper.lfoStateJson(index)
    override fun applyLfoStateJson(index: Int, json: String): Boolean = wrapper.applyLfoStateJson(index, json)
    override fun loadPresetModulationsAndLfos(json: String): Boolean = wrapper.loadPresetModulationsAndLfos(json)

    override fun restoreModulation(
        source: String, destination: String, amount: Float,
        bipolar: Boolean, stereo: Boolean, bypass: Boolean, power: Float,
    ) {
        if (!wrapper.connectModulation(source, destination, amount)) return
        wrapper.setModulationAmount(source, destination, amount)
        wrapper.setModulationBipolar(bipolar, source, destination)
        wrapper.setModulationStereo(stereo, source, destination)
        wrapper.setModulationBypass(bypass, source, destination)
        // env -> osc_N_distortion_amount: listModulationsJSON informa power 0 cuando la curva (-2.0 en FM) es la automática del motor.
        // Fijar 0 a mano la marcaría como explícita y se perdería la curva de Serum al recargar el preset.
        val autoCurve = power == 0f && source.startsWith("env_") && destination.endsWith("_distortion_amount")
        if (!autoCurve) wrapper.setModulationPower(power, source, destination)
    }

    override fun noteOn(note: Int, velocity: Float) = wrapper.noteOn(note, velocity)
    override fun noteOff(note: Int) = wrapper.noteOff(note)
    override fun allNotesOff() = wrapper.allNotesOff()
    /** La UI manda 0..1 (centro 0.5); Vital espera -1…1 (centro 0). */
    override fun pitchBend(value: Float) = wrapper.setPitchWheel(value.coerceIn(0f, 1f) * 2f - 1f)
    override fun modWheel(value: Float) = wrapper.setModWheel(value)

    override fun setModulation(source: String, destination: String, amount: Float) {
        if (amount == 0f) {
            wrapper.disconnectModulation(source, destination)
        } else {
            wrapper.connectModulation(source, destination, amount)
            wrapper.setModulationAmount(source, destination, amount)
        }
    }

    override fun resetToInit() {
        // Olvidar las rutas rápidas de LFO: si no, mover AMT tras INIT reconecta la ruta vieja.
        for (index in 0 until LFO_ROUTE_COUNT) {
            lfoTargetDest[index]?.let { routeLfo("lfo_${index + 1}", lfoDestination(it), 0f) }
            lfoTargetDest[index] = null
            lfoAmount[index] = if (index == 0) 0.3f else 0f
        }
        wrapper.loadFactoryPreset(0)
    }

    /** Códigos de forma = initLfoShape del JNI: 1 TRI · 2 SQ · 3 SIN · 4 SAW (índice de LFO 0-based). */
    override fun setLfoShape(index: Int, shape: Int) {
        wrapper.initLfoShape(index, shape)
    }

    /** Modelo (filter_N_model) del filtro [filter] leído del motor; 0 si no se puede leer. */
    private fun filterModel(filter: Int): Int = try {
        wrapper.getParameter("filter_${filter}_model").roundToInt()
    } catch (_: Throwable) {
        0
    }

    /** Destino real de [base] según el modelo actual de los filtros (cutoff ↔ formant_x). */
    private fun lfoDestination(base: String): String = lfoRouteDestination(base) { filterModel(it) }

    override fun lfoQuickDestination(index: Int): String? =
        lfoTargetDest.getOrNull(index)?.let { lfoDestination(it) }

    /**
     * Conecta (o con [ui] = 0 desconecta) la ruta rápida [source] → [destination] con el monto en escala UI (-1…1).
     * Al motor llega engineModAmount (la escala de filter_map.modulation_routes), la misma que usan los anillos de los
     * knobs: uiModAmount() de lo que lee el motor devuelve exactamente [ui]. En formant_x se mueve también formant_y
     * (VoiceCards.sendModulation): mismo paso, con signo negativo en Formant-II (filter_N_style = 1).
     */
    private fun routeLfo(source: String, destination: String, ui: Float) {
        val engineAmount = engineModAmount(ui, destination)
        setModulation(source, destination, engineAmount)
        val filter = lfoFormantXDestRegex.matchEntire(destination)?.groupValues?.get(1)?.toInt() ?: return
        val style = try { wrapper.getParameter("filter_${filter}_style").roundToInt() } catch (_: Throwable) { 0 }
        setModulation(source, "filter_${filter}_formant_y", if (style == 1) -engineAmount else engineAmount)
    }

    /**
     * Toggle de la ruta rápida lfo_(index+1) → destino del chip: si ya está conectada la quita, si no la crea con
     * [LFO_QUICK_AMOUNT]. F1 CUT / F2 CUT van a formant_x (y formant_y) cuando ese filtro está en Formant.
     * Las demás modulaciones de ese LFO no se tocan. AMT controla la última ruta creada desde los chips.
     */
    override fun setLfoTarget(index: Int, target: Int) {
        if (index !in 0 until LFO_ROUTE_COUNT) return
        val base = lfoTargetDestinations.getOrNull(target) ?: return
        val dest = lfoDestination(base)
        val source = "lfo_${index + 1}"
        if (getModulation(source, dest) != 0f) {
            routeLfo(source, dest, 0f)
            if (lfoTargetDest[index] == base) lfoTargetDest[index] = null
        } else {
            routeLfo(source, dest, LFO_QUICK_AMOUNT)
            lfoTargetDest[index] = base
        }
    }

    /** Monto crudo de la modulación en el motor (0 si no está conectada). */
    private fun getModulation(source: String, destination: String): Float = try {
        val mods = JSONArray(wrapper.listModulationsJSON())
        (0 until mods.length())
            .mapNotNull { mods.optJSONObject(it) }
            .firstOrNull { it.optString("source") == source && it.optString("destination") == destination }
            ?.optDouble("amount", 0.0)?.toFloat() ?: 0f
    } catch (_: Throwable) {
        0f
    }

    private fun setLfoAmount(index: Int, amount: Float) {
        if (index !in 0 until LFO_ROUTE_COUNT) return
        val clamped = amount.coerceIn(0f, 1f)
        lfoAmount[index] = clamped
        val base = lfoTargetDest[index] ?: return
        routeLfo("lfo_${index + 1}", lfoDestination(base), clamped)
    }

    override fun getWavetableThumbnail(oscIndex: Int, shape: Int): FloatArray = proceduralWavetable(shape)

    /** Copia el archivo elegido a filesDir/Wavetables y lo carga por nombre. */
    override fun loadWavetable(oscillator: Int, uri: Uri) {
        Thread {
            try {
                val raw = displayName(uri) ?: "imported_${System.currentTimeMillis()}.vitaltable"
                val name = raw.substringAfterLast('/').substringAfterLast('\\')
                val dir = File(appContext.filesDir, "Wavetables").apply { mkdirs() }
                val out = File(dir, name)
                appContext.contentResolver.openInputStream(uri)?.use { input ->
                    out.outputStream().use { output -> input.copyTo(output) }
                }
                wrapper.loadWavetable(oscillator, name)
            } catch (e: Throwable) {
                e.printStackTrace()
            }
        }.start()
    }

    private fun displayName(uri: Uri): String? =
        appContext.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }

    // ── Grabación .WAV → Descargas ──

    @SuppressLint("InlinedApi", "NewApi")
    override fun startRecording(): Boolean {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val fileName = "VitalSynth_$stamp.wav"
        var uri: Uri? = null
        var pfd: ParcelFileDescriptor? = null
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                    put(MediaStore.Downloads.MIME_TYPE, "audio/wav")
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                uri = appContext.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                if (uri != null) pfd = appContext.contentResolver.openFileDescriptor(uri, "w")
            } else {
                val dir = appContext.getExternalFilesDir(Environment.DIRECTORY_MUSIC) ?: appContext.filesDir
                pfd = ParcelFileDescriptor.open(
                    File(dir, fileName),
                    ParcelFileDescriptor.MODE_READ_WRITE or
                        ParcelFileDescriptor.MODE_CREATE or
                        ParcelFileDescriptor.MODE_TRUNCATE,
                )
            }
            if (pfd != null && wrapper.startRecording(pfd)) {
                recordingUri = uri
                return true
            }
        } catch (e: Throwable) {
            e.printStackTrace()
        }
        try { pfd?.close() } catch (_: Throwable) {}
        if (uri != null) try { appContext.contentResolver.delete(uri, null, null) } catch (_: Throwable) {}
        return false
    }

    @SuppressLint("InlinedApi", "NewApi")
    override fun stopRecording() {
        wrapper.stopRecording()
        val uri = recordingUri ?: return
        recordingUri = null
        try {
            appContext.contentResolver.update(
                uri,
                ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) },
                null, null,
            )
        } catch (e: Throwable) {
            e.printStackTrace()
        }
    }
}

// ───────────────────────── Diagnóstico de crashes ─────────────────────────

private val mainHandler = Handler(Looper.getMainLooper())

object CrashLog {
    /** Stack trace(s) acumulados; si no es null, se muestra en pantalla en rojo. */
    var text by mutableStateOf<String?>(null)

    /** true cuando CrashScreen (Compose) ya está dibujada. */
    @Volatile var shown = false

    /** La Activity lo asigna: pantalla de emergencia con Views, por si Compose murió. */
    @Volatile var fallback: ((String) -> Unit)? = null

    fun report(source: String, t: Throwable) {
        val sw = StringWriter()
        t.printStackTrace(PrintWriter(sw))
        add(source, sw.toString())
    }

    @Synchronized
    fun add(source: String, body: String) {
        val entry = "[$source]\n$body"
        val cur = text
        val merged = if (cur == null) entry else cur + "\n\n" + entry
        text = if (merged.length > 30000) merged.substring(0, 30000) + "\n…(recortado)" else merged
        shown = false
        // Si en ~0.8 s Compose no logró dibujar el error, usar la pantalla de emergencia.
        mainHandler.postDelayed({
            val t = text
            if (!shown && t != null) fallback?.invoke(t)
        }, 800)
    }
}

/** Copia a CrashLog todo lo que se imprima por System.err con un stack trace (p. ej. e.printStackTrace()). */
private class ErrTee(private val orig: PrintStream) : OutputStream() {
    private val buf = ByteArrayOutputStream()
    private val flushTask = Runnable {
        val s = synchronized(buf) { val r = buf.toString("UTF-8"); buf.reset(); r }
        if (s.contains("\tat ")) CrashLog.add("System.err", s.trim())
    }

    override fun write(b: Int) {
        orig.write(b)
        synchronized(buf) { buf.write(b) }
        kick()
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        orig.write(b, off, len)
        synchronized(buf) { if (buf.size() > 50000) buf.reset(); buf.write(b, off, len) }
        kick()
    }

    override fun flush() = orig.flush()

    private fun kick() {
        mainHandler.removeCallbacks(flushTask)
        mainHandler.postDelayed(flushTask, 300)
    }
}

@Volatile private var catchersInstalled = false

private fun installCrashCatchers() {
    if (catchersInstalled) return
    catchersInstalled = true

    // Cualquier excepción no capturada en cualquier hilo → pantalla, sin cerrar la app.
    Thread.setDefaultUncaughtExceptionHandler { t, e ->
        CrashLog.report("hilo '${t.name}'", e)
    }

    // Excepciones en el hilo principal: mantener vivo el Looper en lugar de morir.
    mainHandler.post {
        while (true) {
            try {
                Looper.loop()
            } catch (e: Throwable) {
                CrashLog.report("hilo principal", e)
            }
        }
    }

    // e.printStackTrace() de hilos que atrapan sus propias excepciones (p. ej. VitalEngineWrapper.start).
    try {
        System.setErr(PrintStream(ErrTee(System.err), true))
    } catch (_: Throwable) {}
}

@Composable
private fun CrashScreen() {
    SideEffect { CrashLog.shown = true }
    val msg = CrashLog.text ?: ""
    Column(
        Modifier
            .fillMaxSize()
            .background(Color(0xFF202326))
            .windowInsetsPadding(WindowInsets.displayCutout)
            .padding(12.dp)
    ) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BasicText(
                "ERROR — mantené apretado para copiar",
                style = TextStyle(color = Color(0xFFFF4B4B), fontSize = 12.sp, fontWeight = FontWeight.Bold),
            )
            BasicText(
                "CERRAR AVISO",
                modifier = Modifier
                    .clip(RoundedCornerShape(4.dp))
                    .background(Color(0xFF34373A))
                    .clickable { CrashLog.text = null }
                    .padding(horizontal = 8.dp, vertical = 5.dp),
                style = TextStyle(color = Color.White, fontSize = 10.sp, fontWeight = FontWeight.Bold),
            )
        }
        Box(Modifier.height(8.dp))
        SelectionContainer(Modifier.weight(1f).fillMaxWidth()) {
            Column(
                Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
            ) {
                BasicText(
                    msg,
                    style = TextStyle(color = Color(0xFFFF4B4B), fontSize = 11.sp, fontFamily = FontFamily.Monospace),
                )
            }
        }
    }
}

// ───────────────────────── Activity ─────────────────────────

class MainActivity : ComponentActivity() {

    private val wrapper = VitalEngineWrapper()
    private lateinit var engine: WrapperSynthEngine
    private lateinit var synth: SynthState
    private var pendingOsc = -1

    private val pickWavetable =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null && pendingOsc >= 0) synth.engine.loadWavetable(pendingOsc, uri)
            pendingOsc = -1
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CrashLog.fallback = { showCrashFallback(it) }
        installCrashCatchers()
        try {
            volumeControlStream = AudioManager.STREAM_MUSIC
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            if (Build.VERSION.SDK_INT >= 28) {
                window.attributes = window.attributes.apply {
                    layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }
            WindowCompat.setDecorFitsSystemWindows(window, false)
            hideSystemBars()

            engine = WrapperSynthEngine(this, wrapper)
            SynthHost.engine = engine
            synth = SynthState(engine)
            synth.requestWavetable = { osc ->
                pendingOsc = osc
                pickWavetable.launch(arrayOf("*/*"))
            }

            wrapper.start(this)   // ya crea su propio hilo de 8 MB; no se crea otro aquí

            setContent {
                if (CrashLog.text != null) CrashScreen() else VitalApp(synth, wrapper)
            }
        } catch (e: Throwable) {
            CrashLog.report("onCreate", e)
            try { setContent { CrashScreen() } } catch (_: Throwable) {}
        }
    }

    /** Pantalla de emergencia (Views, sin Compose) con el mismo texto rojo desplazable. */
    private fun showCrashFallback(text: String) {
        runOnUiThread {
            try {
                CrashLog.shown = true
                val tv = TextView(this).apply {
                    this.text = text
                    setTextColor(0xFFFF4B4B.toInt())
                    textSize = 11f
                    typeface = Typeface.MONOSPACE
                    setTextIsSelectable(true)
                    setPadding(32, 32, 32, 32)
                }
                setContentView(ScrollView(this).apply {
                    setBackgroundColor(0xFF202326.toInt())
                    addView(tv)
                })
            } catch (_: Throwable) {}
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    override fun onPause() {
        if (::synth.isInitialized) {
            ArpHost.allNotesOff()
            if (synth.recording) synth.toggleRecording()
        }
        super.onPause()
    }

    override fun onDestroy() {
        ArpHost.stop()
        wrapper.stop()
        super.onDestroy()
    }

    /** Renderiza C2 (MIDI 36) usando el grabador WAV nativo de Oboe y comparte el resultado. */
    fun renderAndShareC2() {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val wav = File(cacheDir, "VitalSynth_C2_$stamp.wav")
        val pfd = try {
            ParcelFileDescriptor.open(
                wav,
                ParcelFileDescriptor.MODE_CREATE or
                    ParcelFileDescriptor.MODE_TRUNCATE or
                    ParcelFileDescriptor.MODE_WRITE_ONLY,
            )
        } catch (e: Throwable) {
            Toast.makeText(this, "No se pudo crear el WAV: ${e.message}", Toast.LENGTH_LONG).show()
            return
        }

        if (!wrapper.startRecording(pfd)) {
            try { pfd.close() } catch (_: Throwable) {}
            Toast.makeText(this, "El motor de audio todavía no está listo", Toast.LENGTH_LONG).show()
            return
        }

        wrapper.allNotesOff()
        wrapper.noteOn(36, 0.9f)
        // 1,5 s de nota + 350 ms de cola para capturar el release del preset.
        mainHandler.postDelayed({
            try { wrapper.noteOff(36) } catch (_: Throwable) {}
            mainHandler.postDelayed({
                try {
                    wrapper.stopRecording()
                    if (!wav.exists() || wav.length() <= 44L) {
                        Toast.makeText(this, "No se pudo renderizar el WAV", Toast.LENGTH_LONG).show()
                        return@postDelayed
                    }

                    // MediaStore proporciona un content:// URI compartible sin requerir
                    // modificar AndroidManifest.xml ni declarar un FileProvider.
                    val values = ContentValues().apply {
                        put(MediaStore.Audio.Media.DISPLAY_NAME, wav.name)
                        put(MediaStore.Audio.Media.MIME_TYPE, "audio/wav")
                        if (Build.VERSION.SDK_INT >= 29) {
                            put(MediaStore.Audio.Media.RELATIVE_PATH, Environment.DIRECTORY_MUSIC)
                            put(MediaStore.Audio.Media.IS_PENDING, 1)
                        }
                    }
                    val shareUri = contentResolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values)
                    if (shareUri == null) {
                        Toast.makeText(this, "No se pudo preparar el archivo para compartir", Toast.LENGTH_LONG).show()
                        return@postDelayed
                    }
                    val copied = contentResolver.openOutputStream(shareUri, "w")?.use { output ->
                        wav.inputStream().use { input -> input.copyTo(output) }
                        true
                    } ?: false
                    if (!copied) {
                        contentResolver.delete(shareUri, null, null)
                        Toast.makeText(this, "No se pudo copiar el WAV", Toast.LENGTH_LONG).show()
                        return@postDelayed
                    }
                    if (Build.VERSION.SDK_INT >= 29) {
                        contentResolver.update(
                            shareUri,
                            ContentValues().apply { put(MediaStore.Audio.Media.IS_PENDING, 0) },
                            null, null,
                        )
                    }
                    val send = Intent(Intent.ACTION_SEND).apply {
                        type = "audio/wav"
                        putExtra(Intent.EXTRA_STREAM, shareUri)
                        clipData = android.content.ClipData.newUri(contentResolver, wav.name, shareUri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    startActivity(Intent.createChooser(send, "Compartir WAV C2"))
                } catch (e: Throwable) {
                    Toast.makeText(this, "Error al compartir WAV: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }, 350L)
        }, 1500L)
    }

    private fun hideSystemBars() {
        val c = WindowCompat.getInsetsController(window, window.decorView)
        c.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        c.hide(WindowInsetsCompat.Type.systemBars())
    }
}

// ───────────────────────── Pantalla principal (VitalAUView) ─────────────────────────

private val tabTitles = listOf("VOICE", "EFFECTS", "MATRIX", "ADVANCED", "WARP / NOISE", "ARP")

@Composable
fun VitalApp(synth: SynthState, wrapper: VitalEngineWrapper) {
    val activity = LocalContext.current as? MainActivity
    CompositionLocalProvider(LocalSynth provides synth) {
        var tab by remember { mutableIntStateOf(0) }
        var showPresetBrowser by remember { mutableStateOf(false) }
        var kbHeight by remember { mutableFloatStateOf(56f) }
        val kbH = kbHeight.coerceIn(40f, 110f)

        LaunchedEffect(synth.keysOn) {
            if (!synth.keysOn) ArpHost.allNotesOff()
        }

        Box(
            Modifier
                .fillMaxSize()
                .background(VC.background)
                .windowInsetsPadding(WindowInsets.displayCutout)
        ) {
            Column(Modifier.fillMaxSize()) {
                HeaderBar(
                    selectedTab = tab,
                    onTab = { tab = it },
                    onPresetClick = { showPresetBrowser = true },
                    onExportC2 = { activity?.renderAndShareC2() },
                )
                BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                    MainBody(tab, maxWidth, wrapper)
                }
                if (synth.keysOn) {
                    KeyboardHandle { dy -> kbHeight = (kbHeight - dy).coerceIn(40f, 110f) }
                    VitalKeyboard(
                        Modifier.fillMaxWidth().height(kbH.dp),
                        onNoteOn = { n, v -> ArpHost.noteOn(n, v) },
                        onNoteOff = { n -> ArpHost.noteOff(n) },
                        onAllNotesOff = { ArpHost.allNotesOff() },
                    )
                }
            }

            val armed = synth.armedSource
            if (armed != null) {
                Row(
                    Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = 50.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .background(VC.modRing)
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Txt("ASSIGN ${armed.uppercase().replace('_', ' ')}  ·  TAP A KNOB", 9f, Color.Black, FontWeight.Black)
                    Txt(
                        "CANCEL", 9f, Color.Black, FontWeight.Black,
                        modifier = Modifier
                            .clip(RoundedCornerShape(3.dp))
                            .background(Color.Black.copy(alpha = 0.15f))
                            .tap { synth.cancelArm() }
                            .padding(horizontal = 6.dp, vertical = 3.dp),
                    )
                }
            }
        }
        if (showPresetBrowser) {
            PresetBrowserDialog(onDismiss = { showPresetBrowser = false })
        }
    }
}

// ───────────────────────── Header (44dp) ─────────────────────────

@Composable
private fun HeaderButton(
    text: String,
    selected: Boolean = false,
    selectedColor: Color = VC.accent,
    onClick: () -> Unit,
) {
    Txt(
        text, 9f,
        if (selected) Color.Black else VC.labelText,
        letterSpacing = 0.8f,
        modifier = Modifier
            .clip(RoundedCornerShape(4.dp))
            .background(if (selected) selectedColor else VC.body)
            .tap(onClick)
            .padding(horizontal = 8.dp, vertical = 5.dp),
    )
}

@Composable
private fun HeaderBar(
    selectedTab: Int,
    onTab: (Int) -> Unit,
    onPresetClick: () -> Unit,
    onExportC2: () -> Unit,
) {
    val s = LocalSynth.current
    Column {
        Row(
            Modifier.fillMaxWidth().height(44.dp).background(VC.headerBg),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // Logo
            Row(Modifier.padding(start = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Box(Modifier.size(3.dp, 18.dp).background(VC.accent))
                Column {
                    Txt("SERVITAL", 16f, Color.White, FontWeight.Black)
                    Txt("Android · Derbin Hamler", 7f, VC.labelText, FontWeight.Medium)
                }
            }

            // Tabs
            Row(
                Modifier.weight(1f).padding(start = 12.dp).horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                tabTitles.forEachIndexed { i, title ->
                    val sel = selectedTab == i
                    Box(Modifier.tap { onTab(i) }.padding(horizontal = 8.dp, vertical = 6.dp)) {
                        Txt(
                            title, 10f,
                            if (sel) VC.accent else VC.labelText,
                            if (sel) FontWeight.Bold else FontWeight.Medium,
                            letterSpacing = 0.8f,
                        )
                        Box(
                            Modifier
                                .align(Alignment.BottomCenter)
                                .fillMaxWidth()
                                .height(2.dp)
                                .background(if (sel) VC.accent else Color.Transparent)
                        )
                    }
                }
            }

            // Patch + INIT
            Txt(
                s.patchName, 12f, Color.White, FontWeight.SemiBold,
                modifier = Modifier
                    .clip(RoundedCornerShape(3.dp))
                    .tap(onPresetClick)
                    .padding(horizontal = 8.dp, vertical = 5.dp),
            )
            HeaderButton("INIT") { s.resetToInit() }
            HeaderButton("WAV C2", onClick = onExportC2)
            Box(Modifier.width(4.dp))

            // KEYS ON/OFF
            HeaderButton(if (s.keysOn) "KEYS ON" else "KEYS OFF", selected = s.keysOn) { s.keysOn = !s.keysOn }
            Box(Modifier.width(4.dp))

            // REC .WAV
            val rec = s.recording
            Row(
                Modifier
                    .clip(RoundedCornerShape(4.dp))
                    .background(if (rec) VC.rec else VC.body)
                    .tap { s.toggleRecording() }
                    .padding(horizontal = 8.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Box(Modifier.size(7.dp).clip(CircleShape).background(if (rec) Color.White else VC.rec))
                Txt("REC .WAV", 9f, if (rec) Color.White else VC.labelText, letterSpacing = 0.8f)
            }

            // VOL
            Row(
                Modifier.padding(start = 6.dp, end = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Txt("VOL", 8f, VC.labelText, FontWeight.Normal)
                VitalKnob(
                    "", s.f("volume", 0.8601f), { s.setF("volume", it) },
                    size = 28.dp, color = VC.modTeal, modDestination = "volume",
                )
            }
        }
        // Créditos
        Txt(
            "Matt Tytel · Vital / Vial (GPL-3.0) · Oboe & Jetpack Compose", 7f, VC.labelText, FontWeight.Medium,
            modifier = Modifier.fillMaxWidth().background(VC.headerBg).padding(horizontal = 10.dp, vertical = 2.dp),
        )
        Box(Modifier.fillMaxWidth().height(1.dp).background(VC.panelEdge))
    }
}

// ───────────────────────── 3 columnas ─────────────────────────

@Composable
private fun MainBody(tab: Int, maxWidth: Dp, wrapper: VitalEngineWrapper) {
    if (tab == 0) {
        val modWidth = (maxWidth * 0.437f).coerceIn(330.dp, 490.dp)
        Row(Modifier.fillMaxSize()) {
            MacrosColumn()
            Box(Modifier.width(1.dp).fillMaxHeight().background(VC.panelEdge))
            Box(Modifier.weight(1f).fillMaxHeight()) { VoiceTab() }
            Box(Modifier.width(modWidth).fillMaxHeight().verticalScroll(rememberScrollState()).padding(horizontal = 5.dp, vertical = 5.dp)) {
                ModulationSidePanel()
            }
        }
    } else {
        Box(Modifier.fillMaxSize().padding(5.dp)) {
            when (tab) {
                1 -> EffectsTabFull()
                2 -> MatrixTabFull()
                3 -> AdvancedTabFull()
                4 -> HyperpopNoiseTab()
                5 -> ArpTab()
                else -> VoiceTab()
            }
        }
    }
}

@Composable
private fun VoiceTab() {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val stacked = maxWidth < 560.dp
        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(5.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            OscillatorSection(1)
            OscillatorSection(2)
            OscillatorSection(3)
            SampleSection()
            if (stacked) {
                FilterSection(1)
                FilterSection(2)
            } else {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    FilterSection(1, Modifier.weight(1f))
                    FilterSection(2, Modifier.weight(1f))
                }
            }
        }
    }
}

// ───────────────────────── Asa del teclado ─────────────────────────

@Composable
private fun KeyboardHandle(onDragDp: (Float) -> Unit) {
    val density = LocalDensity.current.density
    val latest by rememberUpdatedState(onDragDp)
    Box(
        Modifier
            .fillMaxWidth()
            .height(10.dp)
            .background(VC.headerBg)
            .pointerInput(Unit) {
                detectVerticalDragGestures { change, dy ->
                    change.consume()
                    latest(dy / density)
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .size(28.dp, 3.dp)
                .clip(CircleShape)
                .background(VC.accentDim.copy(alpha = 0.28f))
        )
    }
}
