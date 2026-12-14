package com.vitalsynth

import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.tanh
import kotlin.random.Random

/*
 * Hyperpop Warp + Noise page — sampler (SMP) bank browser.
 *
 * ─────────────────────────────────────────────────────────────────────────────
 *  GENERADOR 100 % PROCEDURAL (sin .wav externos en el repo / APK)
 * ─────────────────────────────────────────────────────────────────────────────
 * Todos los sonidos de los bancos Analog / Attacks_Kick / Attacks_Misc / Organics
 * se sintetizan al vuelo con matemática propia (suma aditiva, osciladores con
 * barrido de pitch, filtros biquad, ruido blanco/rosa/marrón, Karplus-Strong,
 * síntesis modal y granular). NO se embebe ningún dato muestreado ni tabla
 * copiada de los archivos originales: del análisis en Python solo se usaron
 * ESTADÍSTICAS AGREGADAS por banco para fijar rangos de diseño. Cada preset
 * es una receta original que cae dentro de esos rangos.
 *
 * Medición (44.1 kHz, mono-mix, 195 archivos; script en analysis/analyze_wavs.py):
 *
 *  Analog (61)        Ciclos periódicos de 2048·k muestras (2048…12288, algunos
 *                     largos). Espectro tipo diente de sierra: pendiente log-log
 *                     de armónicos 1..10 con mediana −1.27 (p10 −2.28, p90 −0.68);
 *                     57/60 "saw-like", 2 senoidales, 1 impar. Armónicos
 *                     relativos medianos h1..h11 = 1, .39, .24, .11, .08, .07,
 *                     .06, .056, .045, .068, .021. → 25 recetas aditivas con
 *                     morph multi-frame (ping-pong para loop sin salto).
 *  Attacks_Kick (64)  Transitorios de 1.4–46 ms (mediana 10 ms). Ataque ≈2.8 ms,
 *                     −40 dB a ≈19 ms, pico espectral mediana 248 Hz (p10–p90
 *                     129–902 Hz), centroide mediano 630 Hz. → seno con barrido
 *                     exponencial de pitch + click de ruido HP + saturación.
 *  Attacks_Misc (54)  16 ms–3 s (mediana 127 ms), ataque mediano 5.7 ms, −40 dB
 *                     a ≈41 ms, centroide mediano 860 Hz (p90 7.5 kHz). → hats,
 *                     snare, clap, snap, shaker, ticks modales, KS, tom, etc.
 *  Organics (16)      0.9–6.8 s (mediana 1.8 s), ataque lento (mediana 0.73 s),
 *                     centroide mediano 6.8 kHz, flatness alta (ruido). → texturas
 *                     de ruido filtrado con envolvente "swell", hum, chimes,
 *                     granos, squeak.
 *
 * JNI: NoiseSamplerBridge.loadSamples() ya existe en jni_bridge.cpp
 * (Java_com_vitalsynth_NoiseSamplerBridge_loadSamples), por lo que NO hace falta
 * modificarlo. No se toca ningún DSP / FM / envolvente / efecto del motor.
 */
@androidx.annotation.Keep
private object NoiseSamplerBridge {
    init { try { System.loadLibrary("vital_jni") } catch (_: Throwable) {} }
    external fun loadSamples(samples: FloatArray, sampleRate: Int, sampleName: String): Boolean
}

private const val GEN_SR = 44100
private const val CYCLE = 2048
private const val MAX_HARM = 512

// ═════════════════════════════════════════════════════════════════════════════
//  DSP helpers
// ═════════════════════════════════════════════════════════════════════════════

/** RBJ biquad. type: 0 = LP, 1 = HP, 2 = BP (ganancia pico 0 dB). */
private class Biquad(type: Int, freq: Double, q: Double) {
    private var b0 = 0.0
    private var b1 = 0.0
    private var b2 = 0.0
    private var a1 = 0.0
    private var a2 = 0.0
    private var z1 = 0.0
    private var z2 = 0.0

    init {
        val f = freq.coerceIn(10.0, GEN_SR * 0.45)
        val w = 2.0 * PI * f / GEN_SR
        val c = cos(w)
        val sn = sin(w)
        val al = sn / (2.0 * q.coerceAtLeast(0.05))
        val a0 = 1.0 + al
        when (type) {
            0 -> { b0 = (1.0 - c) / 2.0; b1 = 1.0 - c; b2 = (1.0 - c) / 2.0 }
            1 -> { b0 = (1.0 + c) / 2.0; b1 = -(1.0 + c); b2 = (1.0 + c) / 2.0 }
            else -> { b0 = al; b1 = 0.0; b2 = -al }
        }
        a1 = -2.0 * c
        a2 = 1.0 - al
        b0 /= a0; b1 /= a0; b2 /= a0; a1 /= a0; a2 /= a0
    }

    fun process(x: Double): Double {
        val y = b0 * x + z1
        z1 = b1 * x - a1 * y + z2
        z2 = b2 * x - a2 * y
        return y
    }
}

/** Fuente de ruido determinista. color: 0 blanco, 1 rosa, 2 marrón. */
private class NoiseSrc(seed: Int, private val color: Int) {
    private val rng = Random(seed)
    private var p0 = 0.0
    private var p1 = 0.0
    private var p2 = 0.0
    private var br = 0.0

    fun next(): Double {
        val w = rng.nextDouble() * 2.0 - 1.0
        return when (color) {
            1 -> {
                p0 = 0.99765 * p0 + w * 0.099046
                p1 = 0.96300 * p1 + w * 0.2965164
                p2 = 0.57000 * p2 + w * 1.0526913
                (p0 + p1 + p2 + w * 0.1848) * 0.25
            }
            2 -> { br = (br + 0.025 * w) / 1.025; br * 3.5 }
            else -> w
        }
    }
}

private fun gen(sec: Double, f: (Int, Double) -> Double): FloatArray {
    val n = max(16, (sec * GEN_SR).toInt())
    val out = FloatArray(n)
    for (i in 0 until n) out[i] = f(i, i.toDouble() / GEN_SR).toFloat()
    return out
}

private fun smooth01(x: Double): Double {
    val c = x.coerceIn(0.0, 1.0)
    return c * c * (3.0 - 2.0 * c)
}

/** Envolvente "swell": subida suave `att`, bajada suave `rel`. */
private fun swell(t: Double, dur: Double, att: Double, rel: Double): Double {
    val a = if (att > 0.0) smooth01(t / att) else 1.0
    val r = if (rel > 0.0) smooth01((dur - t) / rel) else 1.0
    return a * r
}

/** Limpia NaN/Inf, quita DC y normaliza a `peak`. */
private fun finish(x: FloatArray, peak: Float = 0.92f, dc: Boolean = true): FloatArray {
    var sum = 0.0
    for (i in x.indices) {
        if (!x[i].isFinite()) x[i] = 0f
        sum += x[i]
    }
    if (dc && x.isNotEmpty()) {
        val m = (sum / x.size).toFloat()
        for (i in x.indices) x[i] -= m
    }
    var p = 0f
    for (v in x) p = max(p, abs(v))
    if (p > 1e-6f) {
        val g = peak / p
        for (i in x.indices) x[i] *= g
    }
    return x
}

/** Crossfade equal-power de 30 ms para que el wrap del loop no haga click. */
private fun loopFade(out: FloatArray, ms: Int = 30): FloatArray {
    val n = out.size
    val xf = min(GEN_SR * ms / 1000, n / 8)
    for (i in 0 until xf) {
        val a = ((i.toFloat() / xf) * (PI / 2.0)).toFloat()
        out[i] = out[i] * sin(a) + out[n - xf + i] * cos(a)
    }
    return out
}

private fun karplus(freq: Double, sec: Double, loss: Double, seed: Int, bright: Double): FloatArray {
    val n = (sec * GEN_SR).toInt().coerceAtLeast(16)
    val len = (GEN_SR / freq).roundToInt().coerceAtLeast(2)
    val rng = Random(seed)
    val buf = DoubleArray(len)
    var prev = 0.0
    for (i in 0 until len) {
        val w = rng.nextDouble() * 2.0 - 1.0
        prev += bright * (w - prev)
        buf[i] = prev
    }
    val out = FloatArray(n)
    var idx = 0
    for (i in 0 until n) {
        val nxt = (idx + 1) % len
        out[i] = buf[idx].toFloat()
        buf[idx] = loss * 0.5 * (buf[idx] + buf[nxt])
        idx = nxt
    }
    return out
}

// ═════════════════════════════════════════════════════════════════════════════
//  BANK 0 · ANALOG — ciclos aditivos de 2048 muestras con morph por frames
// ═════════════════════════════════════════════════════════════════════════════

private class AnalogDef(
    val name: String,
    val frames: Int,
    val amp: (Int, Float) -> Double,
    val phase: ((Int, Float) -> Double)? = null,
    val shaper: ((Float, Float) -> Float)? = null,
)

private val SIN_TAB = DoubleArray(CYCLE) { sin(2.0 * PI * it / CYCLE) }
private val COS_TAB = DoubleArray(CYCLE) { cos(2.0 * PI * it / CYCLE) }

/** Espectro medio medido de los ciclos Analog (h1..h11). */
private val MEDIAN_ANALOG = doubleArrayOf(1.0, 0.393, 0.243, 0.114, 0.078, 0.07, 0.058, 0.056, 0.045, 0.068, 0.021)

private fun triAmp(h: Int): Double =
    if (h % 2 == 1) (if (((h - 1) / 2) % 2 == 0) 1.0 else -1.0) / (h * h).toDouble() else 0.0

