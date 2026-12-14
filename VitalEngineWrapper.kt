package com.vitalsynth

import android.content.Context
import android.os.ParcelFileDescriptor
import android.util.Base64
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Los métodos JNI de jni_bridge.cpp se llaman Java_com_vitalsynth_VitalEngineWrapper_<nombre>,
 * así que los `private external fun` llevan EXACTAMENTE esos nombres.
 *
 * Los públicos que comparten nombre y parámetros con un external (allNotesOff, setParameter,
 * getParameter, initLfoShape, connectModulation, disconnectModulation, listModulationsJSON,
 * stopRecording, setModulationBipolar/Stereo/Bypass/Power, modulationSourceNames/DestinationNames) reciben un parámetro `unused: Boolean = false` para evitar el choque de firmas.
 * Desde fuera de la clase se siguen llamando igual (p. ej. wrapper.setParameter(n, v)).
 * Dentro de la clase, la llamada sin `unused` resuelve al external.
 */
class VitalEngineWrapper {

    private companion object {
        const val TAG = "VitalEngine"
        const val LIB = "vital_jni"
        const val CH = 1
        const val WT_SIZE = 2048        // vital::WaveFrame::kWaveformSize
        const val WT_MAX_FRAMES = 256   // vital::kNumOscillatorWaveFrames
    }

    /** true recién DESPUÉS de terminar startAudio(). Ningún native se llama antes. */
    @Volatile
    private var isReady = false

    @Volatile
    private var started = false

    @Volatile
    private var created = false

    @Volatile
    private var appContext: Context? = null

    // ───────────────────────── Ciclo de vida ─────────────────────────

    fun start(context: Context) {
        if (started) return
        started = true
        val app = context.applicationContext
        appContext = app
        Thread(null, {
            try {
                System.loadLibrary(LIB)

                val wtDir = File(app.filesDir, "Wavetables").apply { mkdirs() }
                File(app.filesDir, "Presets").mkdirs()
                copyAssetsIfNeeded(app, "Wavetables", wtDir)

                if (startEngine()) {
                    isReady = true
                } else {
                    Log.e(TAG, "No se pudo iniciar el audio (48000 ni 44100)")
                }
            } catch (e: Throwable) {
                Log.e(TAG, "Fallo al arrancar el motor", e)
                e.printStackTrace()
            }
        }, "VitalAudioEngine", 8 * 1024 * 1024).start()
    }

    /** create(48000.0) + startAudio(); si falla, reintenta con 44100.0. */
    private fun startEngine(): Boolean {
        for (rate in doubleArrayOf(48000.0, 44100.0)) {
            try {
                create(rate)
                created = true
                if (startAudio()) return true
                Log.e(TAG, "startAudio() devolvió false con $rate Hz")
            } catch (e: Throwable) {
                Log.e(TAG, "create/startAudio falló con $rate Hz", e)
            }
            if (created) {
                created = false
                try {
                    destroy()
                } catch (e: Throwable) {
                    Log.e(TAG, "destroy() falló tras el intento con $rate Hz", e)
                }
            }
        }
        return false
    }

    fun stop() {
        isReady = false
        started = false
        if (created) {
            created = false
            try {
                stopAudio()
                destroy()
            } catch (e: Throwable) {
                Log.e(TAG, "Fallo al detener el motor", e)
            }
        }
    }

    private fun copyAssetsIfNeeded(context: Context, assetDir: String, destDir: File) {
        val files = context.assets.list(assetDir) ?: return
        for (name in files) {
            val outFile = File(destDir, name)
            if (!outFile.exists()) {
                context.assets.open("$assetDir/$name").use { input ->
                    outFile.outputStream().use { output -> input.copyTo(output) }
                }
            }
        }
    }

    // ───────────────────────── API pública (la que usa MainActivity) ─────────────────────────

    fun noteOn(note: Int, velocity: Float = 0.85f) {
        if (isReady) noteOn(note, velocity, CH)
    }

    fun noteOff(note: Int) {
        if (isReady) noteOff(note, 0f, CH)
    }

    fun allNotesOff(unused: Boolean = false) {
        if (isReady) allNotesOff()
    }

    fun setPitchWheel(value: Float) {
        if (isReady) setPitchWheel(value, CH)
    }

    fun setModWheel(value: Float) {
        if (isReady) setModWheel(value, CH)
    }

    fun setParameter(name: String, value: Float, unused: Boolean = false) {
        if (isReady) setParameter(name, value)
    }

    fun getParameter(name: String, unused: Boolean = false): Float =
        if (isReady) getParameter(name) else 0f

    /**
     * factor: 1, 2, 4 u 8. jni_bridge.cpp NO exporta setOversampling; lo que existe es el
     * parámetro "oversampling" (índice 0..3 = 1x, 2x, 4x, 8x), cuyo setParameter ya dispara
     * checkOversampling() en C++. Por eso se pasa por ahí y no por un external nuevo.
     */
    fun setOversampling(factor: Int, unused: Boolean = false) {
        if (!isReady) return
        val index = when (factor) {
            1 -> 0
            2 -> 1
            4 -> 2
            8 -> 3
            else -> {
                Log.w(TAG, "setOversampling: factor $factor no válido (usar 1, 2, 4 u 8)")
                return
            }
        }
        setParameter("oversampling", index.toFloat())
    }

    /**
     * Lee <name>[.vitaltable] de filesDir/Wavetables o assets/Wavetables y lo carga en el oscilador.
     * loadWavetableFromJSON (JNI) solo entiende componentes "audio_file"; las tablas normales de Vital
     * (keyframes con "wave_data") se parsean acá y se empujan con loadWavetableFromSamples.
     */
    fun loadWavetable(oscIndex: Int, name: String): Boolean {
        if (!isReady) return false
        return try {
            val bytes = readWavetableBytes(name) ?: return false
            if (loadWavetableFromJSON(bytes, oscIndex)) return true
            val flat = parseKeyframeTable(bytes) ?: return false
            loadWavetableFromSamples(flat, 44100, oscIndex)
        } catch (e: Throwable) {
            Log.e(TAG, "loadWavetable($oscIndex, $name) falló", e)
            false
        }
    }

    /** Forma base de un ciclo: 0 SAW · 1 SIN · 2 TRI · 3 SQ (mismo orden que waveNames de VoiceCards). */
    fun loadBasicShape(oscIndex: Int, shape: Int): Boolean {
        if (!isReady || shape !in 0..3) return false
        val cycle = FloatArray(WT_SIZE) { i ->
            val p = i / WT_SIZE.toFloat()
            when (shape) {
                0 -> p * 2f - 1f
                1 -> kotlin.math.sin(p * 2f * Math.PI.toFloat())
                2 -> if (p < 0.5f) p * 4f - 1f else 3f - p * 4f
                else -> if (p < 0.5f) 1f else -1f
            }
        }
        return try {
            loadWavetableFromSamples(cycle, 44100, oscIndex)
        } catch (e: Throwable) {
            Log.e(TAG, "loadBasicShape($oscIndex, $shape) falló", e)
            false
        }
    }

    fun loadFactoryPreset(index: Int): Boolean {
        if (!isReady) return false
        resetToInit()
        return true
    }

    fun initLfoShape(lfo: Int, shape: Int, unused: Boolean = false): Boolean =
        if (isReady) initLfoShape(lfo, shape) else false

    // ── Presets: lectura/escritura del estado completo del motor ──

    /** Nombres de TODOS los controles del motor (parámetros crudos de Vital). */
    fun parameterNames(): List<String> =
        if (isReady) try { allParameterNames().toList() } catch (e: Throwable) { emptyList() } else emptyList()

    /** Estado JSON de la forma del LFO [index] (0-based), o null. */
    fun lfoStateJson(index: Int): String? =
        if (isReady) try { getLfoStateJSON(index)?.toString(Charsets.UTF_8) } catch (e: Throwable) { null } else null

    fun applyLfoStateJson(index: Int, json: String): Boolean =
        if (isReady) try { setLfoStateJSON(index, json.toByteArray(Charsets.UTF_8)) } catch (e: Throwable) { false } else false

    /** Para un .vital real: carga "lfos" y "modulations" (con amount/bipolar/stereo/bypass/power por slot). */
    fun loadPresetModulationsAndLfos(json: String): Boolean =
        if (isReady) try { loadModulationsAndLFOsFromPresetJSON(json.toByteArray(Charsets.UTF_8)) } catch (e: Throwable) { false } else false