private val analogDefs: List<AnalogDef> = listOf(
    AnalogDef("Saw", 1, { h, _ -> 1.0 / h }),
    AnalogDef("Saw Soft", 1, { h, _ -> h.toDouble().pow(-1.27) }),
    AnalogDef("Saw Bright", 1, { h, _ -> h.toDouble().pow(-0.7) }),
    AnalogDef("Square", 1, { h, _ -> if (h % 2 == 1) 1.0 / h else 0.0 }),
    AnalogDef("Triangle", 1, { h, _ -> triAmp(h) }),
    AnalogDef("Sub Sine", 1, { h, _ -> if (h == 1) 1.0 else 0.0 }),
    AnalogDef("Median Analog", 1, { h, _ -> if (h <= MEDIAN_ANALOG.size) MEDIAN_ANALOG[h - 1] else 0.0 }),
    AnalogDef("Pulse 25", 1, { h, _ -> sin(PI * h * 0.25) / h }),
    AnalogDef("Pulse 12", 1, { h, _ -> sin(PI * h * 0.125) / h }),
    AnalogDef("PWM Sweep", 8, { h, m -> sin(PI * h * (0.5 - 0.42 * m)) / h }),
    AnalogDef("Saw Octaves", 1, { h, _ -> (1.0 / h) * (if ((h and (h - 1)) == 0) 2.2 else 1.0) }),
    AnalogDef("Hollow Saw", 1, { h, _ -> if (h % 2 == 1) 1.0 / h else 0.15 / h }),
    AnalogDef("Formant Saw", 1, { h, _ -> (1.0 / h) * (1.0 + 3.0 * exp(-((h - 6.0) / 1.5).pow(2))) }),
    AnalogDef("Ripple Saw", 1, { h, _ -> (1.0 / h) * (1.0 + 0.6 * cos(h * 0.8)) }),
    AnalogDef("Saw to Square", 8, { h, m -> (1.0 / h) * (if (h % 2 == 0) (1.0 - m) else 1.0) }),
    AnalogDef("Sine to Saw", 8, { h, m -> if (h == 1) 1.0 else m / h.toDouble() }),
    AnalogDef("Tri to Saw", 8, { h, m -> triAmp(h) * (1.0 - m) + (1.0 / h) * m }),
    AnalogDef("Drift Saw", 6, { h, _ -> 1.0 / h }, { h, m -> 0.9 * m * sin(h * 1.3) }),
    AnalogDef("Phase Warp", 8, { h, _ -> 1.0 / h }, { h, m -> 0.012 * h * h * (0.3 + m) }),
    AnalogDef("Buzz Saw", 1, { h, _ -> h.toDouble().pow(-0.9) }, { h, _ -> ((h * 2654435761L) and 0xFFFFL) / 65536.0 * 2.0 * PI }),
    AnalogDef("Reed", 1, { h, _ -> h.toDouble().pow(-1.1) * (if (h % 2 == 0) 1.6 else 1.0) }),
    AnalogDef("Comb Saw", 8, { h, m -> (1.0 / h) * (0.25 + abs(sin(PI * h * (0.1 + 0.1 * m)))) }),
    AnalogDef("Driven Saw", 1, { h, _ -> 1.0 / h }, null, { x, _ -> tanh(x * 3f) }),
    AnalogDef("Fold Sine", 8, { h, _ -> if (h == 1) 1.0 else 0.0 }, null, { x, m -> sin(x * (1.2f + 4.8f * m) * 1.5707964f) }),
    AnalogDef(
        "Sub Octaves", 1,
        { h, _ ->
            when (h) {
                1 -> 1.0
                2 -> 0.55
                4 -> 0.3
                8 -> 0.15
                else -> 0.0
            }
        },
    ),
)

/**
 * Familia paramétrica para los ciclos extra: pendiente espectral p (amp ∝ h^-p), relación par/impar e y
 * armónico de corte c (por encima cae rápido; c ≥ 48 = sin corte). A = primer frame, B = último; en medio se interpola.
 */
private fun morphAmp(
    pA: Double, eA: Double, cA: Double,
    pB: Double, eB: Double, cB: Double,
): (Int, Float) -> Double = { h, m ->
    val p = pA + (pB - pA) * m
    val e = eA + (eB - eA) * m
    val c = (cA + (cB - cA) * m) * 1.2
    val roll = if (c < 48.0) 1.0 / (1.0 + (h / c).pow(8)) else 1.0
    h.toDouble().pow(-p) * (if (h % 2 == 0) e else 1.0) * roll
}

private fun morphDef(
    name: String, frames: Int,
    pA: Double, eA: Double, cA: Double,
    pB: Double, eB: Double, cB: Double,
): AnalogDef = AnalogDef(name, frames, morphAmp(pA, eA, cA, pB, eB, cB))

/** Ciclos adicionales (síntesis aditiva paramétrica, sin muestras): name, frames, (p, e, c) del primer y del último frame. */
private val analogExtraDefs: List<AnalogDef> = listOf(
    morphDef("Buzz 1", 8, 0.14, 0.96, 64.0, 0.08, 0.89, 64.0),
    morphDef("Morph 1", 8, 1.13, 0.44, 31.0, 0.14, 0.89, 64.0),
    morphDef("Morph 2", 8, 1.34, 1.11, 12.0, 0.0, 1.6, 64.0),
    morphDef("Saw 1", 8, 0.91, 0.44, 19.0, 0.5, 0.91, 64.0),
    morphDef("Hollow 1", 8, 0.78, 0.02, 33.0, 0.79, 0.03, 33.0),
    morphDef("Morph 3", 2, 1.01, 0.66, 31.0, 0.72, 0.07, 25.0),
    morphDef("Morph 4", 6, 1.0, 0.67, 33.0, 0.75, 1.6, 64.0),
    morphDef("Saw 2", 6, 1.02, 0.69, 32.0, 0.91, 1.03, 64.0),
    morphDef("Saw 3", 8, 0.98, 1.43, 64.0, 0.99, 1.34, 64.0),
    morphDef("Morph 5", 2, 1.0, 0.67, 33.0, 1.0, 0.01, 33.0),
    morphDef("Saw 4", 8, 1.01, 0.68, 33.0, 1.0, 0.68, 33.0),
    morphDef("Saw 5", 8, 1.03, 0.73, 64.0, 1.04, 0.85, 64.0),
    morphDef("Saw 6", 1, 1.04, 0.7, 31.0, 1.04, 0.7, 31.0),
    morphDef("Saw 7", 4, 1.14, 0.57, 18.0, 0.96, 0.83, 64.0),
    morphDef("Saw 8", 8, 1.0, 0.7, 64.0, 1.22, 0.52, 31.0),
    morphDef("Saw 9", 8, 1.2, 0.48, 17.0, 1.05, 0.48, 19.0),
    morphDef("Morph 6", 2, 1.31, 0.67, 22.0, 0.98, 0.01, 13.0),
    morphDef("Saw 10", 8, 1.14, 0.67, 35.0, 1.27, 0.32, 30.0),
    morphDef("Hollow 2", 3, 1.53, 0.02, 5.0, 0.96, 0.2, 24.0),
    morphDef("Saw 11", 8, 1.56, 0.68, 19.0, 1.02, 0.39, 20.0),
    morphDef("Morph 7", 4, 1.67, 0.03, 5.0, 1.03, 0.84, 64.0),
    morphDef("Morph 8", 3, 1.04, 0.67, 32.0, 1.79, 0.08, 5.0),
    morphDef("Morph 9", 6, 1.86, 0.05, 3.0, 1.03, 0.79, 64.0),
    morphDef("Saw 12", 8, 1.78, 0.14, 5.0, 1.15, 0.39, 38.0),
    morphDef("Morph 10", 4, 0.97, 0.02, 13.0, 2.09, 0.0, 5.0),
    morphDef("Morph 11", 3, 2.22, 0.02, 1.0, 1.0, 0.67, 33.0),
    morphDef("Saw 13", 8, 1.33, 0.69, 24.0, 2.0, 0.54, 9.0),
    morphDef("Morph 12", 6, 0.86, 1.21, 64.0, 2.6, 0.01, 3.0),
    morphDef("Morph 13", 8, 2.69, 1.6, 8.0, 1.03, 1.33, 64.0),
    morphDef("Morph 14", 7, 2.2, 0.39, 8.0, 2.17, 0.93, 7.0),
    morphDef("Morph 15", 5, 2.69, 0.0, 3.0, 1.83, 0.3, 18.0),
    morphDef("Morph 16", 5, 6.0, 0.0, 1.0, 0.59, 0.02, 31.0),
    morphDef("Morph 17", 6, 1.4, 0.06, 3.0, 6.0, 0.0, 1.0),
    morphDef("Morph 18", 6, 6.0, 0.0, 1.0, 2.0, 0.0, 5.0),
    morphDef("Morph 19", 2, 6.0, 0.0, 1.0, 2.79, 0.39, 4.0),
    morphDef("Sine 1", 8, 6.0, 0.0, 1.0, 6.0, 0.0, 1.0),
)

private fun synthCycle(def: AnalogDef, m: Float): FloatArray {
    val acc = DoubleArray(CYCLE)
    val mask = CYCLE - 1
    for (h in 1..MAX_HARM) {
        val a = def.amp(h, m)
        if (abs(a) < 1e-5) continue
        val ph = def.phase?.invoke(h, m) ?: 0.0
        val ca = a * cos(ph)
        val sa = a * sin(ph)
        for (i in 0 until CYCLE) {
            val idx = (h * i) and mask
            acc[i] += ca * SIN_TAB[idx] + sa * COS_TAB[idx]
        }
    }
    val cyc = FloatArray(CYCLE) { acc[it].toFloat() }
    finish(cyc, 1f)
    val sh = def.shaper
    if (sh != null) {
        for (i in 0 until CYCLE) cyc[i] = sh(cyc[i], m)
        finish(cyc, 1f)
    }
    return cyc
}

private fun buildAnalog(def: AnalogDef): FloatArray {
    val cycles = ArrayList<FloatArray>()
    for (f in 0 until def.frames) {
        val m = if (def.frames <= 1) 0f else f.toFloat() / (def.frames - 1)
        cycles.add(synthCycle(def, m))
    }
    // Ping-pong 0..F-1..1: el loop vuelve al frame 0 sin salto.
    val order = ArrayList<Int>()
    for (f in 0 until def.frames) order.add(f)
    for (f in def.frames - 2 downTo 1) order.add(f)
    val out = FloatArray(order.size * CYCLE)
    var o = 0
    for (k in order) {
        System.arraycopy(cycles[k], 0, out, o, CYCLE)
        o += CYCLE
    }
    return finish(out, 0.92f, false)
}

// ═════════════════════════════════════════════════════════════════════════════
//  BANK 1 · ATTACKS_KICK — seno con barrido + click HP + saturación
// ═════════════════════════════════════════════════════════════════════════════

private class KickDef(
    val name: String,
    val f0: Double,
    val f1: Double,
    val sweepMs: Double,
    val decayMs: Double,
    val durMs: Double,
    val click: Double,
    val clickHz: Double,
    val attMs: Double,
    val drive: Double,
)

private val kickDefs: List<KickDef> = listOf(
    KickDef("Thump", 260.0, 90.0, 6.0, 9.0, 30.0, 0.25, 2500.0, 1.2, 1.0),
    KickDef("Punch", 420.0, 110.0, 4.0, 7.0, 24.0, 0.45, 3500.0, 0.8, 1.5),
    KickDef("Knock", 330.0, 150.0, 3.0, 8.0, 22.0, 0.20, 1800.0, 2.0, 1.0),
    KickDef("Tick", 900.0, 420.0, 2.0, 3.0, 10.0, 0.50, 6000.0, 0.5, 1.0),
    KickDef("Pop", 650.0, 200.0, 3.0, 5.0, 14.0, 0.35, 4500.0, 0.7, 1.8),
    KickDef("Snap Kick", 520.0, 160.0, 2.5, 6.0, 18.0, 0.70, 7000.0, 0.6, 2.0),
    KickDef("Soft Beater", 200.0, 80.0, 7.0, 10.0, 38.0, 0.10, 1200.0, 3.0, 1.0),
    KickDef("Deep Hit", 150.0, 55.0, 10.0, 14.0, 46.0, 0.15, 900.0, 2.5, 1.0),
    KickDef("Clack", 1100.0, 500.0, 1.5, 2.5, 8.0, 0.80, 8000.0, 0.4, 1.0),
    KickDef("Bonk", 360.0, 130.0, 5.0, 7.0, 20.0, 0.30, 2200.0, 1.0, 1.4),
    KickDef("Dull Pulse", 180.0, 100.0, 4.0, 6.0, 16.0, 0.0, 0.0, 1.5, 1.0),
    KickDef("Crack", 800.0, 250.0, 2.0, 4.0, 12.0, 0.90, 9000.0, 0.4, 2.5),
    KickDef("Click Sub", 240.0, 60.0, 8.0, 12.0, 36.0, 0.50, 5000.0, 0.5, 1.2),
    KickDef("Wood Hit", 480.0, 300.0, 3.0, 4.0, 14.0, 0.30, 3000.0, 0.8, 1.0),
    KickDef("Mid Slap", 560.0, 180.0, 3.0, 6.0, 20.0, 0.50, 4000.0, 1.0, 1.6),
    KickDef("Micro Blip", 700.0, 350.0, 1.2, 2.0, 5.0, 0.20, 3000.0, 0.3, 1.0),
)

/** Ataques adicionales: mismo generador (seno con barrido + click HP), parámetros de frecuencia, duración y brillo propios. */
private val kickExtraDefs: List<KickDef> = listOf(
    KickDef("Thump 1", 215.3, 140.0, 4.85, 6.07, 19.4, 0.0, 0.0, 0.64, 1.03),
    KickDef("Tick 1", 1415.8, 495.5, 1.24, 1.54, 4.94, 0.34, 3160.4, 1.76, 1.42),
    KickDef("Thump 2", 231.5, 81.0, 2.9, 3.63, 11.6, 0.0, 0.0, 2.65, 1.0),
    KickDef("Pop 1", 120.0, 60.0, 3.13, 3.92, 12.5, 0.27, 2072.1, 3.22, 1.34),
    KickDef("Pop 2", 457.6, 160.2, 3.08, 3.85, 12.3, 0.19, 2327.8, 4.12, 1.23),
    KickDef("Click 1", 1238.2, 672.9, 1.5, 1.87, 5.99, 0.62, 4187.6, 1.27, 1.78),
    KickDef("Pop 3", 2417.1, 846.0, 3.38, 4.22, 13.5, 0.14, 2573.8, 4.8, 1.17),
    KickDef("Pop 4", 2401.0, 840.3, 3.54, 4.43, 14.2, 0.13, 2640.2, 4.79, 1.16),
    KickDef("Tick 2", 726.7, 254.4, 0.8, 0.86, 2.74, 0.07, 2220.8, 0.34, 1.08),
    KickDef("Pop 5", 635.2, 222.3, 1.28, 1.6, 5.12, 0.4, 2543.8, 1.16, 1.5),
    KickDef("Pop 6", 393.0, 137.5, 2.87, 3.59, 11.5, 0.0, 0.0, 3.96, 1.02),
    KickDef("Pop 7", 463.0, 162.0, 3.18, 3.98, 12.7, 0.0, 0.0, 4.84, 1.02),
    KickDef("Pop 8", 936.7, 327.8, 2.76, 3.44, 11.0, 0.0, 0.0, 0.79, 1.01),
    KickDef("Pop 9", 2729.3, 955.3, 2.55, 3.19, 10.2, 0.23, 3444.7, 3.55, 1.28),
    KickDef("Knock 1", 468.3, 163.9, 4.36, 5.45, 17.4, 0.06, 1500.0, 4.53, 1.07),
    KickDef("Knock 2", 172.3, 60.3, 6.35, 7.94, 25.4, 0.09, 1500.0, 4.56, 1.11),
    KickDef("Click 2", 441.4, 154.5, 2.65, 3.32, 10.6, 0.64, 9000.0, 0.49, 1.8),
    KickDef("Knock 3", 120.0, 60.0, 4.59, 5.73, 18.3, 0.2, 1868.0, 5.17, 1.25),
    KickDef("Tick 3", 979.8, 342.9, 0.8, 0.92, 2.95, 0.23, 2500.3, 1.62, 1.29),
    KickDef("Thump 3", 156.1, 129.2, 5.04, 6.3, 20.2, 0.08, 1500.0, 4.2, 1.1),
    KickDef("Click 3", 177.6, 123.8, 5.74, 7.17, 22.9, 0.73, 4902.7, 1.17, 1.91),
    KickDef("Click 4", 403.7, 129.2, 6.42, 8.02, 25.7, 0.57, 3363.9, 5.36, 1.71),
    KickDef("Knock 4", 156.1, 118.4, 7.53, 9.41, 30.1, 0.47, 4141.0, 5.92, 1.59),
    KickDef("Knock 5", 586.8, 205.4, 4.23, 5.29, 16.9, 0.0, 0.0, 4.34, 1.02),
    KickDef("Thump 4", 166.9, 60.0, 8.0, 14.4, 46.0, 0.0, 0.0, 8.0, 1.01),
    KickDef("Pop 10", 855.9, 323.0, 2.32, 2.91, 9.3, 0.26, 2853.7, 2.15, 1.32),
    KickDef("Knock 6", 172.3, 60.3, 6.56, 8.21, 26.3, 0.21, 1806.6, 8.0, 1.26),
    KickDef("Click 5", 1184.3, 414.5, 0.99, 1.23, 3.95, 0.55, 9000.0, 0.31, 1.69),
    KickDef("Click 6", 3999.8, 1399.9, 0.8, 0.8, 2.0, 0.88, 7184.7, 0.22, 2.11),
    KickDef("Knock 7", 253.0, 220.7, 3.75, 4.69, 15.0, 0.19, 1974.4, 0.2, 1.23),
    KickDef("Click 7", 2815.5, 985.4, 0.8, 0.8, 2.0, 0.7, 4600.1, 0.35, 1.88),
    KickDef("Tick 4", 1017.4, 356.1, 1.03, 1.28, 4.1, 0.43, 2546.5, 1.06, 1.54),
    KickDef("Tick 5", 990.5, 346.7, 1.11, 1.38, 4.42, 0.13, 2089.2, 1.14, 1.16),
    KickDef("Click 8", 1286.6, 450.3, 0.98, 1.23, 3.92, 0.62, 5388.1, 0.71, 1.78),
    KickDef("Click 9", 1184.3, 414.5, 1.42, 1.77, 5.67, 0.9, 9000.0, 1.66, 2.13),
    KickDef("Click 10", 1351.2, 472.9, 1.29, 1.61, 5.15, 0.59, 3763.5, 0.8, 1.74),
    KickDef("Tick 6", 120.0, 96.0, 0.8, 0.8, 2.09, 0.07, 1500.0, 0.63, 1.08),
    KickDef("Click 11", 1755.0, 1082.0, 0.8, 0.85, 2.72, 0.85, 9000.0, 0.2, 2.06),
    KickDef("Click 12", 3725.2, 436.0, 1.6, 2.01, 6.42, 0.9, 9000.0, 1.01, 2.4),
    KickDef("Tick 7", 1437.3, 807.5, 0.86, 1.08, 3.45, 0.37, 3644.1, 1.41, 1.46),
    KickDef("Tick 8", 1340.4, 469.2, 0.8, 0.93, 2.97, 0.12, 2563.7, 0.67, 1.15),
    KickDef("Pop 11", 1550.4, 1006.7, 2.62, 3.27, 10.5, 0.36, 3194.8, 0.75, 1.45),
    KickDef("Tick 9", 1512.7, 441.4, 1.16, 1.45, 4.63, 0.31, 4199.4, 0.87, 1.39),
    KickDef("Pop 12", 753.7, 312.2, 2.53, 3.17, 10.1, 0.0, 0.0, 3.35, 1.05),
    KickDef("Pop 13", 1938.0, 247.6, 2.91, 3.64, 11.7, 0.33, 3281.4, 4.99, 1.42),
    KickDef("Thump 5", 538.3, 113.0, 1.88, 2.35, 7.53, 0.0, 0.0, 0.23, 1.03),
    KickDef("Thump 6", 576.0, 242.2, 1.98, 2.48, 7.94, 0.0, 0.0, 2.34, 1.0),
    KickDef("Tick 10", 732.1, 689.1, 1.01, 1.26, 4.04, 0.0, 0.0, 0.82, 1.03),
)