    fun connectModulation(source: String, dest: String, amount: Float, unused: Boolean = false): Boolean =
        if (isReady) connectModulation(source, dest, amount) else false

    fun setModulationAmount(source: String, dest: String, amount: Float) {
        if (isReady) setModulationAmount(amount, source, dest)
    }

    fun disconnectModulation(source: String, dest: String, unused: Boolean = false) {
        if (isReady) disconnectModulation(source, dest)
    }

    fun listModulationsJSON(unused: Boolean = false): String =
        if (isReady) listModulationsJSON() else "[]"

    /** ± de la fila de la matriz (ModulationConnection::setBipolar). MatrixAndAdvancedTabs.kt lo invoca por reflexión. */
    fun setModulationBipolar(bipolar: Boolean, source: String, dest: String, unused: Boolean = false) {
        if (isReady) setModulationBipolar(bipolar, source, dest)
    }

    /** ST (stereo) de la fila de la matriz. */
    fun setModulationStereo(stereo: Boolean, source: String, dest: String, unused: Boolean = false) {
        if (isReady) setModulationStereo(stereo, source, dest)
    }

    /** BYPASS de la fila: escribe modulation_<n>_bypass en el motor. */
    fun setModulationBypass(bypass: Boolean, source: String, dest: String, unused: Boolean = false) {
        if (isReady) setModulationBypass(bypass, source, dest)
    }

    /** Curva (MORPH) de la fila, -1…1 (el JNI la lleva a modulation_<n>_power = -10…10). */
    fun setModulationPower(power: Float, source: String, dest: String, unused: Boolean = false) {
        if (isReady) setModulationPower(power.coerceIn(-1f, 1f), source, dest)
    }

    /** Fuentes / destinos que el motor realmente acepta (para los selectores de la matriz). */
    fun modulationSourceNames(unused: Boolean = false): List<String> =
        if (isReady) try { modulationSourceNames().toList() } catch (e: Throwable) { emptyList() } else emptyList()

    fun modulationDestinationNames(unused: Boolean = false): List<String> =
        if (isReady) try { modulationDestinationNames().toList() } catch (e: Throwable) { emptyList() } else emptyList()

    // ── Editor de nodos del LFO (VoiceCards.kt · SerumLfoNodeEditor) ─────────────────────────────────────
    // Misma convención: público con `unused` + external privado con el nombre exacto de jni_bridge.cpp.

    /** Puntos del LFO: x0, y0, x1, y1, … (null si no hay). */
    fun getLfoPoints(lfo: Int, unused: Boolean = false): FloatArray? =
        if (isReady) getLfoPoints(lfo) else null

    /** Potencia (curva) del tramo que sale de cada punto, -20…20. */
    fun getLfoPowers(lfo: Int, unused: Boolean = false): FloatArray? =
        if (isReady) getLfoPowers(lfo) else null

    fun setLfoPoint(lfo: Int, index: Int, x: Float, y: Float, unused: Boolean = false): Boolean =
        isReady && setLfoPoint(lfo, index, x, y)

    fun addLfoPoint(lfo: Int, afterIndex: Int, x: Float, y: Float, unused: Boolean = false): Boolean =
        isReady && addLfoPoint(lfo, afterIndex, x, y)

    fun removeLfoPoint(lfo: Int, index: Int, unused: Boolean = false): Boolean =
        isReady && removeLfoPoint(lfo, index)

    fun setLfoPower(lfo: Int, index: Int, value: Float, unused: Boolean = false): Boolean =
        isReady && setLfoPower(lfo, index, value)

    fun flipLfoHorizontal(lfo: Int, unused: Boolean = false): Boolean =
        isReady && flipLfoHorizontal(lfo)

    fun flipLfoVertical(lfo: Int, unused: Boolean = false): Boolean =
        isReady && flipLfoVertical(lfo)

    fun startRecording(pfd: ParcelFileDescriptor): Boolean =
        if (isReady) startRecording(pfd.detachFd()) else false

    fun stopRecording(unused: Boolean = false): Long {
        if (isReady) stopRecording()
        return 0L
    }

    // ───────────────────────── Helpers ─────────────────────────