private fun synthKick(d: KickDef, seed: Int): FloatArray {
    val ns = NoiseSrc(seed, 0)
    val hp = Biquad(1, max(200.0, d.clickHz), 0.707)
    var ph = 0.0
    val out = gen(d.durMs / 1000.0) { _, t ->
        val f = d.f1 + (d.f0 - d.f1) * exp(-t / (d.sweepMs / 1000.0))
        ph += 2.0 * PI * f / GEN_SR
        val env = (1.0 - exp(-t / (d.attMs / 1000.0))) * exp(-t / (d.decayMs / 1000.0))
        var v = sin(ph) * env
        val c = hp.process(ns.next())
        if (d.click > 0.0) v += c * d.click * exp(-t / 0.0007)
        tanh(v * d.drive)
    }
    val fade = out.size / 8
    for (k in 0 until fade) out[out.size - 1 - k] *= k / fade.toFloat()
    return finish(out)
}

// ═════════════════════════════════════════════════════════════════════════════
//  BANK 2 · ATTACKS_MISC — percusión / transitorios sintetizados
// ═════════════════════════════════════════════════════════════════════════════

private val MISC_NAMES = listOf(
    "Hat Closed", "Hat Open", "Hat Slice", "Snare", "Rim", "Clap", "Snap", "Shaker",
    "Metal Tick", "Glass Tap", "Wood Mute", "Strum", "Elastic", "Tom", "Kick Trans", "Slice Noise",
)

private fun synthMisc(kind: Int, seed: Int): FloatArray {
    val ns = NoiseSrc(seed, 0)
    val out: FloatArray = when (kind) {
        0, 1 -> {
            val open = kind == 1
            val dec = if (open) 0.22 else 0.028
            val hp = Biquad(1, if (open) 6200.0 else 7200.0, 0.9)
            val bp = Biquad(2, 9500.0, 0.7)
            val mph = DoubleArray(4)
            val mf = doubleArrayOf(3170.0, 4390.0, 5710.0, 7330.0)
            gen(if (open) 0.8 else 0.14) { _, t ->
                val w = ns.next()
                var metal = 0.0
                for (k in 0 until 4) {
                    mph[k] += 2.0 * PI * mf[k] / GEN_SR
                    metal += if (sin(mph[k]) >= 0.0) 1.0 else -1.0
                }
                val v = hp.process(w) * 0.7 + bp.process(w) * 0.5 + metal * 0.06
                v * (1.0 - exp(-t / 0.0004)) * exp(-t / dec)
            }
        }
        2 -> {
            val hp = Biquad(1, 5000.0, 0.8)
            gen(0.1) { _, t ->
                val p = t % 0.03
                val g = if (p < 0.014) exp(-p / 0.005) else 0.0
                hp.process(ns.next()) * g * (if (t < 0.09) 1.0 else 0.0)
            }
        }
        3 -> {
            val bp = Biquad(2, 3800.0, 0.6)
            var ph = 0.0
            gen(0.28) { _, t ->
                val f = 180.0 + 70.0 * exp(-t / 0.012)
                ph += 2.0 * PI * f / GEN_SR
                sin(ph) * 0.7 * exp(-t / 0.07) + bp.process(ns.next()) * 0.9 * exp(-t / 0.11)
            }
        }
        4 -> {
            val hp = Biquad(1, 3500.0, 0.7)
            gen(0.12) { _, t ->
                val tone = sin(2.0 * PI * 480.0 * t) + 0.5 * sin(2.0 * PI * 1720.0 * t) + 0.25 * sin(2.0 * PI * 3100.0 * t)
                tone * exp(-t / 0.02) * 0.6 + hp.process(ns.next()) * 0.6 * exp(-t / 0.002)
            }
        }
        5 -> {
            val bp = Biquad(2, 1500.0, 1.1)
            val bursts = doubleArrayOf(0.0, 0.011, 0.023, 0.037)
            gen(0.35) { _, t ->
                var e = 0.0
                for (k in 0 until 3) if (t >= bursts[k]) e += exp(-(t - bursts[k]) / 0.006) * 0.7
                if (t >= bursts[3]) e += exp(-(t - bursts[3]) / 0.085)
                bp.process(ns.next()) * e
            }
        }
        6 -> {
            val bp = Biquad(2, 2400.0, 3.5)
            var ph = 0.0
            gen(0.16) { _, t ->
                val f = 700.0 + 400.0 * exp(-t / 0.01)
                ph += 2.0 * PI * f / GEN_SR
                bp.process(ns.next()) * exp(-t / 0.018) + sin(ph) * 0.4 * exp(-t / 0.01)
            }
        }
        7 -> {
            val bp = Biquad(2, 6000.0, 0.8)
            val taps = doubleArrayOf(0.0, 0.12)
            gen(0.30) { _, t ->
                var e = 0.0
                for (bt in taps) if (t >= bt) e += (1.0 - exp(-(t - bt) / 0.02)) * exp(-(t - bt) / 0.07)
                bp.process(ns.next()) * e
            }
        }
        8 -> {
            val f = doubleArrayOf(2130.0, 4480.0, 6190.0, 7810.0)
            val dc = doubleArrayOf(0.05, 0.035, 0.025, 0.018)
            val am = doubleArrayOf(1.0, 0.7, 0.5, 0.4)
            val hp = Biquad(1, 4000.0, 0.7)
            gen(0.18) { _, t ->
                var v = 0.0
                for (k in 0 until 4) v += am[k] * sin(2.0 * PI * f[k] * t) * exp(-t / dc[k])
                v * 0.5 + hp.process(ns.next()) * 0.5 * exp(-t / 0.0015)
            }
        }
        9 -> {
            val f = doubleArrayOf(3120.0, 5230.0, 8450.0)
            val dc = doubleArrayOf(0.12, 0.08, 0.05)
            val am = doubleArrayOf(1.0, 0.6, 0.4)
            val hp = Biquad(1, 6000.0, 0.7)
            gen(0.45) { _, t ->
                var v = 0.0
                for (k in 0 until 3) v += am[k] * sin(2.0 * PI * f[k] * t) * exp(-t / dc[k])
                v * 0.5 + hp.process(ns.next()) * 0.3 * exp(-t / 0.001)
            }
        }
        10 -> karplus(196.0, 0.15, 0.97, seed, 0.6)
        11 -> {
            val n = GEN_SR
            val acc = FloatArray(n)
            val freqs = doubleArrayOf(110.0, 146.83, 196.0, 246.94)
            for (k in freqs.indices) {
                val str = karplus(freqs[k], 0.95, 0.9985, seed + k, 0.55)
                val off = (k * 0.014 * GEN_SR).toInt()
                for (j in str.indices) {
                    val p = off + j
                    if (p < n) acc[p] += str[j] * 0.5f
                }
            }
            acc
        }
        12 -> {
            var ph = 0.0
            gen(0.22) { _, t ->
                val f = 240.0 + 200.0 * sin(2.0 * PI * 30.0 * t) * exp(-t / 0.05)
                ph += 2.0 * PI * f / GEN_SR
                sin(ph) * exp(-t / 0.08)
            }
        }
        13 -> {
            val hp = Biquad(1, 3000.0, 0.7)
            var ph = 0.0
            gen(0.55) { _, t ->
                val f = 95.0 + 105.0 * exp(-t / 0.04)
                ph += 2.0 * PI * f / GEN_SR
                sin(ph) * exp(-t / 0.16) + hp.process(ns.next()) * 0.3 * exp(-t / 0.002)
            }
        }
        14 -> {
            val hp = Biquad(1, 3500.0, 0.7)
            var ph = 0.0
            gen(0.17) { _, t ->
                val f = 48.0 + 110.0 * exp(-t / 0.018)
                ph += 2.0 * PI * f / GEN_SR
                tanh((sin(ph) * exp(-t / 0.055) + hp.process(ns.next()) * 0.25 * exp(-t / 0.001)) * 1.6)
            }
        }
        15 -> {
            val br = NoiseSrc(seed + 1, 2)
            gen(0.32) { _, t -> ns.next() * exp(-t / 0.025) + br.next() * 0.2 * exp(-t / 0.12) }
        }
        else -> FloatArray(2048)
    }
    return finish(out)
}

// ── Percusión paramétrica adicional (ruido filtrado en ráfagas + tono con barrido) ──────────────────────────

private class PercDef(
    val name: String,
    val durMs: Double,
    val attMs: Double,
    val bursts: Int,
    val gapMs: Double,
    val noiseLvl: Double,
    val color: Int,
    val hpHz: Double,
    val bpHz: Double,
    val bpQ: Double,
    val noiseDecMs: Double,
    val toneLvl: Double,
    val toneHz0: Double,
    val toneHz1: Double,
    val toneSweepMs: Double,
    val toneDecMs: Double,
    val drive: Double,
)

private val percDefs: List<PercDef> = listOf(
    PercDef("Clap Wide 1", 902.3, 1.6, 1, 0.0, 1.0, 0, 0.0, 2425.6, 0.88, 71.3, 0.0, 0.0, 0.0, 1.0, 71.3, 1.0),
    PercDef("Glass Lid 1", 151.8, 0.2, 1, 0.0, 1.0, 0, 900.0, 4907.6, 1.01, 7.03, 0.0, 0.0, 0.0, 1.0, 7.03, 1.0),
    PercDef("Glass Lid 2", 25.8, 0.2, 1, 0.0, 1.0, 0, 900.0, 3251.4, 1.24, 2.86, 0.0, 0.0, 0.0, 1.0, 2.86, 1.0),
    PercDef("Glass Lid 3", 25.8, 0.2, 1, 0.0, 1.0, 0, 900.0, 4393.7, 1.4, 2.86, 0.0, 0.0, 0.0, 1.0, 2.86, 1.0),
    PercDef("Glass Lid 4", 226.3, 0.2, 1, 0.0, 0.5, 0, 0.0, 970.6, 1.39, 21.6, 1.16, 934.0, 934.0, 1.0, 30.2, 1.0),
    PercDef("Glass Lid 5", 648.3, 0.2, 1, 0.0, 0.5, 0, 900.0, 2547.8, 1.29, 49.7, 0.92, 2815.5, 2815.5, 1.0, 69.6, 1.0),
    PercDef("Kick Mini 1", 27.0, 0.2, 1, 0.0, 0.15, 0, 2500.0, 0.0, 1.0, 3.0, 1.0, 366.1, 183.0, 5.0, 10.4, 1.4),
    PercDef("Kick Mini 2", 60.5, 16.0, 1, 0.0, 0.15, 0, 2500.0, 0.0, 1.0, 3.0, 1.0, 306.8, 153.4, 5.0, 6.94, 1.4),
    PercDef("Strum 1", 31.3, 7.18, 2, 14.0, 0.5, 0, 0.0, 3267.3, 0.45, 4.34, 0.7, 165.5, 110.4, 8.0, 4.34, 1.0),
    PercDef("Trans Perc 1", 175.0, 0.2, 1, 0.0, 1.0, 0, 0.0, 1824.6, 0.91, 10.4, 0.0, 0.0, 0.0, 1.0, 10.4, 1.0),
    PercDef("Trans Perc 2", 174.8, 0.2, 1, 0.0, 1.0, 0, 0.0, 2493.9, 1.0, 12.1, 0.0, 0.0, 0.0, 1.0, 12.1, 1.0),
    PercDef("Hat Cut 1", 126.0, 4.79, 2, 18.0, 1.0, 0, 5500.0, 9090.2, 1.4, 29.5, 0.0, 0.0, 0.0, 1.0, 29.5, 1.0),
    PercDef("Hat Cut 2", 125.6, 3.99, 2, 18.0, 1.0, 0, 5500.0, 8496.8, 1.19, 34.7, 0.0, 0.0, 0.0, 1.0, 34.7, 1.0),
    PercDef("Low Cut 1", 123.6, 0.8, 1, 0.0, 0.15, 0, 2500.0, 0.0, 1.0, 3.0, 1.0, 516.8, 258.4, 14.0, 27.8, 1.4),
    PercDef("Low Cut 2", 225.5, 2.39, 1, 0.0, 0.15, 0, 2500.0, 0.0, 1.0, 3.0, 1.0, 414.5, 207.3, 14.0, 81.6, 1.4),
    PercDef("Low Cut 3", 245.0, 3.19, 1, 0.0, 0.15, 0, 2500.0, 0.0, 1.0, 3.0, 1.0, 468.3, 234.2, 14.0, 49.9, 1.4),
    PercDef("Elastic 1", 36.5, 0.8, 1, 0.0, 0.15, 0, 2500.0, 0.0, 1.0, 3.0, 1.0, 344.5, 172.3, 5.0, 6.07, 1.4),
    PercDef("Elastic 2", 20.0, 0.2, 1, 0.0, 0.15, 0, 2500.0, 0.0, 1.0, 3.0, 1.0, 209.9, 105.0, 5.0, 4.0, 1.4),
    PercDef("String Mute 1", 35.6, 0.2, 1, 0.0, 0.15, 0, 2500.0, 0.0, 1.0, 3.0, 1.0, 506.0, 253.0, 5.0, 10.4, 1.4),
    PercDef("String Smack 1", 38.4, 0.2, 1, 0.0, 1.0, 0, 900.0, 5651.9, 1.34, 10.4, 0.0, 0.0, 0.0, 1.0, 10.4, 1.0),
    PercDef("String Smack 2", 20.0, 0.2, 1, 0.0, 1.0, 0, 5500.0, 8827.3, 1.16, 4.34, 0.0, 0.0, 0.0, 1.0, 4.34, 1.0),
    PercDef("Hat Wide 1", 523.4, 3.19, 1, 0.0, 1.0, 0, 5500.0, 8001.0, 0.95, 43.4, 0.0, 0.0, 0.0, 1.0, 43.4, 1.0),
    PercDef("Hat Wide 2", 545.3, 3.19, 1, 0.0, 1.0, 0, 5500.0, 9035.3, 1.19, 42.5, 0.0, 0.0, 0.0, 1.0, 42.5, 1.0),
    PercDef("Kick Long 1", 1200.0, 2.39, 1, 0.0, 0.15, 0, 2500.0, 0.0, 1.0, 3.0, 1.0, 86.1, 43.1, 14.0, 108.0, 1.4),
    PercDef("Kick Long 2", 927.4, 2.39, 1, 0.0, 0.15, 0, 2500.0, 0.0, 1.0, 3.0, 1.0, 91.5, 45.8, 14.0, 92.0, 1.4),
    PercDef("Kick Long 3", 1147.2, 2.39, 1, 0.0, 0.15, 0, 2500.0, 0.0, 1.0, 3.0, 1.0, 86.1, 43.1, 14.0, 42.1, 1.4),
    PercDef("Snare Long 1", 1200.0, 7.98, 1, 0.0, 0.5, 0, 0.0, 1081.2, 0.45, 65.1, 0.7, 246.3, 164.2, 8.0, 65.1, 1.0),
    PercDef("Snare Long 2", 69.2, 1.6, 1, 0.0, 1.0, 0, 0.0, 1311.5, 0.45, 13.0, 0.0, 0.0, 0.0, 1.0, 13.0, 1.0),
    PercDef("Tom Long 1", 1200.0, 0.8, 1, 0.0, 0.15, 0, 2500.0, 0.0, 1.0, 3.0, 1.0, 123.8, 61.9, 14.0, 245.1, 1.4),
    PercDef("Kick Tr 1", 29.2, 3.99, 1, 0.0, 0.15, 0, 2500.0, 0.0, 1.0, 3.0, 1.0, 253.0, 126.5, 5.0, 6.94, 1.4),
    PercDef("Kick Tr 2", 160.9, 23.1, 1, 0.0, 0.15, 0, 2500.0, 0.0, 1.0, 3.0, 1.0, 76.0, 38.0, 14.0, 38.2, 1.4),
    PercDef("Kick Tr 3", 33.3, 0.8, 1, 0.0, 0.15, 0, 2500.0, 0.0, 1.0, 3.0, 1.0, 140.0, 70.0, 5.0, 6.94, 1.4),
    PercDef("Kick Tr 4", 248.9, 0.8, 1, 0.0, 0.15, 0, 2500.0, 0.0, 1.0, 3.0, 1.0, 86.1, 43.1, 14.0, 29.5, 1.4),
    PercDef("Metal Tick 1", 128.8, 0.2, 1, 0.0, 1.0, 0, 0.0, 2019.9, 0.45, 10.2, 0.0, 0.0, 0.0, 1.0, 10.2, 1.0),
    PercDef("Metal Tick 2", 103.1, 0.2, 1, 0.0, 1.0, 0, 900.0, 4098.1, 0.81, 8.33, 0.0, 0.0, 0.0, 1.0, 8.33, 1.0),
    PercDef("Shaker Oat 1", 240.5, 16.8, 1, 0.0, 1.0, 0, 5500.0, 8108.1, 1.37, 25.5, 0.0, 0.0, 0.0, 1.0, 25.5, 1.0),
    PercDef("Shaker Rice 1", 513.7, 27.9, 6, 12.0, 1.0, 0, 5500.0, 7441.8, 1.25, 27.8, 0.0, 0.0, 0.0, 1.0, 27.8, 1.0),
    PercDef("Snap 1", 181.8, 0.2, 1, 0.0, 0.5, 0, 0.0, 1319.3, 0.45, 10.4, 0.7, 278.6, 185.7, 8.0, 10.4, 1.0),
)

private fun synthPerc(d: PercDef, seed: Int): FloatArray {
    val ns = NoiseSrc(seed, d.color)
    val hp = if (d.hpHz > 0.0) Biquad(1, d.hpHz, 0.707) else null
    val bp = if (d.bpHz > 0.0) Biquad(2, d.bpHz, d.bpQ) else null
    var ph = 0.0
    val gap = d.gapMs / 1000.0
    val dec = max(d.noiseDecMs / 1000.0, 0.0005)
    val att = max(d.attMs / 1000.0, 0.0002)
    val toneSweep = max(d.toneSweepMs / 1000.0, 0.0002)
    val toneDec = max(d.toneDecMs / 1000.0, 0.0005)
    val out = gen(d.durMs / 1000.0) { _, t ->
        var env = 0.0
        if (d.bursts > 1) {
            for (b in 0 until d.bursts - 1) {
                val tb = t - b * gap
                if (tb >= 0.0) env += (0.8).pow(b.toDouble()) * exp(-tb / (gap * 0.4))
            }
            val tl = t - (d.bursts - 1) * gap
            if (tl >= 0.0) env += (1.0 - exp(-tl / 0.0008)) * exp(-tl / dec)
        } else {
            env = (1.0 - exp(-t / att)) * exp(-t / dec)
        }
        var w = ns.next()
        if (hp != null) w = hp.process(w)
        if (bp != null) w = bp.process(w) * 1.6
        var v = w * d.noiseLvl * env
        if (d.toneLvl > 0.0) {
            val f = d.toneHz1 + (d.toneHz0 - d.toneHz1) * exp(-t / toneSweep)
            ph += 2.0 * PI * f / GEN_SR
            v += sin(ph) * d.toneLvl * (1.0 - exp(-t / 0.0004)) * exp(-t / toneDec)
        }
        if (d.drive > 1.0) tanh(v * d.drive) else v
    }
    val fade = out.size / 10
    for (k in 0 until fade) out[out.size - 1 - k] *= k / fade.toFloat()
    return finish(out)
}