    /**
     * groups[].components[].keyframes[] = {position 0…255, wave_data = base64 float32 LE}. Interpola
     * linealmente entre keyframes hasta la última posición (igual que parseVitalTable de VoiceCards).
     */
    private fun parseKeyframeTable(bytes: ByteArray): FloatArray? {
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
                    keys += Math.round(kf.optDouble("position", 0.0)).toInt() to resampleCycle(cycle)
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
                    val t = (f - p0).toFloat() / maxOf(1, p1 - p0)
                    for (x in 0 until WT_SIZE) flat[out + x] = a[x] * (1f - t) + b[x] * t
                }
            }
        }
        return flat
    }

    private fun resampleCycle(src: FloatArray): FloatArray {
        if (src.size == WT_SIZE) return src
        val out = FloatArray(WT_SIZE)
        val last = src.size - 1
        for (i in 0 until WT_SIZE) {
            val p = i.toFloat() * last / (WT_SIZE - 1)
            val i0 = p.toInt().coerceIn(0, last)
            val i1 = minOf(i0 + 1, last)
            val fr = p - i0
            out[i] = src[i0] * (1f - fr) + src[i1] * fr
        }
        return out
    }

    private fun readWavetableBytes(name: String): ByteArray? {
        val ctx = appContext ?: return null
        val bases = linkedSetOf(name, name.replace(' ', '_'))
        val candidates = bases.flatMap { listOf(it, "$it.vitaltable") }.distinct()

        val dir = File(ctx.filesDir, "Wavetables")
        for (c in candidates) {
            val f = File(dir, c)
            if (f.isFile) return f.readBytes()
        }
        for (c in candidates) {
            try {
                return ctx.assets.open("Wavetables/$c").use { it.readBytes() }
            } catch (_: Exception) {
            }
        }
        return null
    }

    // ───────────────────────── JNI: funciones de jni_bridge.cpp que usa esta clase ─────────────────────────

    private external fun create(sampleRate: Double)
    private external fun destroy()
    private external fun startAudio(): Boolean
    private external fun stopAudio()
    private external fun noteOn(note: Int, velocity: Float, channel: Int)
    private external fun noteOff(note: Int, lift: Float, channel: Int)
    private external fun allNotesOff()
    private external fun setPitchWheel(value: Float, channel: Int)
    private external fun setModWheel(value: Float, channel: Int)
    private external fun setParameter(name: String, value: Float)
    private external fun getParameter(name: String): Float
    private external fun resetToInit()
    private external fun allParameterNames(): Array<String>
    private external fun getLfoStateJSON(lfo: Int): ByteArray?
    private external fun setLfoStateJSON(lfo: Int, data: ByteArray): Boolean
    private external fun loadModulationsAndLFOsFromPresetJSON(json: ByteArray): Boolean
    private external fun loadDefaultWavetables()
    private external fun loadWavetableFromJSON(json: ByteArray, osc: Int): Boolean
    private external fun loadWavetableFromSamples(samples: FloatArray, sampleRate: Int, osc: Int): Boolean
    private external fun initLfoShape(lfo: Int, shape: Int): Boolean
    private external fun connectModulation(source: String, dest: String, amount: Float): Boolean
    private external fun setModulationAmount(amount: Float, source: String, dest: String)
    private external fun disconnectModulation(source: String, dest: String)
    private external fun listModulationsJSON(): String
    private external fun setModulationBipolar(bipolar: Boolean, source: String, dest: String)
    private external fun setModulationStereo(stereo: Boolean, source: String, dest: String)
    private external fun setModulationBypass(bypass: Boolean, source: String, dest: String)
    private external fun setModulationPower(power: Float, source: String, dest: String)
    private external fun modulationSourceNames(): Array<String>
    private external fun modulationDestinationNames(): Array<String>
    private external fun startRecording(fd: Int): Boolean
    private external fun stopRecording()
    private external fun getLfoPoints(lfo: Int): FloatArray?
    private external fun getLfoPowers(lfo: Int): FloatArray?
    private external fun setLfoPoint(lfo: Int, index: Int, x: Float, y: Float): Boolean
    private external fun addLfoPoint(lfo: Int, afterIndex: Int, x: Float, y: Float): Boolean
    private external fun removeLfoPoint(lfo: Int, index: Int): Boolean
    private external fun setLfoPower(lfo: Int, index: Int, value: Float): Boolean
    private external fun flipLfoHorizontal(lfo: Int): Boolean
    private external fun flipLfoVertical(lfo: Int): Boolean
}