// ═════════════════════════════════════════════════════════════════════════════
//  BANK 3 · ORGANICS — texturas de ruido filtrado, hum, chimes, granos
// ═════════════════════════════════════════════════════════════════════════════

private val ORGANIC_NAMES = listOf(
    "Air White", "Air Pink", "Air Brown", "Breath", "Shush", "S Sibilant", "Air Can", "Hum 60",
    "Hum 50", "Wind Chimes", "Paper Bag", "Squeak", "Cymbal Bleed", "Rain Grains", "Whisper", "Tape Loop",
)

private fun texture(
    seed: Int, color: Int, dur: Double, hpHz: Double, lpHz: Double,
    att: Double, rel: Double, lfoHz: Double, lfoDepth: Double,
): FloatArray {
    val ns = NoiseSrc(seed, color)
    val chain = ArrayList<Biquad>()
    if (hpHz > 0.0) { chain.add(Biquad(1, hpHz, 0.707)); chain.add(Biquad(1, hpHz, 0.707)) }
    if (lpHz > 0.0) { chain.add(Biquad(0, lpHz, 0.707)); chain.add(Biquad(0, lpHz, 0.707)) }
    return gen(dur) { _, t ->
        var x = ns.next()
        for (b in chain) x = b.process(x)
        x * swell(t, dur, att, rel) * (1.0 + lfoDepth * sin(2.0 * PI * lfoHz * t))
    }
}

private fun synthOrganic(kind: Int, seed: Int): FloatArray {
    val ns = NoiseSrc(seed, 0)
    val out: FloatArray = when (kind) {
        0 -> texture(seed, 0, 3.0, 0.0, 0.0, 0.15, 0.15, 0.0, 0.0)
        1 -> texture(seed, 1, 3.0, 0.0, 0.0, 0.15, 0.15, 0.0, 0.0)
        2 -> texture(seed, 2, 3.0, 0.0, 0.0, 0.15, 0.15, 0.0, 0.0)
        3 -> texture(seed, 0, 2.4, 2500.0, 7500.0, 0.8, 1.2, 0.35, 0.12)
        4 -> texture(seed, 0, 1.8, 4000.0, 11000.0, 0.5, 0.9, 0.0, 0.0)
        5 -> texture(seed, 0, 1.0, 5500.0, 15000.0, 0.25, 0.5, 0.0, 0.0)
        6 -> {
            val hp = Biquad(1, 2500.0, 0.707)
            val r1 = Biquad(2, 4300.0, 25.0)
            val r2 = Biquad(2, 7900.0, 30.0)
            gen(2.6) { _, t ->
                val w = ns.next()
                (hp.process(w) * 0.35 + r1.process(w) * 6.0 + r2.process(w) * 4.0) *
                    swell(t, 2.6, 0.2, 1.8) * (1.0 + 0.15 * sin(2.0 * PI * 0.9 * t))
            }
        }
        7, 8 -> {
            val base = if (kind == 7) 60.0 else 50.0
            val lp = Biquad(0, 1500.0, 0.707)
            val pn = NoiseSrc(seed, 1)
            var ph = 0.0
            gen(3.0) { _, t ->
                val vib = if (kind == 8) 1.0 + 0.0008 * sin(2.0 * PI * 0.5 * t) else 1.0
                ph += 2.0 * PI * base * vib / GEN_SR
                (sin(ph) * 0.5 + sin(2.0 * ph) * 0.35 + sin(3.0 * ph) * 0.18 + sin(4.0 * ph) * 0.08 +
                    lp.process(pn.next()) * 0.05) * swell(t, 3.0, 0.05, 0.05)
            }
        }
        9 -> {
            val dur = 5.0
            val n = (dur * GEN_SR).toInt()
            val acc = FloatArray(n)
            val rng = Random(seed)
            val base = doubleArrayOf(1175.0, 1397.0, 1568.0, 1865.0, 2093.0, 2349.0, 2794.0)
            val ratios = doubleArrayOf(1.0, 2.76, 5.40, 8.93)
            val amps = doubleArrayOf(1.0, 0.45, 0.2, 0.08)
            val decs = doubleArrayOf(1.6, 0.9, 0.5, 0.3)
            repeat(9) {
                val start = (rng.nextDouble() * 3.6 * GEN_SR).toInt()
                val f0 = base[rng.nextInt(base.size)]
                val g = 0.5 + 0.5 * rng.nextDouble()
                for (p in ratios.indices) {
                    val f = f0 * ratios[p]
                    if (f > 18000.0) continue
                    val len = min(n - start, (decs[p] * 5.0 * GEN_SR).toInt())
                    for (j in 0 until len) {
                        val t = j.toDouble() / GEN_SR
                        acc[start + j] += (g * amps[p] * sin(2.0 * PI * f * t) * exp(-t / decs[p]) * (1.0 - exp(-t / 0.0008))).toFloat()
                    }
                }
            }
            acc
        }
        10 -> {
            val bp = Biquad(2, 3500.0, 0.9)
            val rng = Random(seed)
            var burst = 0.0
            gen(4.0) { _, t ->
                if (rng.nextDouble() < 55.0 / GEN_SR) burst = 0.2 + 0.8 * rng.nextDouble()
                burst *= 0.993
                val rustle = 0.35 + 0.35 * sin(2.0 * PI * 1.3 * t + 2.0 * sin(2.0 * PI * 0.37 * t))
                bp.process(ns.next() * (burst + 0.25 * rustle)) * swell(t, 4.0, 0.6, 1.2)
            }
        }
        11 -> {
            var ph = 0.0
            gen(1.6) { _, t ->
                val f = 1900.0 + 700.0 * sin(2.0 * PI * 1.1 * t) + 250.0 * sin(2.0 * PI * 7.3 * t)
                ph += 2.0 * PI * f / GEN_SR + 0.03 * ns.next()
                (sin(ph) + 0.3 * sin(2.0 * ph)) * swell(t, 1.6, 0.12, 0.5) * (1.0 + 0.35 * sin(2.0 * PI * 23.0 * t))
            }
        }
        12 -> {
            val hp = Biquad(1, 6000.0, 0.7)
            val ph = DoubleArray(14)
            val fr = DoubleArray(14) { k -> 2800.0 * (1.0 + 0.41 * k) + 130.0 * sin(k * 2.1) }
            gen(4.0) { _, t ->
                var m = 0.0
                for (k in 0 until 14) {
                    ph[k] += 2.0 * PI * fr[k] / GEN_SR
                    m += if (sin(ph[k]) >= 0.0) 1.0 else -1.0
                }
                (m * 0.07 + hp.process(ns.next()) * 0.6) * (1.0 - exp(-t / 0.02)) * exp(-t / 1.3)
            }
        }
        13 -> {
            val n = 4 * GEN_SR
            val acc = FloatArray(n)
            val rng = Random(seed)
            repeat(1520) {
                val i0 = rng.nextInt(n - 200)
                val len = 44 + rng.nextInt(90)
                val f = 3000.0 + 6000.0 * rng.nextDouble()
                val a = 0.3 + 0.7 * rng.nextDouble()
                val p0 = rng.nextDouble() * 2.0 * PI
                for (j in 0 until len) {
                    acc[i0 + j] += (a * sin(p0 + 2.0 * PI * f * j / GEN_SR) * sin(PI * j / len)).toFloat()
                }
            }
            acc
        }
        14 -> {
            val fs = doubleArrayOf(520.0, 1600.0, 2700.0)
            val g = doubleArrayOf(1.0, 0.7, 0.45)
            val bps = Array(3) { Biquad(2, fs[it], 5.0) }
            val hp = Biquad(1, 5000.0, 0.7)
            gen(2.4) { _, t ->
                val w = ns.next()
                var v = 0.0
                for (k in 0 until 3) v += bps[k].process(w) * g[k] * 3.0
                (v + hp.process(w) * 0.15) * swell(t, 2.4, 0.9, 1.0)
            }
        }
        15 -> texture(seed, 1, 3.2, 80.0, 4500.0, 0.05, 0.05, 0.7, 0.25)
        else -> FloatArray(2048)
    }
    return loopFade(finish(out))
}

// ═════════════════════════════════════════════════════════════════════════════
//  Catálogo + caché
// ═════════════════════════════════════════════════════════════════════════════

private val BANKS = listOf("Analog", "Attacks_Kick", "Attacks_Misc", "Organics", "User")
private const val USER_BANK = 4

private class BuiltIn(val bank: Int, val name: String, val gen: () -> FloatArray)

private val builtIns: List<BuiltIn> = buildList {
    analogDefs.forEach { d -> add(BuiltIn(0, d.name) { buildAnalog(d) }) }
    analogExtraDefs.forEach { d -> add(BuiltIn(0, d.name) { buildAnalog(d) }) }
    kickDefs.forEachIndexed { i, d -> add(BuiltIn(1, d.name) { synthKick(d, 101 + i) }) }
    kickExtraDefs.forEachIndexed { i, d -> add(BuiltIn(1, d.name) { synthKick(d, 601 + i) }) }
    MISC_NAMES.forEachIndexed { i, nm -> add(BuiltIn(2, nm) { synthMisc(i, 211 + i) }) }
    percDefs.forEachIndexed { i, d -> add(BuiltIn(2, d.name) { synthPerc(d, 801 + i) }) }
    ORGANIC_NAMES.forEachIndexed { i, nm -> add(BuiltIn(3, nm) { synthOrganic(i, 331 + i) }) }
}

private val genCache = java.util.concurrent.ConcurrentHashMap<Int, FloatArray>()

private fun builtInBuffer(i: Int): FloatArray = genCache.getOrPut(i) { builtIns[i].gen() }

private class UserSample(val name: String, val data: FloatArray, val rate: Int)

// ═════════════════════════════════════════════════════════════════════════════
//  Import WAV / ZIP (User bank)
// ═════════════════════════════════════════════════════════════════════════════

private data class ParsedNoiseWav(val samples: FloatArray, val sampleRate: Int)

private fun parseWavMono(bytes: ByteArray): ParsedNoiseWav? {
    fun u16(o: Int) = (bytes[o].toInt() and 255) or ((bytes[o + 1].toInt() and 255) shl 8)
    fun u32(o: Int) = u16(o) or (u16(o + 2) shl 16)
    if (bytes.size < 44 || String(bytes, 0, 4, Charsets.US_ASCII) != "RIFF" ||
        String(bytes, 8, 4, Charsets.US_ASCII) != "WAVE") return null
    var pos = 12
    var format = 1
    var channels = 1
    var sampleRate = 44100
    var bits = 16
    var dataOffset = -1
    var dataLength = 0
    while (pos + 8 <= bytes.size) {
        val id = String(bytes, pos, 4, Charsets.US_ASCII)
        val len = u32(pos + 4)
        val body = pos + 8
        if (id == "fmt " && body + 16 <= bytes.size) {
            format = u16(body)
            channels = max(1, u16(body + 2))
            sampleRate = u32(body + 4).coerceAtLeast(1)
            bits = u16(body + 14)
            if (format == 0xFFFE && len >= 26 && body + 26 <= bytes.size) format = u16(body + 24)
        } else if (id == "data") {
            dataOffset = body
            dataLength = if (len < 0) bytes.size - body else min(len, bytes.size - body)
            break
        }
        if (len < 0) break
        pos = body + len + (len and 1)
    }
    if (dataOffset < 0 || dataLength <= 0) return null
    val bps = bits / 8
    if (bps <= 0) return null
    val frames = dataLength / (bps * channels)
    if (frames <= 0) return null
    val mono = FloatArray(frames) { f ->
        var sum = 0f
        for (c in 0 until channels) {
            val o = dataOffset + (f * channels + c) * bps
            val v = when {
                format == 3 && bits == 32 -> java.lang.Float.intBitsToFloat(u32(o))
                bits == 8 -> ((bytes[o].toInt() and 255) - 128) / 128f
                bits == 16 -> (u16(o).toShort().toInt()) / 32768f
                bits == 24 -> {
                    var x = (bytes[o].toInt() and 255) or ((bytes[o + 1].toInt() and 255) shl 8) or ((bytes[o + 2].toInt() and 255) shl 16)
                    if (x and 0x800000 != 0) x = x or -0x1000000
                    x / 8388608f
                }
                bits == 32 -> u32(o) / 2147483648f
                else -> 0f
            }
            sum += v
        }
        (sum / channels).coerceIn(-1f, 1f)
    }
    return ParsedNoiseWav(mono, sampleRate)
}

private fun readCapped(ins: java.io.InputStream, cap: Int): ByteArray? {
    val bos = java.io.ByteArrayOutputStream()
    val buf = ByteArray(65536)
    var tot = 0
    while (true) {
        val r = ins.read(buf)
        if (r < 0) break
        tot += r
        if (tot > cap) return null
        bos.write(buf, 0, r)
    }
    return bos.toByteArray()
}

private fun readZipWavs(bytes: ByteArray): List<Pair<String, ParsedNoiseWav>> {
    val out = ArrayList<Pair<String, ParsedNoiseWav>>()
    java.util.zip.ZipInputStream(java.io.ByteArrayInputStream(bytes)).use { zis ->
        var e = zis.nextEntry
        while (e != null && out.size < 128) {
            val full = e.name
            val base = full.substringAfterLast('/')
            if (!e.isDirectory && base.lowercase().endsWith(".wav") &&
                !full.startsWith("__MACOSX") && !base.startsWith("._")) {
                val data = readCapped(zis, 64 shl 20)
                val parsed = if (data != null) parseWavMono(data) else null
                if (parsed != null) out.add(Pair(base.substringBeforeLast('.'), parsed))
            }
            e = zis.nextEntry
        }
    }
    return out
}

private fun displayName(context: Context, uri: Uri): String {
    var n: String? = null
    try {
        context.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) n = c.getString(0)
        }
    } catch (_: Throwable) {}
    return (n ?: "Imported WAV").substringBeforeLast('.').take(40)
}

private fun toUser(name: String, w: ParsedNoiseWav): UserSample {
    val cap = w.sampleRate * 120
    val d = if (w.samples.size > cap) w.samples.copyOf(cap) else w.samples
    return UserSample(name, d, w.sampleRate)
}

private fun importUris(context: Context, uris: List<Uri>, room: Int): List<UserSample> {
    val out = ArrayList<UserSample>()
    for (uri in uris) {
        if (out.size >= room) break
        try {
            val bytes = context.contentResolver.openInputStream(uri)?.use { readCapped(it, 256 shl 20) } ?: continue
            if (bytes.size > 4 && bytes[0] == 0x50.toByte() && bytes[1] == 0x4B.toByte()) {
                for ((nm, w) in readZipWavs(bytes)) {
                    if (out.size >= room) break
                    out.add(toUser(nm, w))
                }
            } else {
                val parsed = parseWavMono(bytes)
                if (parsed != null) out.add(toUser(displayName(context, uri), parsed))
            }
        } catch (_: Throwable) {}
    }
    return out
}

// ═════════════════════════════════════════════════════════════════════════════
//  UI
// ═════════════════════════════════════════════════════════════════════════════

private val MenuBg = Color(0xFF0F1116)
private val MenuBorder = Color(0xFF2E3440)
private val MenuSel = Color(0xFF252B38)
private val MenuText = Color(0xFFE6E9EF)
private val MenuDim = Color(0xFF9AA3B2)

@Composable
fun HyperpopNoiseTab() {
    val s = LocalSynth.current
    val context = LocalContext.current
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val userSamples = remember { mutableStateListOf<UserSample>() }
    var cur by remember { mutableIntStateOf(-1) }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("SMP READY") }
    var menu by remember { mutableStateOf(false) }
    var browse by remember { mutableIntStateOf(0) }
    var anchorW by remember { mutableIntStateOf(0) }
    var anchorH by remember { mutableIntStateOf(0) }
    var lastRoute by remember { mutableIntStateOf(0) }
    val jobs = remember { arrayOfNulls<Job>(1) }

    fun selectEntry(index: Int, userAction: Boolean) {
        val total = builtIns.size + userSamples.size
        if (total <= 0) return
        val idx = ((index % total) + total) % total
        jobs[0]?.cancel()
        jobs[0] = scope.launch {
            busy = true
            val user = if (idx >= builtIns.size) userSamples.getOrNull(idx - builtIns.size) else null
            if (idx >= builtIns.size && user == null) {
                busy = false
                return@launch
            }
            val label = user?.name ?: builtIns[idx].name
            status = "SYNTHESIZING ${label.uppercase()}…"
            val data: FloatArray
            val rate: Int
            if (user != null) {
                data = user.data
                rate = user.rate
            } else {
                data = withContext(Dispatchers.Default) { builtInBuffer(idx) }
                rate = GEN_SR
            }
            var ok = false
            var tries = 0
            while (!ok && tries < 24) {
                ok = withContext(Dispatchers.Default) {
                    try { NoiseSamplerBridge.loadSamples(data, rate, label) } catch (_: Throwable) { false }
                }
                if (!ok) {
                    tries++
                    kotlinx.coroutines.delay(250)
                }
            }
            if (ok) {
                cur = idx
                s.sampleName = label
                s.sampleDisplay = FloatArray(256) { i ->
                    data[((i.toLong() * (data.size - 1)) / 255).toInt().coerceIn(0, data.lastIndex)]
                }
                // Analog / Organics / User = loop; Attacks (kick/misc) = one-shot por defecto.
                val loopDefault = user != null || builtIns[idx].bank == 0 || builtIns[idx].bank == 3
                s.setB("sample_loop", loopDefault)
                if (userAction) s.setB("sample_on", true)
                status = "LOADED · ${data.size} SAMPLES"
            } else {
                status = "SAMPLE LOAD FAILED · CHECK JNI BRIDGE"
            }
            busy = false
        }
    }

    // Al iniciar: carga el primer preset (si no hay sample) y pre-sintetiza el resto en segundo plano.
    LaunchedEffect(Unit) {
        if (s.sampleName.isBlank()) selectEntry(0, false)
        withContext(Dispatchers.Default) {
            for (i in builtIns.indices) {
                builtInBuffer(i)
                yield()
            }
        }
    }

    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris: List<Uri> ->
        if (uris.isNotEmpty()) {
            scope.launch {
                busy = true
                status = "IMPORTING…"
                val room = 128 - userSamples.size
                val added = withContext(Dispatchers.IO) { importUris(context, uris, room) }
                if (added.isEmpty()) {
                    status = "NO VALID WAV FOUND"
                    busy = false
                } else {
                    val first = builtIns.size + userSamples.size
                    userSamples.addAll(added)
                    browse = USER_BANK
                    busy = false
                    selectEntry(first, true)
                }
            }
        }
    }

    val total = builtIns.size + userSamples.size
    val curName = when {
        cur < 0 -> if (s.sampleName.isBlank()) "—" else s.sampleName
        cur >= builtIns.size -> userSamples.getOrNull(cur - builtIns.size)?.name ?: "—"
        else -> builtIns[cur].name
    }
    val curBank = when {
        cur < 0 -> "—"
        cur >= builtIns.size -> BANKS[USER_BANK]
        else -> BANKS[builtIns[cur].bank]
    }

    Column(
        Modifier
            .fillMaxSize()
            .background(VC.background)
            .verticalScroll(rememberScrollState())
            .padding(7.dp),
        verticalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        Panel(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(9.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Txt("NOISE OSCILLATOR", 12f, Color.White, FontWeight.Black, letterSpacing = 1f)
                    Spacer(Modifier.weight(1f))
                    Txt(curBank.uppercase(), 8f, VC.gold, FontWeight.Bold)
                }

                // ── Selector: < [preset ⌄] > ────────────────────────────────
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    Chip("<", false, VC.accent, size = 9f) {
                        if (total > 0) selectEntry(if (cur < 0) total - 1 else cur - 1, true)
                    }
                    Box(
                        Modifier
                            .weight(1f)
                            .onSizeChanged { anchorW = it.width; anchorH = it.height },
                    ) {
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .background(VC.widgetBg)
                                .tap { menu = true }
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Txt(curName, 11f, Color.White, FontWeight.Bold)
                            Spacer(Modifier.weight(1f))
                            Txt("⌄", 12f, VC.accent)
                        }
                        if (menu) {
                            val anchorDp = with(density) { anchorW.toDp() }
                            val popupW = if (anchorDp < 270.dp) 270.dp else anchorDp
                            Popup(
                                alignment = Alignment.TopStart,
                                offset = IntOffset(0, anchorH),
                                onDismissRequest = { menu = false },
                                properties = PopupProperties(focusable = true),
                            ) {
                                Row(
                                    Modifier
                                        .width(popupW)
                                        .heightIn(max = 300.dp)
                                        .background(MenuBg, RoundedCornerShape(6.dp))
                                        .border(1.dp, MenuBorder, RoundedCornerShape(6.dp)),
                                ) {
                                    // Columna 1: bancos
                                    Column(
                                        Modifier
                                            .width(112.dp)
                                            .background(Color(0xFF0A0C10))
                                            .padding(vertical = 4.dp),
                                    ) {
                                        BANKS.forEachIndexed { bi, bn ->
                                            val count = if (bi == USER_BANK) userSamples.size else builtIns.count { it.bank == bi }
                                            Row(
                                                Modifier
                                                    .fillMaxWidth()
                                                    .background(if (browse == bi) MenuSel else Color.Transparent)
                                                    .tap { browse = bi }
                                                    .padding(horizontal = 10.dp, vertical = 9.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                            ) {
                                                Txt(bn, 10f, if (browse == bi) VC.accent else MenuText, FontWeight.Bold)
                                                Spacer(Modifier.weight(1f))
                                                Txt("$count", 8f, MenuDim)
                                            }
                                        }
                                    }
                                    // Columna 2: presets del banco
                                    Column(
                                        Modifier
                                            .weight(1f)
                                            .heightIn(max = 300.dp)
                                            .verticalScroll(rememberScrollState())
                                            .padding(vertical = 4.dp),
                                    ) {
                                        if (browse == USER_BANK) {
                                            Box(
                                                Modifier
                                                    .fillMaxWidth()
                                                    .tap {
                                                        menu = false
                                                        importer.launch(
                                                            arrayOf(
                                                                "audio/wav", "audio/x-wav", "audio/wave", "audio/*",
                                                                "application/zip", "application/x-zip-compressed",
                                                                "application/octet-stream",
                                                            ),
                                                        )
                                                    }
                                                    .padding(horizontal = 12.dp, vertical = 9.dp),
                                            ) {
                                                Txt("+ Importar WAV/ZIP", 10f, VC.gold, FontWeight.Bold)
                                            }
                                            userSamples.forEachIndexed { ui, us ->
                                                val gi = builtIns.size + ui
                                                Box(
                                                    Modifier
                                                        .fillMaxWidth()
                                                        .background(if (cur == gi) MenuSel else Color.Transparent)
                                                        .tap { selectEntry(gi, true); menu = false }
                                                        .padding(horizontal = 12.dp, vertical = 8.dp),
                                                ) {
                                                    Txt(us.name, 10f, if (cur == gi) VC.accent else MenuText)
                                                }
                                            }
                                            if (userSamples.isEmpty()) {
                                                Box(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                                                    Txt("Sin samples importados", 9f, MenuDim)
                                                }
                                            }
                                        } else {
                                            builtIns.forEachIndexed { gi, b ->
                                                if (b.bank == browse) {
                                                    Box(
                                                        Modifier
                                                            .fillMaxWidth()
                                                            .background(if (cur == gi) MenuSel else Color.Transparent)
                                                            .tap { selectEntry(gi, true); menu = false }
                                                            .padding(horizontal = 12.dp, vertical = 8.dp),
                                                    ) {
                                                        Txt(b.name, 10f, if (cur == gi) VC.accent else MenuText)
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    Chip(">", false, VC.accent, size = 9f) {
                        if (total > 0) selectEntry(if (cur < 0) 0 else cur + 1, true)
                    }
                }

                // ── Perillas con valor real debajo ─────────────────────────
                val phase = s.f("sample_phase", 0f)
                val transpose = s.f("sample_transpose", 0f)
                val tune = s.f("sample_tune", 0f)
                val pan = s.f("sample_pan", 0f)
                val level = s.f("sample_level", 0.7071f)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.Top) {
                    KnobWithValue(
                        "PHASE", phase, { s.setF("sample_phase", it) }, VC.accent, "sample_phase",
                        String.format(java.util.Locale.US, "%.0f°", phase.coerceIn(0f, 1f) * 360f),
                    )
                    KnobWithValue(
                        "PITCH", ((transpose + 48f) / 96f).coerceIn(0f, 1f), { s.setF("sample_transpose", it * 96f - 48f) },
                        VC.gold, "sample_transpose",
                        String.format(java.util.Locale.US, "%+.0f st", transpose),
                    )
                    KnobWithValue(
                        "FINE", ((tune + 1f) / 2f).coerceIn(0f, 1f), { s.setF("sample_tune", it * 2f - 1f) },
                        VC.modTeal, "sample_tune",
                        String.format(java.util.Locale.US, "%+.0f ct", tune * 100f),
                    )
                    KnobWithValue(
                        "PAN", ((pan + 1f) / 2f).coerceIn(0f, 1f), { s.setF("sample_pan", it, it * 2f - 1f) },
                        VC.accent, "sample_pan", panText(pan),
                    )
                    KnobWithValue(
                        "LEVEL", level, { s.setF("sample_level", it) }, VC.gold, "sample_level", levelText(level),
                    )
                }

                // ── Toggles: NOISE · ONE-SHOT · KEYTRACK · RANDOM ──────────
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
                    val noiseOn = s.b("sample_on")
                    val loop = s.b("sample_loop", true)
                    val keytrack = s.b("sample_keytrack", true)
                    val randomPhase = s.b("sample_random_phase", false)
                    NoiseToggle(if (noiseOn) "NOISE ON" else "NOISE OFF", noiseOn, Modifier.weight(1f)) { s.setB("sample_on", !noiseOn) }
                    NoiseToggle("ONE-SHOT", !loop, Modifier.weight(1f)) { s.setB("sample_loop", !loop) }
                    NoiseToggle("KEYTRACK", keytrack, Modifier.weight(1f)) { s.setB("sample_keytrack", !keytrack) }
                    NoiseToggle("RANDOM", randomPhase, Modifier.weight(1f)) { s.setB("sample_random_phase", !randomPhase) }
                }

                // ── Ruteo: F1 · F2 · F1+2 · DIRECT OUT ─────────────────────
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
                    val dest = s.i("sample_destination", 0)
                    Txt("ROUTE", 8f, VC.labelText, FontWeight.Bold)
                    listOf("F1" to 0, "F2" to 1, "F1+2" to 2).forEach { (label, route) ->
                        Chip(label, dest == route, VC.accent, Modifier.weight(1f), size = 8f) {
                            lastRoute = route
                            s.setI("sample_destination", route)
                        }
                    }
                    NoiseToggle("DIRECT OUT", dest == 4, Modifier.weight(1.6f)) {
                        if (dest == 4) {
                            s.setI("sample_destination", lastRoute)
                        } else {
                            lastRoute = dest
                            s.setI("sample_destination", 4)
                        }
                    }
                }
                Txt(if (busy) "LOADING…" else status, 8f, VC.labelText, FontWeight.Medium)
            }
        }
    }
}

private fun panText(pan: Float): String {
    val p = (pan.coerceIn(-1f, 1f) * 100f).roundToInt()
    return when {
        p == 0 -> "C"
        p < 0 -> "L ${-p}"
        else -> "R $p"
    }
}

private fun levelText(level: Float): String =
    if (level <= 0.0001f) "-inf dB"
    else String.format(java.util.Locale.US, "%.1f dB", 20f * log10(level))

@Composable
private fun KnobWithValue(
    label: String,
    norm: Float,
    onChange: (Float) -> Unit,
    color: Color,
    modDest: String,
    valueText: String,
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        VitalKnob(label, norm, onChange, size = 42.dp, color = color, modDestination = modDest, showsValue = false)
        Txt(valueText, 8f, VC.bodyText, FontWeight.Medium)
    }
}

@Composable
private fun NoiseToggle(label: String, selected: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Chip(label, selected, VC.accent, modifier, size = 7.5f, padH = 4.dp, padV = 6.dp, onClick = onClick)
}
