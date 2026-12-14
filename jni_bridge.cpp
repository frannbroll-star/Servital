// SPDX-License-Identifier: GPL-3.0-or-later
//
// Copyright 2013-2019 Matt Tytel — autor original de Vital (https://github.com/mtytel/vital).
// Copyright (C) Los autores de Vital / Vial (fork no oficial de mtytel/vital), licenciados bajo GPLv3.
//
// Este programa es software libre: puede redistribuirlo y/o modificarlo bajo los términos de la
// Licencia Pública General de GNU publicada por la Free Software Foundation, ya sea la versión 3
// de la Licencia o (a su elección) cualquier versión posterior.
//
// Este programa se distribuye con la esperanza de que sea útil, pero SIN NINGUNA GARANTÍA; ni
// siquiera la garantía implícita de COMERCIABILIDAD o IDONEIDAD PARA UN PROPÓSITO PARTICULAR.
// Consulte la Licencia Pública General de GNU para más detalles.
//
// Debería haber recibido una copia de la Licencia Pública General de GNU junto con este programa
// (archivo LICENSE). Si no, consulte <https://www.gnu.org/licenses/>.
//
// Servital no está afiliado ni respaldado por Vital Audio ni por Matt Tytel.
//
//  jni_bridge.cpp
//  Servital (Android) — basado en Vital / Vial
//
//  Port 1:1 de Engine/VitalEngineWrapper.mm (ObjC++) a C++/JNI + Oboe.
//  Kotlin: package com.vitalsynth, object/class VitalEngineWrapper (métodos `external`).
//

#include <jni.h>
#include <android/log.h>
#include <oboe/Oboe.h>

// Vital synthesis headers (idénticos a VitalEngineWrapper.mm)
#include "sound_engine.h"
#include "tuning.h"
#include "wavetable.h"
#include "wave_frame.h"
#include "synth_parameters.h"
#include "synth_constants.h"
#include "synth_types.h"
#include "modulation_connection_processor.h"
#include "value.h"
#include "sample_source.h"
#include "line_generator.h"
#include "json/json.h"

#include <unistd.h>
#include <strings.h>
#include <mutex>
#include <string>
#include <map>
#include <set>
#include <vector>
#include <complex>
#include <cmath>
#include <algorithm>
#include <utility>
#include <cstring>
#include <cstdint>
#include <atomic>
#include <memory>
#include <thread>
#include <chrono>
#include <cstdlib>
#if defined(__SSE__)
#include <xmmintrin.h>
#endif

#define LOG_TAG "VitalJNI"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  LOG_TAG, __VA_ARGS__)

// poly_float::kSize is 4; stereo is indices 0 (L) and 1 (R)
static constexpr int kPolySize = vital::poly_float::kSize;
static constexpr int kDisplaySamples = 256;  // samples per display frame

using FrameList = std::vector<std::vector<float>>;

/// Flush-to-zero mientras dura el DSP: las colas de filtros/envolventes generan
/// denormales que disparan el consumo de CPU.
class ScopedNoDenormals {
public:
#if defined(__aarch64__)
    ScopedNoDenormals() {
        __asm__ __volatile__("mrs %0, fpcr" : "=r"(saved_));
        const uint64_t flushed = saved_ | (1ull << 24);
        __asm__ __volatile__("msr fpcr, %0" : : "r"(flushed));
    }
    ~ScopedNoDenormals() { __asm__ __volatile__("msr fpcr, %0" : : "r"(saved_)); }
private:
    uint64_t saved_ = 0;
#elif defined(__SSE__)
    ScopedNoDenormals() : saved_(_mm_getcsr()) { _mm_setcsr(saved_ | 0x8040u); }
    ~ScopedNoDenormals() { _mm_setcsr(saved_); }
private:
    unsigned int saved_;
#else
    ScopedNoDenormals() {}
#endif
};

/// Canal MIDI 1..16 (Kotlin) -> 0..15 (motor).
static int vitalChannel(int channel) { return std::max(0, std::min(15, channel - 1)); }

/// Capture display frames from raw float samples (256 pts per kWaveformSize block).
static FrameList vitalCaptureDisplayFrames(const float *samples, int count) {
    const int kSize = vital::WaveFrame::kWaveformSize;
    int numFrames = std::max(1, count / kSize);
    numFrames = std::min(numFrames, vital::kNumOscillatorWaveFrames);
    FrameList arr;
    arr.reserve(numFrames);
    for (int f = 0; f < numFrames; ++f) {
        std::vector<float> disp(kDisplaySamples);
        for (int i = 0; i < kDisplaySamples; ++i) {
            int si = f * kSize + i * kSize / kDisplaySamples;
            disp[i] = (si < count) ? samples[si] : 0.0f;
        }
        arr.push_back(std::move(disp));
    }
    return arr;
}

// ─── Preset / sampler / tune helpers ─────────────────────────────────────────

/// Parse a .vital file (or a bare `settings` object) and return its settings.
static bool vitalParsePresetSettings(const char *data, size_t length, json &settings) {
    if (!data || length == 0) return false;
    try {
        std::string s(data, length);
        json root = json::parse(s);
        if (!root.is_object()) return false;
        auto it = root.find("settings");
        if (it != root.end() && it->is_object())
            settings = std::move(*it);
        else
            settings = std::move(root);
        return true;
    } catch (...) {
        return false;
    }
}

static bool vitalJsonHasKey(json &obj, const std::string &key) {
    return obj.count(key) > 0;
}

static float vitalJsonFloat(json &obj, const std::string &key, float fallback) {
    auto it = obj.find(key);
    if (it == obj.end() || !it->is_number()) return fallback;
    return it->get<float>();
}

static const char *vitalTuneParamName(int oscIndex) {
    static const char *kNames[3] = { "osc_1_tune", "osc_2_tune", "osc_3_tune" };
    return (oscIndex >= 0 && oscIndex < 3) ? kNames[oscIndex] : nullptr;
}

/// Single point of contact with vital::Sample's loading API.
static bool vitalLoadSampleIntoEngine(vital::SoundEngine *engine,
                                      const float *samples, int count,
                                      int sourceSampleRate) {
    vital::Sample *sample = engine->getSample();
    if (!sample) return false;
    sample->loadSample(samples, count, sourceSampleRate);
    return true;
}

/// Decode a Base64 string to raw bytes.
static std::vector<uint8_t> vitalBase64Decode(const std::string &s) {
    static const int8_t kLUT[256] = {
        -1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,
        -1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,
        -1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,62,-1,-1,-1,63,
        52,53,54,55,56,57,58,59,60,61,-1,-1,-1,-1,-1,-1,
        -1, 0, 1, 2, 3, 4, 5, 6, 7, 8, 9,10,11,12,13,14,
        15,16,17,18,19,20,21,22,23,24,25,-1,-1,-1,-1,-1,
        -1,26,27,28,29,30,31,32,33,34,35,36,37,38,39,40,
        41,42,43,44,45,46,47,48,49,50,51,-1,-1,-1,-1,-1,
        -1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,
        -1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,
        -1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,
        -1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,
        -1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,
        -1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,
        -1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,
        -1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,
    };
    std::vector<uint8_t> out;
    out.reserve(s.size() * 3 / 4);
    int val = 0, bits = -8;
    for (unsigned char c : s) {
        if (c == '=') break;
        int v = kLUT[c];
        if (v < 0) continue;
        val = (val << 6) | v;
        bits += 6;
        if (bits >= 0) { out.push_back((val >> bits) & 0xFF); bits -= 8; }
    }
    return out;
}

/// Peak-to-peak span of a frame, measured like WavetableCreator::render (zero included).
static float vitalFrameSpan(const vital::WaveFrame &frame) {
    float maxValue = 0.0f;
    float minValue = 0.0f;
    for (int i = 0; i < vital::WaveFrame::kWaveformSize; ++i) {
        maxValue = std::max(frame.time_domain[i], maxValue);
        minValue = std::min(frame.time_domain[i], minValue);
    }
    return maxValue - minValue;
}

/// True DC removal. WaveFrame::removedDc() reads frequency_domain[0].imag(), which is
/// the DC bin only in the Apple vDSP packed layout; with the kissfft transform used on
/// Android that value is always 0, so removedDc() leaves the time-domain DC in place
/// (an offset in an FM modulator, scaled by the changing depth, bends the pitch).
/// Subtracting the real mean gives the intended result on every platform.
static void vitalRemoveDcBuffer(float *buf, int n) {
    double sum = 0.0;
    for (int i = 0; i < n; ++i) sum += buf[i];
    const float mean = (float)(sum / n);
    for (int i = 0; i < n; ++i) buf[i] -= mean;
}

/// Load float samples into a Wavetable by slicing into kWaveformSize frames.
/// Normalizes like WavetableCreator::render / postRender; the default flags are
/// those of WavetableCreator::clear().
static bool vitalLoadFrames(vital::Wavetable *wt, const float *samples, int count,
                            bool removeAllDc = true, bool fullNormalize = true) {
    const int kSize = vital::WaveFrame::kWaveformSize;
    int numFrames = std::max(1, count / kSize);
    numFrames = std::min(numFrames, vital::kNumOscillatorWaveFrames);
    wt->setNumFrames(numFrames);
    vital::WaveFrame frame;
    float maxSpan = 0.0f;
    for (int f = 0; f < numFrames; ++f) {
        float buf[kSize] = {};
        int start = f * kSize;
        int avail = std::min(kSize, count - start);
        if (avail > 0) std::copy(samples + start, samples + start + avail, buf);
        if (removeAllDc)
            vitalRemoveDcBuffer(buf, kSize);
        frame.loadTimeDomain(buf);   // loadTimeDomain calls toFrequencyDomain internally
        if (removeAllDc)
            frame.removedDc();
        maxSpan = std::max(vitalFrameSpan(frame), maxSpan);
        wt->loadWaveFrame(&frame, f);
    }
    wt->postProcess(fullNormalize ? maxSpan : 0.0f);
    wt->markUsed();
    return true;
}

/// Number of OTHER audio-rate connections that share `source` (mirrors
/// SynthBase::createModulationChange).
static int vitalCountOtherAudioRateConnections(vital::ModulationConnectionBank &bank,
                                               const std::string &source,
                                               const std::string &destination) {
    int count = 0;
    for (int i = 0; i < vital::kMaxModulationConnections; ++i) {
        vital::ModulationConnection *other = bank.atIndex(i);
        if (other->source_name == source &&
            other->destination_name != destination &&
            !other->modulation_processor->isControlRate())
            ++count;
    }
    return count;
}

// ═════════════════════════════════════════════════════════════════════════════
//  VitalCore  —  equivalente C++ de @interface VitalEngineWrapper
// ═════════════════════════════════════════════════════════════════════════════

class VitalCore {
public:
    vital::SoundEngine *_engine = nullptr;
    Tuning              _tuning;
    vital::control_map  _controls;
    std::mutex          _lock;
    // Serializa las ediciones de wavetables entre hilos de control. El hilo de
    // audio nunca lo toma. Orden de adquisición: _editLock -> _lock.
    std::mutex          _editLock;
    int                 _sampleRate = 48000;
    // Active modulation connections: (source, destination) → ModulationConnection*
    std::map<std::pair<std::string, std::string>, vital::ModulationConnection *> _modConnections;
    // Conexiones cuya potencia fijó el usuario/preset de forma explícita: no se tocan con la curva automática env -> FM.
    std::set<std::pair<std::string, std::string>> _powerExplicit;
    // Conexiones de la MATRIX con INVERT activo (SerumBridge.matrixSetInvert): el motor recibe el monto con el signo cambiado.
    std::set<std::pair<std::string, std::string>> _invertConns;
    // Calibración del editor de LFO (SerumBridge.lfoCalibration): se mide una sola vez contra el motor.
    std::mutex          _lfoCalibLock;
    bool                _lfoCalibDone = false;
    float               _lfoCalib[2] = { 1.0f, 1.0f };
    // modulation_N_power (rango Vital ±10) que Serum aplica a env -> FM.
    static constexpr float kFmEnvPower = -2.0f;
    // Cached display frames (256 float32 samples per frame) per oscillator
    FrameList _displayFrames[3];

    explicit VitalCore(double sampleRate) {
        _sampleRate = (int)sampleRate;

        // SoundEngine::SoundEngine() calls init() internally
        _engine = new vital::SoundEngine();
        _engine->setTuning(&_tuning);
        _engine->setSampleRate(_sampleRate);

        // Build parameter map once
        _controls = _engine->getControls();

        _applyInitSettings();

        loadDefaultWavetables();

        // Apply the default "oversampling" control (2x) like the desktop build does.
        _engine->checkOversampling();
    }

    ~VitalCore() {
        delete _engine;
    }

    // ─── Private helper ──────────────────────────────────────────────────────
    void _setRaw(const char *name, float v) {
        auto it = _controls.find(std::string(name));
        if (it != _controls.end())
            it->second->set(vital::poly_float(v));
    }

    /// Ajustes propios del patch Init (arranque y botón INIT).
    void _applyInitSettings() {
        // Enable filter 1 (defaults to off)
        _setRaw("filter_1_on", 1.0f);

        // Keep filter 2 OFF at init and set default routing: all oscillators → filter 1
        _setRaw("filter_2_on",         0.0f);
        _setRaw("filter_1_osc1_input", 1.0f);
        _setRaw("filter_1_osc2_input", 1.0f);
        _setRaw("filter_1_osc3_input", 1.0f);
        _setRaw("filter_2_osc1_input", 0.0f);
        _setRaw("filter_2_osc2_input", 0.0f);
        _setRaw("filter_2_osc3_input", 0.0f);
        // Osc destinations: 0=Filter1, 1=Filter2, 2=Filter1+2, 3=Effects, 4=Direct Out
        _setRaw("osc_1_destination", 0.0f);
        _setRaw("osc_2_destination", 0.0f);
        _setRaw("osc_3_destination", 0.0f);

        // Disable all FX (they're off by default but be explicit)
        _setRaw("reverb_on",       0.0f);
        _setRaw("delay_on",        0.0f);
        _setRaw("chorus_on",       0.0f);
        _setRaw("compressor_on",   0.0f);
        _setRaw("distortion_on",   0.0f);
        _setRaw("phaser_on",       0.0f);
        _setRaw("flanger_on",      0.0f);
        _setRaw("eq_on",           0.0f);   // el control de Vital es "eq_on" ("equalizer_on" no existe)
        _setRaw("filter_fx_on",    0.0f);
        _setRaw("pitch_bend_range", 2.0f);

        // Anti-click & linear envelope defaults (Serum 2 / mapping.py lines 44-48 & 691)
        _setRaw("env_1_attack",        0.26591f);
        _setRaw("env_1_attack_power",  3.0f);
        _setRaw("env_1_decay_power",   2.0f);
        _setRaw("env_1_release_power", 2.0f);
        _setRaw("env_2_attack",        0.26591f);
        _setRaw("env_3_attack",        0.26591f);
        _setRaw("env_4_attack",        0.26591f);
        _setRaw("env_5_attack",        0.26591f);
        _setRaw("env_6_attack",        0.26591f);

        // Envolventes de modulación (ENV 2…6): attack, decay y release lineales (0.0), igual que mapping.py env_power.
        // La curva -2.0 de Serum para env -> FM NO vive en la envolvente: se aplica por conexión (ver kFmEnvPower).
        // ENV 1 (amplitud) conserva su propio valor, sembrado arriba.
        for (int e = 2; e <= vital::kNumEnvelopes; ++e) {
            const std::string p = "env_" + std::to_string(e) + "_";
            _setRaw((p + "attack_power").c_str(),  0.0f);
            _setRaw((p + "decay_power").c_str(),   0.0f);
            _setRaw((p + "release_power").c_str(), 0.0f);
        }
        // Decay que dibuja VoiceCards.kt (knob 0.42). Release queda en el default de Vital (90 ms).
        for (int e = 1; e <= vital::kNumEnvelopes; ++e)
            _setRaw(("env_" + std::to_string(e) + "_decay").c_str(), 0.80417f);

        // Sampler al filtro 1 y LFO SMOOTH apagado, como los muestra VoiceCards.kt.
        _setRaw("sample_destination", 0.0f);
        for (int l = 1; l <= vital::kNumLfos; ++l)
            _setRaw(("lfo_" + std::to_string(l) + "_smooth_mode").c_str(), 0.0f);

        // Estado inicial que dibuja VoiceCards.kt (FilterSection / OscillatorSection). El motor no lo
        // sembraba: arrancaba (y tras INIT quedaba) con los defaults de Vital mientras los knobs
        // mostraban otra cosa. Cutoff 0.75 → nota MIDI 102.48 (8 Hz…22.05 kHz log), res 10 %,
        // detune 0.25 × 10 y warp AMT 0 (mapping.py: 10 × UniDet, warp "Off" = 0).
        for (int f = 1; f <= 2; ++f) {
            const std::string p = "filter_" + std::to_string(f) + "_";
            _setRaw((p + "cutoff").c_str(),    102.48f);
            _setRaw((p + "resonance").c_str(), 0.10f);
        }
        for (int o = 1; o <= 3; ++o) {
            const std::string p = "osc_" + std::to_string(o) + "_";
            _setRaw((p + "unison_detune").c_str(),     2.5f);
            _setRaw((p + "distortion_amount").c_str(), 0.0f);
        }
    }

    /// Devuelve el motor al estado de arranque: sin modulaciones, parámetros por
    /// defecto, LFOs y wavetables iniciales (como SynthBase::initEngine).
    void resetToInit() {
        {
            std::lock_guard<std::mutex> lock(_lock);
            _engine->allSoundsOff();
            while (!_modConnections.empty()) {
                const auto key = _modConnections.begin()->first;
                _disconnectLocked(key.first, key.second);
            }
            for (auto &control : _controls) {
                const float value = (float)vital::Parameters::getDetails(control.first).default_value;
                control.second->set(vital::poly_float(value));
            }
            for (int i = 0; i < vital::kNumLfos; ++i) {
                if (LineGenerator *src = _lfoSource(i)) {
                    src->initTriangle();
                    src->render();
                }
            }
            _applyInitSettings();
            _engine->checkOversampling();
            // Sampler de fábrica (como SynthBase::initEngine): si no, tras INIT quedaba el ruido/sample
            // anterior, también como modulador de FM <- SMP, sin que la pantalla lo mostrara.
            if (vital::Sample *sample = _engine->getSample())
                sample->init();
        }
        loadDefaultWavetables();
        std::lock_guard<std::mutex> edit(_editLock);
        for (auto &frames : _displayFrames)
            frames.clear();
    }

    // ─── Public API ──────────────────────────────────────────────────────────

    void loadDefaultWavetables() {
        std::lock_guard<std::mutex> edit(_editLock);
        const vital::PredefinedWaveFrames::Shape shapes[3] = {
            vital::PredefinedWaveFrames::kSaw,
            vital::PredefinedWaveFrames::kSaw,
            vital::PredefinedWaveFrames::kSaw
        };
        for (int i = 0; i < vital::kNumOscillators; ++i) {
            vital::Wavetable *wt = _engine->getWavetable(i);
            if (!wt) continue;
            const vital::WaveFrame *frame =
                vital::PredefinedWaveFrames::getWaveFrame(shapes[i]);
            wt->setNumFrames(1);
            vital::WaveFrame initFrame;
            initFrame.copy(frame);
            initFrame.removedDc();
            wt->loadWaveFrame(&initFrame, 0);
            wt->setName("Init");
            wt->postProcess(vitalFrameSpan(initFrame));
            wt->markUsed();
            // _displayFrames[i] stays empty — predefined waveforms are drawn by the UI.
        }
    }

    /// Carga una forma base en la tabla del oscilador: 0 SAW · 1 SIN · 2 TRI · 3 SQ (mismo orden que la UI).
    /// Misma secuencia que loadDefaultWavetables (tabla de 1 frame, sin DC, postProcess con su span).
    bool setBaseShape(int oscIndex, int shape) {
        static const vital::PredefinedWaveFrames::Shape kShapes[4] = {
            vital::PredefinedWaveFrames::kSaw,
            vital::PredefinedWaveFrames::kSin,
            vital::PredefinedWaveFrames::kTriangle,
            vital::PredefinedWaveFrames::kSquare
        };
        static const char *kNames[4] = { "Saw", "Sin", "Triangle", "Square" };
        if (oscIndex < 0 || oscIndex >= vital::kNumOscillators) return false;
        if (shape < 0 || shape > 3) return false;
        std::lock_guard<std::mutex> edit(_editLock);
        vital::Wavetable *wt = _engine->getWavetable(oscIndex);
        if (!wt) return false;
        const vital::WaveFrame *src = vital::PredefinedWaveFrames::getWaveFrame(kShapes[shape]);
        if (!src) return false;
        wt->setNumFrames(1);
        vital::WaveFrame frame;
        frame.copy(src);
        frame.removedDc();
        wt->loadWaveFrame(&frame, 0);
        wt->setName(kNames[shape]);
        wt->postProcess(vitalFrameSpan(frame));
        wt->markUsed();
        std::lock_guard<std::mutex> lock(_lock);
        _displayFrames[oscIndex].clear();   // las formas base las dibuja la UI / fetchTable
        _refreshOscillatorWavetable(oscIndex);
        return true;
    }

    /// engine.process(64): primer pase de DSP antes de arrancar Oboe para que
    /// la primera tecla suene.
    void warmUp() {
        std::lock_guard<std::mutex> lock(_lock);
        const ScopedNoDenormals noDenormals;
        _engine->process(64);
    }

    void noteOn(int note, float velocity, int channel) {
        std::lock_guard<std::mutex> lock(_lock);
        _engine->noteOn(note, velocity, 0, vitalChannel(channel));
    }

    void noteOff(int note, float lift, int channel) {
        std::lock_guard<std::mutex> lock(_lock);
        _engine->noteOff(note, lift, 0, vitalChannel(channel));
    }

    void allNotesOff() {
        std::lock_guard<std::mutex> lock(_lock);
        _engine->allNotesOff(0);
        _engine->allSoundsOff();
    }

    void setPitchWheel(float value, int channel) {
        std::lock_guard<std::mutex> lock(_lock);
        _engine->setPitchWheel(value, vitalChannel(channel));
    }

    void setModWheel(float value, int /*channel*/) {
        std::lock_guard<std::mutex> lock(_lock);
        _engine->setModWheelAllChannels(value);
    }

    void render(float *left, float *right, int numFrames) {
        // Reintento acotado: los cambios de control retienen _lock unos microsegundos
        // y un único try_lock fallido dejaba un hueco audible. Nunca bloquea.
        bool locked = _lock.try_lock();
        for (int attempt = 0; !locked && attempt < 64; ++attempt) {
            std::this_thread::yield();
            locked = _lock.try_lock();
        }
        if (!locked) {
            memset(left,  0, numFrames * sizeof(float));
            memset(right, 0, numFrames * sizeof(float));
            return;
        }

        const ScopedNoDenormals noDenormals;
        const int kChunk = vital::kMaxBufferSize; // 128
        int offset = 0;

        while (offset < numFrames) {
            int block = std::min(kChunk, numFrames - offset);
            _engine->process(block);

            const float *buf = reinterpret_cast<const float *>(_engine->output(0)->buffer);
            for (int i = 0; i < block; ++i) {
                left [offset + i] = buf[i * kPolySize + 0];
                right[offset + i] = buf[i * kPolySize + 1];
            }
            offset += block;
        }

        _lock.unlock();
    }

    void setParameter(const std::string &name, float value) {
        if (!std::isfinite(value)) return;   // un NaN deja filtros/FX mudos
        // "osc_N_base_shape" (N = 1..3) no es un control de Vital: carga la forma base
        // (0 SAW · 1 SIN · 2 TRI · 3 SQ) como tabla de 1 frame en el oscilador N. Se atiende ANTES de
        // tomar _lock (setBaseShape toma _editLock y luego _lock, el orden de adquisición habitual).
        {
            int baseOsc = -1;
            if (name.size() == 16 && name.compare(0, 4, "osc_") == 0 &&
                name.compare(5, 11, "_base_shape") == 0 && name[4] >= '1' && name[4] <= '3')
                baseOsc = name[4] - '1';
            if (baseOsc >= 0) {
                setBaseShape(baseOsc, (int)std::lround(value));
                return;
            }
        }
        std::lock_guard<std::mutex> lock(_lock);
        _setRaw(name.c_str(), value);
        if (name == "oversampling")
            _engine->checkOversampling();
        // Cambió el tipo de distorsión de un OSC: env -> FM entra/sale de la curva -2.0.
        if (name.size() == 21 && name.compare(0, 4, "osc_") == 0 &&
            name.compare(5, 16, "_distortion_type") == 0)
            _refreshFmEnvPowersLocked();
    }

    void checkOversampling() {
        std::lock_guard<std::mutex> lock(_lock);
        _engine->checkOversampling();
    }

    float getParameter(const std::string &name) {
        auto it = _controls.find(name);
        if (it != _controls.end())
            return it->second->value();
        return 0.0f;
    }

    std::vector<std::string> allParameterNames() {
        std::vector<std::string> names;
        names.reserve(_controls.size());
        for (const auto &entry : _controls)
            names.push_back(entry.first);
        return names;
    }

    // ─── Oscillator TUNE ─────────────────────────────────────────────────────

    float tuneForOscillator(int oscIndex) {
        const char *name = vitalTuneParamName(oscIndex);
        if (!name) return 0.0f;
        auto it = _controls.find(std::string(name));
        if (it == _controls.end()) return 0.0f;
        return (float)it->second->value();
    }

    void setTune(float tune, int oscIndex) {
        const char *name = vitalTuneParamName(oscIndex);
        if (!name || !std::isfinite(tune)) return;
        const std::string key(name);
        const auto &details = vital::Parameters::getDetails(key);
        float v = std::max((float)details.min, std::min((float)details.max, tune));
        std::lock_guard<std::mutex> lock(_lock);
        _setRaw(name, v);
    }

    // ─── Wavetable loading ───────────────────────────────────────────────────

    bool loadWavetableFromJSON(const std::string &jsonStr, int oscIndex) {
        std::lock_guard<std::mutex> edit(_editLock);
        if (oscIndex < 0 || oscIndex >= vital::kNumOscillators) return false;
        if (jsonStr.empty()) return false;
        try {
            json j = json::parse(jsonStr);
            vital::Wavetable *wt = _engine->getWavetable(oscIndex);
            if (!wt) return false;

            std::string tableName = "Wavetable";
            if (j.count("name") && j["name"].is_string())
                tableName = j["name"].get<std::string>();

            // Walk groups → components looking for an "audio_file" Base64 payload.
            for (auto &group : j.value("groups", json::array())) {
                for (auto &comp : group.value("components", json::array())) {
                    if (!comp.count("audio_file")) continue;
                    std::string b64 = comp["audio_file"].get<std::string>();
                    auto raw = vitalBase64Decode(b64);
                    if (raw.size() < 2) continue;

                    // Vital stores 16-bit signed little-endian PCM in audio_file.
                    int numSamples = (int)(raw.size() / 2);
                    std::vector<float> floats(numSamples);
                    for (int i = 0; i < numSamples; ++i) {
                        int16_t s = (int16_t)(raw[2 * i] | (raw[2 * i + 1] << 8));
                        floats[i] = s / 32768.0f;
                    }

                    // FFT work WITHOUT holding _lock (markUsed() publishes atomically).
                    // Same flags and defaults as WavetableCreator::jsonToState.
                    bool ok = vitalLoadFrames(wt, floats.data(), numSamples,
                                              j.value("remove_all_dc", true),
                                              j.value("full_normalize", false));
                    if (ok) {
                        wt->setName(tableName);
                        FrameList frames = vitalCaptureDisplayFrames(floats.data(), numSamples);
                        // Brief lock only for bookkeeping
                        std::lock_guard<std::mutex> lock(_lock);
                        _displayFrames[oscIndex] = std::move(frames);
                        _refreshOscillatorWavetable(oscIndex);
                    }
                    return ok;
                }
            }
            return false;
        } catch (...) {
            return false;
        }
    }

    /// Force the oscillator to re-read its wavetable by nudging the wave_frame parameter.
    void _refreshOscillatorWavetable(int oscIndex) {
        static const char *kFrameParams[3] = {
            "osc_1_wave_frame", "osc_2_wave_frame", "osc_3_wave_frame"
        };
        if (oscIndex < 0 || oscIndex >= 3) return;
        auto it = _controls.find(std::string(kFrameParams[oscIndex]));
        if (it == _controls.end()) return;
        vital::poly_float cur = it->second->value();
        it->second->set(cur);
    }

    bool loadWavetableFromSamples(const float *samples, int sampleCount, int /*sampleRate*/, int oscIndex) {
        std::lock_guard<std::mutex> edit(_editLock);
        if (oscIndex < 0 || oscIndex >= vital::kNumOscillators) return false;
        if (!samples || sampleCount <= 0) return false;
        vital::Wavetable *wt = _engine->getWavetable(oscIndex);
        if (!wt) return false;

        bool ok = vitalLoadFrames(wt, samples, sampleCount);
        if (ok) {
            FrameList frames = vitalCaptureDisplayFrames(samples, sampleCount);
            std::lock_guard<std::mutex> lock(_lock);
            _displayFrames[oscIndex] = std::move(frames);
            _refreshOscillatorWavetable(oscIndex);
        }
        return ok;
    }

    std::string wavetableNameForOscillator(int oscIndex) {
        std::lock_guard<std::mutex> edit(_editLock);
        if (oscIndex < 0 || oscIndex >= vital::kNumOscillators) return "";
        vital::Wavetable *wt = _engine->getWavetable(oscIndex);
        if (!wt) return "";
        return wt->getName();
    }

    void setWavetableName(const std::string &name, int oscIndex) {
        std::lock_guard<std::mutex> edit(_editLock);
        if (oscIndex < 0 || oscIndex >= vital::kNumOscillators) return;
        vital::Wavetable *wt = _engine->getWavetable(oscIndex);
        if (!wt) return;
        wt->setName(name);
    }

    FrameList getDisplayFrames(int oscIndex) {
        if (oscIndex < 0 || oscIndex >= vital::kNumOscillators) return {};
        std::lock_guard<std::mutex> edit(_editLock);
        return _displayFrames[oscIndex];
    }

    // ─── Modulation routing ──────────────────────────────────────────────────

    // ─── Curva automática env -> FM (Serum) ──────────────────────────────────
    // Una conexión env_1…env_6 -> osc_N_distortion_amount con el oscilador en FM (tipo 7; en OSC 3 también el 8)
    // recibe modulation_{slot}_power = -2.0 en el motor. La envolvente y la UI siguen en 0.0 (lineal).

    /// 1…3 si `dst` es osc_N_distortion_amount; 0 en otro caso.
    static int _oscOfDistortionAmount(const std::string &dst) {
        if (dst.size() == 23 && dst.compare(0, 4, "osc_") == 0 &&
            dst.compare(5, 18, "_distortion_amount") == 0 && dst[4] >= '1' && dst[4] <= '3')
            return dst[4] - '0';
        return 0;
    }

    static bool _isEnvSource(const std::string &src) {
        return src.size() == 5 && src.compare(0, 4, "env_") == 0 && src[4] >= '1' && src[4] <= '6';
    }

    /// Requiere _lock (lee el control de tipo de distorsión).
    bool _oscIsFm(int osc) {
        auto it = _controls.find("osc_" + std::to_string(osc) + "_distortion_type");
        if (it == _controls.end()) return false;
        const int type = (int)std::lround((double)it->second->value());
        return type == 7 || (osc == 3 && type == 8);   // OSC 3: tipo 8 = FM <- OSC 2 (curveDistType en VoiceCards.kt)
    }

    /// env -> distortion_amount (sea FM o no): candidatas a la curva automática.
    bool _isEnvToDistortion(const std::string &src, const std::string &dst) {
        return _isEnvSource(src) && _oscOfDistortionAmount(dst) != 0;
    }

    /// Requiere _lock. Fija -2.0 si la conexión es env -> FM y 0.0 si dejó de serlo; respeta la potencia explícita.
    void _applyFmEnvPowerLocked(const std::string &src, const std::string &dst) {
        if (!_isEnvToDistortion(src, dst)) return;
        const auto key = std::make_pair(src, dst);
        if (_powerExplicit.count(key)) return;
        auto *c = _modConnectionLocked(src, dst);
        if (!c) return;
        const std::string name = "modulation_" + std::to_string(c->modulation_processor->index() + 1) + "_power";
        _setRaw(name.c_str(), _oscIsFm(_oscOfDistortionAmount(dst)) ? kFmEnvPower : 0.0f);
    }

    /// Requiere _lock. Reevalúa todas las conexiones (p. ej. al cambiar osc_N_distortion_type).
    void _refreshFmEnvPowersLocked() {
        for (const auto &entry : _modConnections)
            _applyFmEnvPowerLocked(entry.first.first, entry.first.second);
    }

    bool connectModulation(const std::string &src, const std::string &dst, float amount) {
        std::lock_guard<std::mutex> lock(_lock);
        auto key = std::make_pair(src, dst);
        vital::ModulationConnectionBank &bank = _engine->getModulationBank();

        // Reuse a connection already present in Vital's bank before creating a new slot.
        for (int i = 0; i < vital::kMaxModulationConnections; ++i) {
            vital::ModulationConnection *c = bank.atIndex(i);
            if (c && c->source_name == src && c->destination_name == dst) {
                c->modulation_processor->setBaseValue(amount);
                _modConnections[key] = c;
                _applyFmEnvPowerLocked(src, dst);
                return true;
            }
        }

        // Validate BEFORE touching the bank.
        vital::modulation_change change;
        change.source                 = _engine->getModulationSource(src);
        change.mono_destination       = _engine->getMonoModulationDestination(dst);
        change.mono_modulation_switch = _engine->getMonoModulationSwitch(dst);
        if (!change.source || !change.mono_destination || !change.mono_modulation_switch)
            return false;

        vital::ModulationConnection *connection = bank.createConnection(src, dst);
        if (!connection) return false;   // bank full

        change.poly_modulation_switch = _engine->getPolyModulationSwitch(dst);
        change.poly_destination       = _engine->getPolyModulationDestination(dst);
        change.destination_scale      = vital::Parameters::getParameterRange(dst);
        change.modulation_processor   = connection->modulation_processor.get();
        change.disconnecting          = false;

        // Same guard as SynthBase::isInvalidConnection: release the slot and bail.
        if (change.poly_destination &&
            change.poly_destination->router() == change.modulation_processor) {
            connection->source_name.clear();
            connection->destination_name.clear();
            return false;
        }

        change.num_audio_rate = vitalCountOtherAudioRateConnections(bank, src, dst);
        change.modulation_processor->setBaseValue(amount);
        change.modulation_processor->setBipolar(
            vital::ModulationConnection::isModulationSourceDefaultBipolar(src));
        _engine->connectModulation(change);
        _modConnections[key] = connection;
        _applyFmEnvPowerLocked(src, dst);
        return true;
    }

    vital::ModulationConnection *_modConnectionLocked(const std::string &source,
                                                      const std::string &destination) {
        auto key = std::make_pair(source, destination);
        auto it = _modConnections.find(key);
        return (it == _modConnections.end()) ? nullptr : it->second;
    }

    void setModulationAmount(float amount, const std::string &source, const std::string &destination) {
        if (!std::isfinite(amount)) return;
        std::lock_guard<std::mutex> lock(_lock);
        vital::ModulationConnectionBank &bank = _engine->getModulationBank();
        vital::ModulationConnection *connection = _modConnectionLocked(source, destination);

        if (!connection) {
            for (int i = 0; i < vital::kMaxModulationConnections; ++i) {
                vital::ModulationConnection *candidate = bank.atIndex(i);
                if (candidate && candidate->source_name == source &&
                    candidate->destination_name == destination) {
                    connection = candidate;
                    break;
                }
            }
        }

        if (!connection) {
            vital::modulation_change change;
            change.source                 = _engine->getModulationSource(source);
            change.mono_destination       = _engine->getMonoModulationDestination(destination);
            change.mono_modulation_switch = _engine->getMonoModulationSwitch(destination);
            if (!change.source || !change.mono_destination || !change.mono_modulation_switch)
                return;

            connection = bank.createConnection(source, destination);
            if (!connection) return;

            change.poly_modulation_switch = _engine->getPolyModulationSwitch(destination);
            change.poly_destination       = _engine->getPolyModulationDestination(destination);
            change.destination_scale      = vital::Parameters::getParameterRange(destination);
            change.modulation_processor   = connection->modulation_processor.get();
            change.disconnecting          = false;

            if (change.poly_destination &&
                change.poly_destination->router() == change.modulation_processor) {
                connection->source_name.clear();
                connection->destination_name.clear();
                return;
            }

            change.num_audio_rate = vitalCountOtherAudioRateConnections(bank, source, destination);
            change.modulation_processor->setBaseValue(amount);
            change.modulation_processor->setBipolar(
                vital::ModulationConnection::isModulationSourceDefaultBipolar(source));
            _engine->connectModulation(change);
        }

        _modConnections[std::make_pair(source, destination)] = connection;
        connection->modulation_processor->setBaseValue(amount);
        _applyFmEnvPowerLocked(source, destination);
    }

    void setModulationBipolar(bool bipolar, const std::string &source, const std::string &destination) {
        std::lock_guard<std::mutex> lock(_lock);
        if (auto *c = _modConnectionLocked(source, destination))
            c->modulation_processor->setBipolar(bipolar);
    }

    void setModulationStereo(bool stereo, const std::string &source, const std::string &destination) {
        std::lock_guard<std::mutex> lock(_lock);
        if (auto *c = _modConnectionLocked(source, destination))
            c->modulation_processor->setStereo(stereo);
    }

    void setModulationBypass(bool bypass, const std::string &source, const std::string &destination) {
        std::lock_guard<std::mutex> lock(_lock);
        auto *c = _modConnectionLocked(source, destination);
        if (!c) return;
        int idx = c->modulation_processor->index();
        std::string name = "modulation_" + std::to_string(idx + 1) + "_bypass";
        auto it = _controls.find(name);
        if (it != _controls.end())
            it->second->set(bypass ? 1.0f : 0.0f);
    }

    void setModulationPower(float power, const std::string &source, const std::string &destination) {
        std::lock_guard<std::mutex> lock(_lock);
        auto *c = _modConnectionLocked(source, destination);
        if (!c) return;
        _powerExplicit.insert(std::make_pair(source, destination));   // lo fijado a mano/preset gana a la curva automática
        int idx = c->modulation_processor->index();
        // UI -1…1 → Vital control -10…10
        float raw = std::max(-10.0f, std::min(10.0f, power * 10.0f));
        std::string name = "modulation_" + std::to_string(idx + 1) + "_power";
        auto it = _controls.find(name);
        if (it != _controls.end())
            it->second->set(raw);
    }

    std::vector<std::string> modulationSourceNames() {
        vital::output_map &sources = _engine->getModulationSources();
        std::vector<std::string> names;
        names.reserve(sources.size());
        for (const auto &entry : sources)
            names.push_back(entry.first);
        std::sort(names.begin(), names.end(), [](const std::string &a, const std::string &b) {
            return strcasecmp(a.c_str(), b.c_str()) < 0;
        });
        return names;
    }

    std::vector<std::string> modulationDestinationNames() {
        vital::input_map &dests = _engine->getMonoModulationDestinations();
        std::vector<std::string> names;
        names.reserve(dests.size());
        for (const auto &entry : dests)
            names.push_back(entry.first);
        std::sort(names.begin(), names.end(), [](const std::string &a, const std::string &b) {
            return strcasecmp(a.c_str(), b.c_str()) < 0;
        });
        return names;
    }

    void disconnectModulation(const std::string &src, const std::string &dst) {
        std::lock_guard<std::mutex> lock(_lock);
        _disconnectLocked(src, dst);
    }

    /// Requiere _lock. Reciben copias: la recursión borra entradas del mapa.
    void _disconnectLocked(const std::string src, const std::string dst) {
        auto key = std::make_pair(src, dst);
        auto it = _modConnections.find(key);
        if (it == _modConnections.end()) return;

        vital::ModulationConnection *connection = it->second;
        vital::ModulationConnectionBank &bank = _engine->getModulationBank();

        vital::modulation_change change;
        change.source                 = _engine->getModulationSource(src);
        change.mono_destination       = _engine->getMonoModulationDestination(dst);
        change.mono_modulation_switch = _engine->getMonoModulationSwitch(dst);

        // Validate BEFORE calling getParameterRange — it asserts on unknown destinations.
        if (change.source && change.mono_destination && change.mono_modulation_switch) {
            change.poly_modulation_switch = _engine->getPolyModulationSwitch(dst);
            change.poly_destination       = _engine->getPolyModulationDestination(dst);
            change.destination_scale      = vital::Parameters::getParameterRange(dst);
            change.modulation_processor   = connection->modulation_processor.get();
            change.disconnecting          = true;
            change.num_audio_rate         = vitalCountOtherAudioRateConnections(bank, src, dst);
            _engine->disconnectModulation(change);
        }

        // El slot se reutiliza: sin esto la siguiente conexión hereda
        // amount / bipolar / stereo / bypass / power de la anterior.
        auto *proc = connection->modulation_processor.get();
        proc->setBaseValue(0.0f);
        proc->setBipolar(false);
        proc->setStereo(false);
        const std::string slot = "modulation_" + std::to_string(proc->index() + 1) + "_";
        _setRaw((slot + "amount").c_str(), 0.0f);
        _setRaw((slot + "bypass").c_str(), 0.0f);
        _setRaw((slot + "power").c_str(), 0.0f);

        // Free the bank slot (same as SynthBase::disconnectModulation).
        connection->source_name.clear();
        connection->destination_name.clear();
        _modConnections.erase(key);
        _powerExplicit.erase(key);
        _invertConns.erase(key);

        // Las rutas aux que apuntaban a este slot (modulation_N_*) quedarían
        // gobernando a la próxima conexión que lo reutilice.
        std::vector<std::pair<std::string, std::string>> dependents;
        for (const auto &entry : _modConnections)
            if (entry.first.second.compare(0, slot.size(), slot) == 0)
                dependents.push_back(entry.first);
        for (const auto &dependent : dependents)
            _disconnectLocked(dependent.first, dependent.second);
    }

    /// Mismas claves que el NSDictionary de iOS: source, destination, amount,
    /// bipolar, stereo, bypass, power, index  (devuelto como JSON array).
    std::string listModulationsJSON() {
        struct Row {
            std::string source, destination;
            float amount, power;
            bool bipolar, stereo, bypass;
            int index;
        };
        std::vector<Row> rows;
        rows.reserve(vital::kMaxModulationConnections);
        {
            // La UI sondea esto cada 1,2 s: bajo _lock solo se copia; el JSON se arma fuera.
            std::lock_guard<std::mutex> lock(_lock);
            for (const auto &entry : _modConnections) {
                auto *proc = entry.second->modulation_processor.get();
                const int idx = proc->index();
                float power = 0.0f;
                auto pit = _controls.find("modulation_" + std::to_string(idx + 1) + "_power");
                if (pit != _controls.end())
                    power = ((float)pit->second->value()) / 10.0f; // normalize to ~-1…1
                // La curva automática env -> FM es interna: en pantalla la conexión sigue en 0.0.
                if (_isEnvToDistortion(entry.first.first, entry.first.second) &&
                    !_powerExplicit.count(entry.first))
                    power = 0.0f;
                rows.push_back({ entry.first.first, entry.first.second,
                                 (float)proc->currentBaseValue(), power,
                                 proc->isBipolar() ? true : false,
                                 proc->isStereo() ? true : false,
                                 proc->isBypassed() ? true : false, idx });
            }
        }
        json arr = json::array();
        for (const Row &row : rows) {
            json o;
            o["source"]      = row.source;
            o["destination"] = row.destination;
            o["amount"]      = row.amount;
            o["bipolar"]     = row.bipolar;
            o["stereo"]      = row.stereo;
            o["bypass"]      = row.bypass;
            o["power"]       = row.power;
            o["index"]       = row.index;
            arr.push_back(o);
        }
        return arr.dump();
    }

    // ─── SerumBridge · MATRIX ────────────────────────────────────────────────
    // Una fila de la matriz = una conexión (source -> destination). El "aux" de Serum se resuelve como en Vital:
    // otra conexión (auxSource -> modulation_{slot+1}_amount) que modula el monto de la fila principal.
    // Esas conexiones aux NO se listan como filas: van plegadas en aux_source / aux_power de su fila.
    // Potencias en ±1 (modulation_N_power de Vital / 10), igual que setModulationPower.

    static bool _isModSlotDest(const std::string &dst) {
        return dst.compare(0, 11, "modulation_") == 0;
    }

    /// Requiere _lock. modulation_{slot+1}_power normalizado a ±1.
    float _modPowerNormLocked(int slot) {
        auto it = _controls.find("modulation_" + std::to_string(slot + 1) + "_power");
        return it == _controls.end() ? 0.0f : ((float)it->second->value()) / 10.0f;
    }

    /// Requiere _lock. Fuente de la conexión aux de la fila cuyo slot es `slot` ("" si no tiene) y su slot.
    std::string _auxOfSlotLocked(int slot, int *auxSlot) {
        const std::string auxDest = "modulation_" + std::to_string(slot + 1) + "_amount";
        for (const auto &entry : _modConnections) {
            if (entry.first.second != auxDest) continue;
            if (auxSlot) *auxSlot = entry.second->modulation_processor->index();
            return entry.first.first;
        }
        return std::string();
    }

    /// [{source, destination, amount (lógico), power, bipolar, stereo, bypass, index, invert, aux_source, aux_power}, …]
    /// amount = monto del motor con el signo de INVERT deshecho (lo que el usuario fijó); ordenado por slot.
    std::string matrixRowsJSON() {
        struct Row {
            std::string source, destination, auxSource;
            float amount, power, auxPower;
            bool bipolar, stereo, bypass, invert;
            int index;
        };
        std::vector<Row> rows;
        {
            std::lock_guard<std::mutex> lock(_lock);
            for (const auto &entry : _modConnections) {
                if (_isModSlotDest(entry.first.second)) continue;   // conexión aux: va dentro de su fila
                auto *proc = entry.second->modulation_processor.get();
                const int idx = proc->index();
                const bool inv = _invertConns.count(entry.first) != 0;
                float power = _modPowerNormLocked(idx);
                if (_isEnvToDistortion(entry.first.first, entry.first.second) &&
                    !_powerExplicit.count(entry.first))
                    power = 0.0f;                                    // curva automática env -> FM: interna
                int auxSlot = -1;
                const std::string aux = _auxOfSlotLocked(idx, &auxSlot);
                const float engineAmount = (float)proc->currentBaseValue();
                rows.push_back({ entry.first.first, entry.first.second, aux,
                                 inv ? -engineAmount : engineAmount, power,
                                 auxSlot >= 0 ? _modPowerNormLocked(auxSlot) : 0.0f,
                                 proc->isBipolar() ? true : false,
                                 proc->isStereo() ? true : false,
                                 proc->isBypassed() ? true : false,
                                 inv, idx });
            }
        }
        std::sort(rows.begin(), rows.end(), [](const Row &a, const Row &b) { return a.index < b.index; });
        json arr = json::array();
        for (const Row &row : rows) {
            json o;
            o["source"]      = row.source;
            o["destination"] = row.destination;
            o["amount"]      = row.amount;
            o["power"]       = row.power;
            o["bipolar"]     = row.bipolar;
            o["stereo"]      = row.stereo;
            o["bypass"]      = row.bypass;
            o["index"]       = row.index;
            o["invert"]      = row.invert;
            o["aux_source"]  = row.auxSource;
            o["aux_power"]   = row.auxPower;
            arr.push_back(o);
        }
        return arr.dump();
    }

    /// Monto lógico (±1, ya en escala del motor) -> motor, aplicando INVERT si está activo.
    void matrixSetAmount(const std::string &source, const std::string &destination, float amount) {
        if (!std::isfinite(amount)) return;
        const float logical = std::max(-1.0f, std::min(1.0f, amount));
        bool inv;
        {
            std::lock_guard<std::mutex> lock(_lock);
            inv = _invertConns.count(std::make_pair(source, destination)) != 0;
        }
        setModulationAmount(inv ? -logical : logical, source, destination);
    }

    /// INVERT = cambiar el signo del monto que recibe el motor. El monto lógico (matrixRowsJSON.amount) no cambia.
    void matrixSetInvert(const std::string &source, const std::string &destination, bool invert) {
        std::lock_guard<std::mutex> lock(_lock);
        auto *c = _modConnectionLocked(source, destination);
        if (!c) return;
        const auto key = std::make_pair(source, destination);
        const bool was = _invertConns.count(key) != 0;
        if (was == invert) return;
        if (invert) _invertConns.insert(key); else _invertConns.erase(key);
        auto *proc = c->modulation_processor.get();
        proc->setBaseValue(-(float)proc->currentBaseValue());
    }

    /// auxSource vacío = quitar el aux. Conserva la curva del aux al cambiar de fuente. false si la fila no existe,
    /// si la fuente no es válida o si el banco de modulaciones está lleno.
    bool matrixSetAux(const std::string &source, const std::string &destination, const std::string &auxSource) {
        if (_isModSlotDest(destination)) return false;               // no hay aux de un aux
        std::string oldAux, auxDest;
        float keepPower = 0.0f;
        {
            std::lock_guard<std::mutex> lock(_lock);
            auto *c = _modConnectionLocked(source, destination);
            if (!c) return false;
            const int slot = c->modulation_processor->index();
            auxDest = "modulation_" + std::to_string(slot + 1) + "_amount";
            int auxSlot = -1;
            oldAux = _auxOfSlotLocked(slot, &auxSlot);
            if (oldAux == auxSource) return true;
            if (auxSlot >= 0) keepPower = _modPowerNormLocked(auxSlot);
        }
        if (!oldAux.empty()) disconnectModulation(oldAux, auxDest);
        if (auxSource.empty()) return true;
        if (!connectModulation(auxSource, auxDest, 1.0f)) return false;
        if (std::fabs(keepPower) > 1e-6f) setModulationPower(keepPower, auxSource, auxDest);
        return true;
    }

    void matrixSetAuxPower(const std::string &source, const std::string &destination, float power) {
        if (!std::isfinite(power)) return;
        std::string auxSource, auxDest;
        {
            std::lock_guard<std::mutex> lock(_lock);
            auto *c = _modConnectionLocked(source, destination);
            if (!c) return;
            const int slot = c->modulation_processor->index();
            auxDest = "modulation_" + std::to_string(slot + 1) + "_amount";
            auxSource = _auxOfSlotLocked(slot, nullptr);
        }
        if (auxSource.empty()) return;
        setModulationPower(power, auxSource, auxDest);
    }

    std::vector<float> getSampleDisplayBuffer() {
        std::lock_guard<std::mutex> lock(_lock);
        vital::Sample *sample = _engine->getSample();
        if (!sample) return {};
        int length = sample->originalLength();
        const float *buf = sample->buffer();
        if (!buf || length <= 0) return {};

        std::vector<float> disp(kDisplaySamples);
        for (int i = 0; i < kDisplaySamples; ++i) {
            int si = i * length / kDisplaySamples;
            if (si >= length) si = length - 1;
            disp[i] = buf[si];
        }
        return disp;
    }

    // ─── Wavetable editing ───────────────────────────────────────────────────

    int waveformSize() { return vital::WaveFrame::kWaveformSize; }
    int maxWavetableFrames() { return vital::kNumOscillatorWaveFrames; }

    int numFramesForOscillator(int oscIndex) {
        std::lock_guard<std::mutex> edit(_editLock);
        if (oscIndex < 0 || oscIndex >= vital::kNumOscillators) return 0;
        vital::Wavetable *wt = _engine->getWavetable(oscIndex);
        return wt ? wt->numFrames() : 0;
    }

    bool setNumFrames(int numFrames, int oscIndex) {
        std::lock_guard<std::mutex> edit(_editLock);
        if (oscIndex < 0 || oscIndex >= vital::kNumOscillators) return false;
        int n = std::max(1, std::min(numFrames, vital::kNumOscillatorWaveFrames));
        vital::Wavetable *wt = _engine->getWavetable(oscIndex);
        if (!wt) return false;
        wt->setNumFrames(n);
        return true;
    }

    std::vector<float> getFrameSamples(int oscIndex, int frameIndex) {
        std::lock_guard<std::mutex> edit(_editLock);
        if (oscIndex < 0 || oscIndex >= vital::kNumOscillators) return {};
        vital::Wavetable *wt = _engine->getWavetable(oscIndex);
        if (!wt) return {};
        int frames = wt->numFrames();
        if (frameIndex < 0 || frameIndex >= frames) return {};
        const float *buf = wt->getBuffer(frameIndex);
        if (!buf) return {};
        return std::vector<float>(buf, buf + vital::WaveFrame::kWaveformSize);
    }

    bool setFrameSamples(const std::vector<float> &samples, int oscIndex, int frameIndex) {
        std::lock_guard<std::mutex> edit(_editLock);
        if (oscIndex < 0 || oscIndex >= vital::kNumOscillators) return false;
        const int kSize = vital::WaveFrame::kWaveformSize;
        if ((int)samples.size() < kSize) return false;
        vital::Wavetable *wt = _engine->getWavetable(oscIndex);
        if (!wt) return false;
        int frames = wt->numFrames();
        if (frameIndex < 0 || frameIndex >= frames) return false;

        float buf[kSize];
        std::copy(samples.data(), samples.data() + kSize, buf);

        vital::WaveFrame frame;
        frame.loadTimeDomain(buf);
        wt->loadWaveFrame(&frame, frameIndex);
        return true;
    }

    bool _fillFrameLocked(vital::Wavetable *wt, int shape, int frameIndex) {
        if (shape < 0 || shape >= vital::PredefinedWaveFrames::kNumShapes) return false;
        if (frameIndex < 0 || frameIndex >= wt->numFrames()) return false;
        const vital::WaveFrame *src = vital::PredefinedWaveFrames::getWaveFrame(
            (vital::PredefinedWaveFrames::Shape)shape);
        if (!src) return false;
        vital::WaveFrame frame;
        frame.copy(src);
        wt->loadWaveFrame(&frame, frameIndex);
        return true;
    }

    bool fillFrameWithShape(int shape, int oscIndex, int frameIndex) {
        std::lock_guard<std::mutex> edit(_editLock);
        if (oscIndex < 0 || oscIndex >= vital::kNumOscillators) return false;
        vital::Wavetable *wt = _engine->getWavetable(oscIndex);
        if (!wt) return false;
        return _fillFrameLocked(wt, shape, frameIndex);
    }

    bool fillAllFramesWithShape(int shape, int oscIndex) {
        std::lock_guard<std::mutex> edit(_editLock);
        if (oscIndex < 0 || oscIndex >= vital::kNumOscillators) return false;
        vital::Wavetable *wt = _engine->getWavetable(oscIndex);
        if (!wt) return false;
        int n = wt->numFrames();
        for (int f = 0; f < n; ++f) {
            if (!_fillFrameLocked(wt, shape, f)) return false;
        }
        return true;
    }

    bool copyFrame(int fromFrame, int toFrame, int oscIndex) {
        std::lock_guard<std::mutex> edit(_editLock);
        if (oscIndex < 0 || oscIndex >= vital::kNumOscillators) return false;
        vital::Wavetable *wt = _engine->getWavetable(oscIndex);
        if (!wt) return false;
        int n = wt->numFrames();
        if (fromFrame < 0 || fromFrame >= n || toFrame < 0 || toFrame >= n) return false;
        const float *src = wt->getBuffer(fromFrame);
        if (!src) return false;
        float buf[vital::WaveFrame::kWaveformSize];
        std::copy(src, src + vital::WaveFrame::kWaveformSize, buf);
        vital::WaveFrame frame;
        frame.loadTimeDomain(buf);
        wt->loadWaveFrame(&frame, toFrame);
        return true;
    }

    void _rebuildDisplayFrames(int oscIndex) {
        vital::Wavetable *wt = _engine->getWavetable(oscIndex);
        if (!wt) {
            _displayFrames[oscIndex].clear();
            return;
        }
        int n = wt->numFrames();
        FrameList arr;
        arr.reserve(n);
        for (int f = 0; f < n; ++f) {
            const float *buf = wt->getBuffer(f);
            std::vector<float> disp(kDisplaySamples);
            for (int i = 0; i < kDisplaySamples; ++i) {
                int si = i * vital::WaveFrame::kWaveformSize / kDisplaySamples;
                disp[i] = buf ? buf[si] : 0.0f;
            }
            arr.push_back(std::move(disp));
        }
        std::lock_guard<std::mutex> lock(_lock);
        _displayFrames[oscIndex] = std::move(arr);
    }

    bool commitWavetable(int oscIndex) {
        std::lock_guard<std::mutex> edit(_editLock);
        if (oscIndex < 0 || oscIndex >= vital::kNumOscillators) return false;
        vital::Wavetable *wt = _engine->getWavetable(oscIndex);
        if (!wt) return false;
        // Same normalization as a creator render: one gain for the whole table,
        // taken from its real span, so repeated commits do not accumulate gain.
        float maxSpan = 0.0f;
        vital::WaveFrame frame;
        for (int f = 0; f < wt->numFrames(); ++f) {
            float buf[vital::WaveFrame::kWaveformSize];
            const float *src = wt->getBuffer(f);
            std::copy(src, src + vital::WaveFrame::kWaveformSize, buf);
            vitalRemoveDcBuffer(buf, vital::WaveFrame::kWaveformSize);
            frame.loadTimeDomain(buf);
            frame.removedDc();
            maxSpan = std::max(vitalFrameSpan(frame), maxSpan);
            wt->loadWaveFrame(&frame, f);
        }
        wt->postProcess(maxSpan);
        wt->markUsed();
        _rebuildDisplayFrames(oscIndex);
        std::lock_guard<std::mutex> lock(_lock);
        _refreshOscillatorWavetable(oscIndex);
        return true;
    }

    bool expandWavetableToFrames(int numFrames, int oscIndex, bool interpolate) {
        std::lock_guard<std::mutex> edit(_editLock);
        if (oscIndex < 0 || oscIndex >= vital::kNumOscillators) return false;
        int target = std::max(1, std::min(numFrames, vital::kNumOscillatorWaveFrames));
        vital::Wavetable *wt = _engine->getWavetable(oscIndex);
        if (!wt) return false;

        const int kSize = vital::WaveFrame::kWaveformSize;
        int oldN = wt->numFrames();
        if (oldN <= 0) return false;
        if (oldN == target) return true;

        // Snapshot existing frames before resize (setNumFrames reallocates).
        std::vector<std::vector<float>> oldFrames(oldN, std::vector<float>(kSize));
        for (int f = 0; f < oldN; ++f) {
            const float *buf = wt->getBuffer(f);
            if (buf) std::copy(buf, buf + kSize, oldFrames[f].begin());
        }

        wt->setNumFrames(target);

        if (!interpolate || oldN == 1 || target == 1) {
            // Todos los frames nuevos reciben contenido válido (el anterior más cercano).
            for (int f = 0; f < target; ++f) {
                vital::WaveFrame frame;
                frame.loadTimeDomain(oldFrames[std::min(oldN - 1, f * oldN / target)].data());
                wt->loadWaveFrame(&frame, f);
            }
            return true;
        }

        for (int f = 0; f < target; ++f) {
            float t = (target == 1) ? 0.0f : (float)f * (float)(oldN - 1) / (float)(target - 1);
            int i0 = (int)t;
            int i1 = std::min(oldN - 1, i0 + 1);
            float frac = t - (float)i0;
            float mixed[kSize];
            for (int s = 0; s < kSize; ++s)
                mixed[s] = oldFrames[i0][s] * (1.0f - frac) + oldFrames[i1][s] * frac;
            vital::WaveFrame frame;
            frame.loadTimeDomain(mixed);
            wt->loadWaveFrame(&frame, f);
        }
        return true;
    }

    std::vector<float> getFrameAmplitudes(int oscIndex, int frameIndex, int harmonicCount) {
        std::lock_guard<std::mutex> edit(_editLock);
        if (oscIndex < 0 || oscIndex >= vital::kNumOscillators) return {};
        if (harmonicCount <= 0) return {};
        vital::Wavetable *wt = _engine->getWavetable(oscIndex);
        if (!wt) return {};
        if (frameIndex < 0 || frameIndex >= wt->numFrames()) return {};
        const float *buf = wt->getBuffer(frameIndex);
        if (!buf) return {};

        float timeBuf[vital::WaveFrame::kWaveformSize];
        std::copy(buf, buf + vital::WaveFrame::kWaveformSize, timeBuf);
        vital::WaveFrame frame;
        frame.loadTimeDomain(timeBuf); // includes toFrequencyDomain

        int count = std::min(harmonicCount, vital::WaveFrame::kNumRealComplex - 1);
        std::vector<float> amps(count);
        const float scale = 1.0f / (float)vital::WaveFrame::kWaveformSize;
        for (int h = 0; h < count; ++h)
            amps[h] = std::abs(frame.frequency_domain[h + 1]) * scale;
        return amps;
    }

    std::vector<float> getFramePhases(int oscIndex, int frameIndex, int harmonicCount) {
        std::lock_guard<std::mutex> edit(_editLock);
        if (oscIndex < 0 || oscIndex >= vital::kNumOscillators) return {};
        if (harmonicCount <= 0) return {};
        vital::Wavetable *wt = _engine->getWavetable(oscIndex);
        if (!wt) return {};
        if (frameIndex < 0 || frameIndex >= wt->numFrames()) return {};
        const float *buf = wt->getBuffer(frameIndex);
        if (!buf) return {};

        float timeBuf[vital::WaveFrame::kWaveformSize];
        std::copy(buf, buf + vital::WaveFrame::kWaveformSize, timeBuf);
        vital::WaveFrame frame;
        frame.loadTimeDomain(timeBuf);

        int count = std::min(harmonicCount, vital::WaveFrame::kNumRealComplex - 1);
        std::vector<float> phases(count);
        for (int h = 0; h < count; ++h) {
            std::complex<float> c = frame.frequency_domain[h + 1];
            float amp = std::abs(c);
            phases[h] = (amp > 1.0e-8f) ? (std::arg(c) / vital::kPi) : 0.0f;
        }
        return phases;
    }

    bool setFrameSpectrumAmplitudes(const std::vector<float> &amps,
                                    const std::vector<float> *phases,
                                    int oscIndex, int frameIndex) {
        std::lock_guard<std::mutex> edit(_editLock);
        if (oscIndex < 0 || oscIndex >= vital::kNumOscillators) return false;
        int count = (int)amps.size();
        if (count <= 0) return false;
        if (phases && (int)phases->size() < count) return false;

        vital::Wavetable *wt = _engine->getWavetable(oscIndex);
        if (!wt) return false;
        if (frameIndex < 0 || frameIndex >= wt->numFrames()) return false;
        const float *buf = wt->getBuffer(frameIndex);
        if (!buf) return false;

        float timeBuf[vital::WaveFrame::kWaveformSize];
        std::copy(buf, buf + vital::WaveFrame::kWaveformSize, timeBuf);
        vital::WaveFrame frame;
        frame.loadTimeDomain(timeBuf);

        const float *ampPtr = amps.data();
        const float *phasePtr = phases ? phases->data() : nullptr;
        int maxH = std::min(count, vital::WaveFrame::kNumRealComplex - 1);
        for (int h = 0; h < maxH; ++h) {
            float amplitude = std::max(0.0f, ampPtr[h]) * (float)vital::WaveFrame::kWaveformSize;
            float phaseNorm;
            if (phasePtr) {
                phaseNorm = phasePtr[h];
            } else {
                float a = std::abs(frame.frequency_domain[h + 1]);
                phaseNorm = (a > 1.0e-8f) ? (std::arg(frame.frequency_domain[h + 1]) / vital::kPi) : 0.0f;
            }
            frame.frequency_domain[h + 1] = std::polar(amplitude, phaseNorm * vital::kPi);
        }

        frame.toTimeDomain();
        frame.normalize();
        frame.toFrequencyDomain();
        wt->loadWaveFrame(&frame, frameIndex);
        return true;
    }

    // ─── LFO shape editing ───────────────────────────────────────────────────

    LineGenerator *_lfoSource(int lfoIndex) {
        if (!_engine || lfoIndex < 0 || lfoIndex >= vital::kNumLfos) return nullptr;
        return _engine->getLfoSource(lfoIndex);
    }

    int lfoPointCount(int lfoIndex) {
        LineGenerator *src = _lfoSource(lfoIndex);
        return src ? src->getNumPoints() : 0;
    }

    std::vector<float> getLfoPoints(int lfoIndex) {
        LineGenerator *src = _lfoSource(lfoIndex);
        if (!src) return {};
        int n = src->getNumPoints();
        if (n <= 0) return {};
        std::vector<float> xy(n * 2);
        for (int i = 0; i < n; ++i) {
            auto p = src->getPoint(i);
            xy[i * 2] = p.first;
            xy[i * 2 + 1] = p.second;
        }
        return xy;
    }

    bool setLfoPoints(int lfoIndex, const std::vector<float> &xyVec) {
        LineGenerator *src = _lfoSource(lfoIndex);
        if (!src) return false;
        int n = (int)(xyVec.size() / 2);
        if (n < 2 || n > LineGenerator::kMaxPoints) return false;
        const float *xy = xyVec.data();
        src->setNumPoints(n);
        for (int i = 0; i < n; ++i) {
            float x = xy[i * 2];
            float y = xy[i * 2 + 1];
            if (i == 0) x = 0.0f;
            if (i == n - 1) x = 1.0f;
            x = std::max(0.0f, std::min(1.0f, x));
            y = std::max(0.0f, std::min(1.0f, y));
            src->setPoint(i, { x, y });
            src->setPower(i, 0.0f);
        }
        src->render();
        return true;
    }

    bool setLfoPoint(int lfoIndex, int pointIndex, float x, float y) {
        LineGenerator *src = _lfoSource(lfoIndex);
        if (!src) return false;
        int n = src->getNumPoints();
        if (pointIndex < 0 || pointIndex >= n) return false;

        float cx = std::max(0.0f, std::min(1.0f, x));
        float cy = std::max(0.0f, std::min(1.0f, y));
        if (pointIndex == 0) cx = 0.0f;
        else if (pointIndex == n - 1) cx = 1.0f;
        else {
            float minX = src->getPoint(pointIndex - 1).first;
            float maxX = src->getPoint(pointIndex + 1).first;
            cx = std::max(minX, std::min(maxX, cx));
        }
        src->setPoint(pointIndex, { cx, cy });
        src->render();
        return true;
    }

    bool addLfoPoint(int lfoIndex, int afterIndex, float x, float y) {
        LineGenerator *src = _lfoSource(lfoIndex);
        if (!src) return false;
        int n = src->getNumPoints();
        if (n >= LineGenerator::kMaxPoints) return false;
        int insertAt = std::max(1, std::min(n - 1, afterIndex + 1));
        float cx = std::max(0.0f, std::min(1.0f, x));
        float cy = std::max(0.0f, std::min(1.0f, y));
        src->addPoint(insertAt, { cx, cy });
        src->render();
        return true;
    }

    bool removeLfoPoint(int lfoIndex, int pointIndex) {
        LineGenerator *src = _lfoSource(lfoIndex);
        if (!src) return false;
        int n = src->getNumPoints();
        if (n <= 2) return false;
        if (pointIndex <= 0 || pointIndex >= n - 1) return false;
        src->removePoint(pointIndex);
        src->render();
        return true;
    }

    bool initLfoShape(int lfoIndex, int shape) {
        LineGenerator *src = _lfoSource(lfoIndex);
        if (!src) return false;
        switch (shape) {
            case 0: src->initLinear(); break;
            case 1: src->initTriangle(); break;
            case 2: src->initSquare(); break;
            case 3: src->initSin(); break;
            case 4: src->initSawUp(); break;
            case 5: src->initSawDown(); break;
            default: return false;
        }
        src->render();
        return true;
    }

    std::vector<float> getLfoPowers(int lfoIndex) {
        LineGenerator *src = _lfoSource(lfoIndex);
        if (!src) return {};
        int n = src->getNumPoints();
        if (n <= 0) return {};
        std::vector<float> powers(n);
        for (int i = 0; i < n; ++i)
            powers[i] = src->getPower(i);
        return powers;
    }

    bool setLfoPower(int lfoIndex, int pointIndex, float value) {
        LineGenerator *src = _lfoSource(lfoIndex);
        if (!src) return false;
        int n = src->getNumPoints();
        if (pointIndex < 0 || pointIndex >= n) return false;
        static constexpr float kMaxPower = 20.0f;
        float p = std::max(-kMaxPower, std::min(kMaxPower, value));
        src->setPower(pointIndex, p);
        src->render();
        return true;
    }

    bool lfoSmooth(int lfoIndex) {
        LineGenerator *src = _lfoSource(lfoIndex);
        return src ? src->smooth() : false;
    }

    bool setLfoSmooth(int lfoIndex, bool enabled) {
        LineGenerator *src = _lfoSource(lfoIndex);
        if (!src) return false;
        src->setSmooth(enabled);
        src->render();
        return true;
    }

    // ─── SerumBridge · LFO ───────────────────────────────────────────────────

    /// {valor = 1 − y ? 1 : 0, signo de potencia}. Se mide una vez contra el LineGenerator real (LFO 1, con su estado
    /// guardado y restaurado): rampa (0,0)->(1,1) para la orientación de Y y potencia +4 para el signo.
    /// "signo" es el factor que lleva la potencia de Serum (espacio de y guardada, serumPowerScale) a la del motor.
    std::vector<float> lfoCalibration() {
        std::lock_guard<std::mutex> guard(_lfoCalibLock);
        if (_lfoCalibDone) return { _lfoCalib[0], _lfoCalib[1] };
        float oneMinusY = 1.0f, sign = 1.0f;                         // valores de Vital si la medición no se puede hacer
        LineGenerator *src = _lfoSource(0);
        if (src) {
            std::string backup;
            bool saved = false;
            try { backup = src->stateToJson().dump(); saved = !backup.empty(); } catch (...) { saved = false; }
            if (saved) {
                try {
                    src->setSmooth(false);
                    src->setNumPoints(2);
                    src->setPoint(0, { 0.0f, 0.0f });
                    src->setPoint(1, { 1.0f, 1.0f });
                    src->setPower(0, 0.0f);
                    src->setPower(1, 0.0f);
                    src->render();
                    const vital::mono_float *buf = src->getBuffer();
                    const int res = src->resolution();
                    if (buf && res >= 8) {
                        oneMinusY = (buf[0] > 0.5f) ? 1.0f : 0.0f;
                        src->setPower(0, 4.0f);
                        src->render();
                        const float vm = buf[res / 2];
                        const float yMid = (oneMinusY > 0.5f) ? 1.0f - vm : vm;
                        sign = (yMid < 0.5f) ? 1.0f : -1.0f;         // serumPowerScale(0.5, +4) = 0.119 < 0.5
                    }
                } catch (...) {}
                try {
                    src->jsonToState(json::parse(backup));
                    src->render();
                } catch (...) {}
            }
        }
        _lfoCalib[0] = oneMinusY;
        _lfoCalib[1] = sign;
        _lfoCalibDone = true;
        return { oneMinusY, sign };
    }

    /// xyc = (x, y, curva) por punto, formato Serum (y 1 = abajo, curva 0.5 = recta; potencia = 8 × (curva − 0.5)).
    /// Convierte con lfoCalibration y reemplaza la forma entera del LFO.
    bool applyLfoShape(int lfoIndex, const std::vector<float> &xyc, bool smooth) {
        LineGenerator *src = _lfoSource(lfoIndex);
        if (!src) return false;
        const int n = (int)(xyc.size() / 3);
        if (n < 2 || n > LineGenerator::kMaxPoints) return false;
        const std::vector<float> calib = lfoCalibration();
        const bool oneMinusY = calib[0] > 0.5f;
        const float sign = calib[1] < 0.0f ? -1.0f : 1.0f;

        src->setNumPoints(n);
        float prevX = 0.0f;
        for (int i = 0; i < n; ++i) {
            float x = xyc[(size_t)i * 3];
            float y = xyc[(size_t)i * 3 + 1];
            float cv = xyc[(size_t)i * 3 + 2];
            if (!std::isfinite(x)) x = 0.0f;
            if (!std::isfinite(y)) y = 0.0f;
            if (!std::isfinite(cv)) cv = 0.5f;
            x = std::max(0.0f, std::min(1.0f, x));
            y = std::max(0.0f, std::min(1.0f, y));
            cv = std::max(0.0f, std::min(1.0f, cv));
            if (i == 0) x = 0.0f;
            if (i == n - 1) x = 1.0f;
            x = std::max(x, prevX);
            prevX = x;
            src->setPoint(i, { x, oneMinusY ? y : 1.0f - y });
            src->setPower(i, (i == n - 1) ? 0.0f : sign * 8.0f * (cv - 0.5f));
        }
        src->setSmooth(smooth);
        src->render();
        return true;
    }

    bool flipLfoHorizontal(int lfoIndex) {
        LineGenerator *src = _lfoSource(lfoIndex);
        if (!src) return false;
        src->flipHorizontal();
        src->render();
        return true;
    }

    bool flipLfoVertical(int lfoIndex) {
        LineGenerator *src = _lfoSource(lfoIndex);
        if (!src) return false;
        src->flipVertical();
        src->render();
        return true;
    }

    std::vector<float> getLfoDisplayBuffer(int lfoIndex) {
        LineGenerator *src = _lfoSource(lfoIndex);
        if (!src) return {};
        const vital::mono_float *buf = src->getBuffer();
        if (!buf) return {};
        int res = src->resolution();
        std::vector<float> disp(kDisplaySamples);
        for (int i = 0; i < kDisplaySamples; ++i) {
            int si = (res <= 1) ? 0 : i * (res - 1) / (kDisplaySamples - 1);
            disp[i] = buf[si];
        }
        return disp;
    }

    bool normalizeFrame(int frameIndex, int oscIndex, bool removeDC) {
        std::lock_guard<std::mutex> edit(_editLock);
        if (oscIndex < 0 || oscIndex >= vital::kNumOscillators) return false;
        vital::Wavetable *wt = _engine->getWavetable(oscIndex);
        if (!wt) return false;
        if (frameIndex < 0 || frameIndex >= wt->numFrames()) return false;
        const float *buf = wt->getBuffer(frameIndex);
        if (!buf) return false;

        float timeBuf[vital::WaveFrame::kWaveformSize];
        std::copy(buf, buf + vital::WaveFrame::kWaveformSize, timeBuf);
        vital::WaveFrame frame;
        if (removeDC)
            vitalRemoveDcBuffer(timeBuf, vital::WaveFrame::kWaveformSize);
        frame.loadTimeDomain(timeBuf);
        if (removeDC)
            frame.removedDc();
        frame.normalize(true);
        frame.toFrequencyDomain();
        wt->loadWaveFrame(&frame, frameIndex);
        return true;
    }

    std::string getLfoStateJSON(int lfoIndex, bool &ok) {
        ok = false;
        LineGenerator *src = _lfoSource(lfoIndex);
        if (!src) return "";
        try {
            json data = src->stateToJson();
            std::string s = data.dump();
            ok = true;
            return s;
        } catch (...) {
            return "";
        }
    }

    bool setLfoStateJSON(int lfoIndex, const std::string &s) {
        LineGenerator *src = _lfoSource(lfoIndex);
        if (!src || s.empty()) return false;
        try {
            json parsed = json::parse(s);
            if (!LineGenerator::isValidJson(parsed)) return false;
            src->jsonToState(parsed);
            return true;
        } catch (...) {
            return false;
        }
    }

    bool interpolateFramesFrom(int fromFrame, int toFrame, int mode, int oscIndex) {
        std::lock_guard<std::mutex> edit(_editLock);
        if (oscIndex < 0 || oscIndex >= vital::kNumOscillators) return false;
        vital::Wavetable *wt = _engine->getWavetable(oscIndex);
        if (!wt) return false;
        int n = wt->numFrames();
        int a = std::min(fromFrame, toFrame);
        int b = std::max(fromFrame, toFrame);
        if (a < 0 || b >= n || b - a < 2) return false;

        const int kSize = vital::WaveFrame::kWaveformSize;
        const float *bufA = wt->getBuffer(a);
        const float *bufB = wt->getBuffer(b);
        if (!bufA || !bufB) return false;

        float timeA[kSize], timeB[kSize];
        std::copy(bufA, bufA + kSize, timeA);
        std::copy(bufB, bufB + kSize, timeB);

        vital::WaveFrame frameA, frameB;
        frameA.loadTimeDomain(timeA);
        frameB.loadTimeDomain(timeB);

        for (int f = a + 1; f < b; ++f) {
            float t = (float)(f - a) / (float)(b - a);
            vital::WaveFrame out;
            if (mode == 1) {
                // Spectral amp/phase lerp (harmonics 0…kNumRealComplex-1)
                for (int h = 0; h < vital::WaveFrame::kNumRealComplex; ++h) {
                    float ampA = std::abs(frameA.frequency_domain[h]);
                    float ampB = std::abs(frameB.frequency_domain[h]);
                    float phaseA = (ampA > 1.0e-8f) ? std::arg(frameA.frequency_domain[h]) : 0.0f;
                    float phaseB = (ampB > 1.0e-8f) ? std::arg(frameB.frequency_domain[h]) : 0.0f;
                    float dPhase = phaseB - phaseA;
                    while (dPhase > vital::kPi) dPhase -= 2.0f * vital::kPi;
                    while (dPhase < -vital::kPi) dPhase += 2.0f * vital::kPi;
                    float amp = ampA + (ampB - ampA) * t;
                    float phase = phaseA + dPhase * t;
                    out.frequency_domain[h] = std::polar(amp, phase);
                }
                for (int h = vital::WaveFrame::kNumRealComplex; h < kSize; ++h)
                    out.frequency_domain[h] = 0.0f;
                out.toTimeDomain();
                out.normalize(true);
                out.toFrequencyDomain();
            } else {
                float mixed[kSize];
                for (int s = 0; s < kSize; ++s)
                    mixed[s] = timeA[s] * (1.0f - t) + timeB[s] * t;
                out.loadTimeDomain(mixed);
            }
            wt->loadWaveFrame(&out, f);
        }
        return true;
    }

    // ─── Preset modulations / LFOs ───────────────────────────────────────────

    int _applyLFOsFromSettings(json &settings) {
        auto it = settings.find("lfos");
        if (it == settings.end() || !it->is_array()) return 0;

        std::lock_guard<std::mutex> lock(_lock);
        int loaded = 0;
        const int count = std::min((int)it->size(), (int)vital::kNumLfos);
        for (int i = 0; i < count; ++i) {
            LineGenerator *src = _lfoSource(i);
            if (!src) continue;
            try {
                json entry = (*it)[(size_t)i];
                if (!LineGenerator::isValidJson(entry)) continue;
                src->jsonToState(entry);
                src->render();
                ++loaded;
            } catch (...) {
                continue;
            }
        }
        return loaded;
    }

    int _applyModulationsFromSettings(json &settings) {
        auto it = settings.find("modulations");
        if (it == settings.end() || !it->is_array()) return 0;

        // 1. Drop whatever is currently routed (the preset replaces the matrix).
        std::vector<std::pair<std::string, std::string>> existing;
        {
            std::lock_guard<std::mutex> lock(_lock);
            for (const auto &entry : _modConnections)
                existing.push_back(entry.first);
        }
        for (const auto &key : existing)
            disconnectModulation(key.first, key.second);

        // 2. Re-create each connection (per-slot values by preset position, 1-based).
        // Si una entrada falla, los slots reales se corren respecto del preset: los
        // destinos "modulation_K_*" (aux) se traducen al slot que realmente ocupa K.
        const int count = std::min((int)it->size(), (int)vital::kMaxModulationConnections);
        std::map<int, int> slotOfPreset;
        std::vector<int> deferred;
        int created = 0;
        for (int i = 0; i < count; ++i)
            if (_applyPresetModulation(settings, (*it)[(size_t)i], i, slotOfPreset, &deferred))
                ++created;
        for (int i : deferred)
            if (_applyPresetModulation(settings, (*it)[(size_t)i], i, slotOfPreset, nullptr))
                ++created;
        return created;
    }

    /// Crea la conexión número `i` del preset. Si apunta a otra modulación que aún
    /// no existe y `deferred` no es null, la pospone.
    bool _applyPresetModulation(json &settings, json entry, int i,
                                std::map<int, int> &slotOfPreset, std::vector<int> *deferred) {
        try {
            if (!entry.is_object()) return false;
            const std::string srcName = entry.value("source", std::string());
            std::string dstName = entry.value("destination", std::string());
            if (srcName.empty() || dstName.empty()) return false;

            static const std::string kModPrefix = "modulation_";
            if (dstName.compare(0, kModPrefix.size(), kModPrefix) == 0) {
                const size_t sep = dstName.find('_', kModPrefix.size());
                if (sep == std::string::npos) return false;
                const int target = std::atoi(dstName.c_str() + kModPrefix.size());
                auto found = slotOfPreset.find(target);
                if (found == slotOfPreset.end()) {
                    if (deferred) deferred->push_back(i);
                    return false;
                }
                dstName = kModPrefix + std::to_string(found->second) + dstName.substr(sep);
            }

            const std::string prefix = kModPrefix + std::to_string(i + 1) + "_";
            const float amount = vitalJsonFloat(settings, prefix + "amount", 0.0f);
            if (!connectModulation(srcName, dstName, amount)) return false;
            {
                std::lock_guard<std::mutex> lock(_lock);
                if (auto *c = _modConnectionLocked(srcName, dstName))
                    slotOfPreset[i + 1] = c->modulation_processor->index() + 1;
            }

            if (vitalJsonHasKey(settings, prefix + "bipolar"))
                setModulationBipolar(vitalJsonFloat(settings, prefix + "bipolar", 0.0f) > 0.5f,
                                     srcName, dstName);
            if (vitalJsonHasKey(settings, prefix + "stereo"))
                setModulationStereo(vitalJsonFloat(settings, prefix + "stereo", 0.0f) > 0.5f,
                                    srcName, dstName);
            if (vitalJsonHasKey(settings, prefix + "bypass"))
                setModulationBypass(vitalJsonFloat(settings, prefix + "bypass", 0.0f) > 0.5f,
                                    srcName, dstName);
            if (vitalJsonHasKey(settings, prefix + "power")) {
                // Preset stores the raw Vital value (±10); the public API takes ±1.
                const float rawPower = vitalJsonFloat(settings, prefix + "power", 0.0f);
                if (_isEnvToDistortion(srcName, dstName) && std::fabs(rawPower) < 1e-6f) {
                    // Vital guarda power = 0 en todo preset: en env -> distortion_amount eso significa "sin potencia
                    // fijada", no "lineal a propósito". Se queda la curva automática (-2.0 si el OSC está en FM).
                    std::lock_guard<std::mutex> lock(_lock);
                    _powerExplicit.erase(std::make_pair(srcName, dstName));
                    _applyFmEnvPowerLocked(srcName, dstName);
                } else {
                    setModulationPower(rawPower / 10.0f, srcName, dstName);
                }
            }
            return true;
        } catch (...) {
            return false;
        }
    }

    int loadModulationsFromPresetJSON(const char *data, size_t len) {
        json settings;
        if (!vitalParsePresetSettings(data, len, settings)) return -1;
        return _applyModulationsFromSettings(settings);
    }

    int loadLFOsFromPresetJSON(const char *data, size_t len) {
        json settings;
        if (!vitalParsePresetSettings(data, len, settings)) return -1;
        return _applyLFOsFromSettings(settings);
    }

    bool loadModulationsAndLFOsFromPresetJSON(const char *data, size_t len) {
        json settings;
        if (!vitalParsePresetSettings(data, len, settings)) return false;
        // LFO shapes first so the sources are final before they get routed.
        _applyLFOsFromSettings(settings);
        _applyModulationsFromSettings(settings);
        return true;
    }

    // ─── Sampler (SMP) ───────────────────────────────────────────────────────

    bool loadSampleFromSamples(const float *samples, int sampleCount, int sampleRate) {
        if (!samples || sampleCount <= 0 || sampleRate <= 0) return false;

        // Private, sanitised copy so NaN/Inf never reach the engine.
        std::vector<float> data(samples, samples + sampleCount);
        for (float &v : data)
            if (!std::isfinite(v)) v = 0.0f;

        try {
            std::lock_guard<std::mutex> lock(_lock);
            return vitalLoadSampleIntoEngine(_engine, data.data(), sampleCount,
                                             sampleRate);
        } catch (...) {
            return false;
        }
    }

    bool setLoadedSampleName(const std::string &name) {
        try {
            std::lock_guard<std::mutex> lock(_lock);
            vital::Sample *sample = _engine ? _engine->getSample() : nullptr;
            if (!sample) return false;
            sample->setName(name);
            return true;
        } catch (...) {
            return false;
        }
    }
};

// ═════════════════════════════════════════════════════════════════════════════
//  Grabación WAV estéreo (16-bit PCM). El audio thread solo copia a un ring
//  buffer lock-free; un hilo aparte escribe al descriptor de archivo que abre
//  Kotlin en Descargas (MediaStore.Downloads / Download/ en API ≤ 28).
// ═════════════════════════════════════════════════════════════════════════════

class WavRecorder {
public:
    bool start(int fd, int sampleRate) {
        if (thread_.joinable() || fd < 0) {
            if (fd >= 0) ::close(fd);
            return false;
        }
        fd_ = fd;
        sampleRate_ = (uint32_t)sampleRate;
        dataBytes_ = 0;
        head_.store(0);
        tail_.store(0);
        stop_.store(false);
        ring_.assign((size_t)kRingFrames * 2, 0.0f);

        if (::lseek(fd_, 0, SEEK_SET) < 0) { /* fd no-seekable: seguimos igual */ }
        uint8_t header[44];
        buildHeader(header, sampleRate_, 0);
        if (!writeAll(header, sizeof(header))) {
            ::close(fd_); fd_ = -1;
            return false;
        }

        thread_ = std::thread(&WavRecorder::run, this);
        active_.store(true, std::memory_order_release);
        return true;
    }

    bool isActive() const { return active_.load(std::memory_order_acquire); }

    /// Audio thread. `interleaved` = L,R,L,R…
    void push(const float *interleaved, int frames) {
        if (!active_.load(std::memory_order_acquire)) return;
        uint64_t h = head_.load(std::memory_order_relaxed);
        uint64_t t = tail_.load(std::memory_order_acquire);
        if ((uint64_t)kRingFrames - (h - t) < (uint64_t)frames) return;  // overflow: descarta
        for (int i = 0; i < frames; ++i) {
            size_t idx = (size_t)((h + (uint64_t)i) & (uint64_t)kRingMask);
            ring_[idx * 2]     = interleaved[i * 2];
            ring_[idx * 2 + 1] = interleaved[i * 2 + 1];
        }
        head_.store(h + (uint64_t)frames, std::memory_order_release);
    }

    void stop() {
        if (!thread_.joinable()) return;
        active_.store(false, std::memory_order_release);
        stop_.store(true, std::memory_order_release);
        thread_.join();

        uint8_t header[44];
        buildHeader(header, sampleRate_, dataBytes_);
        if (::lseek(fd_, 0, SEEK_SET) >= 0)
            writeAll(header, sizeof(header));
        ::close(fd_);
        fd_ = -1;
    }

private:
    static constexpr int kRingFrames = 1 << 18;           // ≈ 5.4 s a 48 kHz
    static constexpr int kRingMask   = kRingFrames - 1;

    static void putU32(uint8_t *p, uint32_t v) {
        p[0] = (uint8_t)(v & 0xFF);
        p[1] = (uint8_t)((v >> 8) & 0xFF);
        p[2] = (uint8_t)((v >> 16) & 0xFF);
        p[3] = (uint8_t)((v >> 24) & 0xFF);
    }
    static void putU16(uint8_t *p, uint16_t v) {
        p[0] = (uint8_t)(v & 0xFF);
        p[1] = (uint8_t)((v >> 8) & 0xFF);
    }
    static void buildHeader(uint8_t *h, uint32_t sampleRate, uint32_t dataBytes) {
        memcpy(h + 0, "RIFF", 4);
        putU32(h + 4, 36 + dataBytes);
        memcpy(h + 8, "WAVE", 4);
        memcpy(h + 12, "fmt ", 4);
        putU32(h + 16, 16);
        putU16(h + 20, 1);                 // PCM
        putU16(h + 22, 2);                 // estéreo
        putU32(h + 24, sampleRate);
        putU32(h + 28, sampleRate * 4);    // byte rate
        putU16(h + 32, 4);                 // block align
        putU16(h + 34, 16);                // bits
        memcpy(h + 36, "data", 4);
        putU32(h + 40, dataBytes);
    }

    bool writeAll(const void *data, size_t bytes) {
        const uint8_t *p = (const uint8_t *)data;
        while (bytes > 0) {
            ssize_t w = ::write(fd_, p, bytes);
            if (w <= 0) return false;
            p += w;
            bytes -= (size_t)w;
        }
        return true;
    }

    void run() {
        constexpr int kBlock = 4096;
        std::vector<int16_t> out((size_t)kBlock * 2);
        while (true) {
            uint64_t h = head_.load(std::memory_order_acquire);
            uint64_t t = tail_.load(std::memory_order_relaxed);
            uint64_t avail = h - t;
            if (avail == 0) {
                if (stop_.load(std::memory_order_acquire)) break;
                std::this_thread::sleep_for(std::chrono::milliseconds(5));
                continue;
            }
            int n = (int)std::min<uint64_t>(avail, (uint64_t)kBlock);
            for (int i = 0; i < n; ++i) {
                size_t idx = (size_t)((t + (uint64_t)i) & (uint64_t)kRingMask);
                for (int c = 0; c < 2; ++c) {
                    float v = ring_[idx * 2 + (size_t)c];
                    v = std::max(-1.0f, std::min(1.0f, v));
                    out[(size_t)i * 2 + (size_t)c] = (int16_t)lrintf(v * 32767.0f);
                }
            }
            if (writeAll(out.data(), (size_t)n * 4))
                dataBytes_ += (uint32_t)n * 4u;
            tail_.store(t + (uint64_t)n, std::memory_order_release);
        }
    }

    int fd_ = -1;
    uint32_t sampleRate_ = 48000;
    uint32_t dataBytes_ = 0;
    std::vector<float> ring_;
    std::atomic<uint64_t> head_{0};
    std::atomic<uint64_t> tail_{0};
    std::atomic<bool> active_{false};
    std::atomic<bool> stop_{false};
    std::thread thread_;
};

// ═════════════════════════════════════════════════════════════════════════════
//  Audio de salida con Oboe
// ═════════════════════════════════════════════════════════════════════════════

static std::atomic<VitalCore *> gCore{nullptr};
static WavRecorder gRecorder;

static std::mutex gStreamMutex;
static std::shared_ptr<oboe::AudioStream> gStream;
static std::atomic<bool> gWantAudio{false};

class OutCallback;
static std::shared_ptr<OutCallback> gCallback;
static bool openAndStartLocked();

class OutCallback final : public oboe::AudioStreamDataCallback,
                          public oboe::AudioStreamErrorCallback {
public:
    oboe::DataCallbackResult onAudioReady(oboe::AudioStream * /*stream*/,
                                          void *audioData,
                                          int32_t numFrames) override {
        const ScopedNoDenormals noDenormals;
        float *out = static_cast<float *>(audioData);
        VitalCore *core = gCore.load(std::memory_order_acquire);
        if (!core) {
            memset(out, 0, (size_t)numFrames * 2 * sizeof(float));
            return oboe::DataCallbackResult::Continue;
        }

        int done = 0;
        while (done < numFrames) {
            int n = std::min((int)kCbChunk, (int)numFrames - done);
            core->render(left_, right_, n);
            float *dst = out + (size_t)done * 2;
            for (int i = 0; i < n; ++i) {
                dst[i * 2]     = left_[i];
                dst[i * 2 + 1] = right_[i];
            }
            done += n;
        }
        gRecorder.push(out, numFrames);
        return oboe::DataCallbackResult::Continue;
    }

    void onErrorAfterClose(oboe::AudioStream * /*stream*/, oboe::Result error) override {
        if (error == oboe::Result::ErrorDisconnected && gWantAudio.load()) {
            std::lock_guard<std::mutex> lock(gStreamMutex);
            gStream.reset();
            openAndStartLocked();
        }
    }

private:
    static constexpr int kCbChunk = 1024;
    float left_[kCbChunk];
    float right_[kCbChunk];
};

/// Caller holds gStreamMutex.
static bool openAndStartLocked() {
    VitalCore *core = gCore.load();
    if (!core) return false;
    if (!gCallback) gCallback = std::make_shared<OutCallback>();

    oboe::AudioStreamBuilder builder;
    builder.setDirection(oboe::Direction::Output)
        ->setPerformanceMode(oboe::PerformanceMode::LowLatency)
        ->setSharingMode(oboe::SharingMode::Exclusive)
        ->setFormat(oboe::AudioFormat::Float)
        ->setChannelCount(2)
        ->setUsage(oboe::Usage::Media)
        ->setSampleRate(core->_sampleRate)
        ->setSampleRateConversionQuality(oboe::SampleRateConversionQuality::Medium)
        ->setDataCallback(gCallback)
        ->setErrorCallback(gCallback);

    oboe::Result r = builder.openStream(gStream);
    if (r != oboe::Result::OK) {
        LOGE("openStream falló: %s", oboe::convertToText(r));
        gStream.reset();
        return false;
    }

    // engine.process(64) ANTES de arrancar Oboe: suena desde la primera tecla.
    core->warmUp();

    r = gStream->requestStart();
    if (r != oboe::Result::OK) {
        LOGE("requestStart falló: %s", oboe::convertToText(r));
        gStream->close();
        gStream.reset();
        return false;
    }
    LOGI("Oboe OK: %d Hz, burst %d", gStream->getSampleRate(), gStream->getFramesPerBurst());
    return true;
}

static void stopAudioLocked() {
    gWantAudio.store(false);
    if (gStream) {
        gStream->requestStop();
        gStream->close();
        gStream.reset();
    }
}

// ═════════════════════════════════════════════════════════════════════════════
//  Helpers JNI
// ═════════════════════════════════════════════════════════════════════════════

static std::string jToStr(JNIEnv *env, jstring s) {
    if (!s) return std::string();
    const char *c = env->GetStringUTFChars(s, nullptr);
    std::string r(c ? c : "");
    if (c) env->ReleaseStringUTFChars(s, c);
    return r;
}

static std::vector<float> jToFloats(JNIEnv *env, jfloatArray a) {
    if (!a) return {};
    jsize n = env->GetArrayLength(a);
    std::vector<float> v((size_t)n);
    if (n > 0) env->GetFloatArrayRegion(a, 0, n, v.data());
    return v;
}

static std::string jBytesToStr(JNIEnv *env, jbyteArray a) {
    if (!a) return std::string();
    jsize n = env->GetArrayLength(a);
    std::string s((size_t)n, '\0');
    if (n > 0) env->GetByteArrayRegion(a, 0, n, reinterpret_cast<jbyte *>(&s[0]));
    return s;
}

/// Array vacío (equivale a NSData vacío).
static jfloatArray jFloatArray(JNIEnv *env, const std::vector<float> &v) {
    jfloatArray a = env->NewFloatArray((jsize)v.size());
    if (a && !v.empty()) env->SetFloatArrayRegion(a, 0, (jsize)v.size(), v.data());
    return a;
}

/// null si está vacío (equivale a `nil` en iOS).
static jfloatArray jFloatArrayOrNull(JNIEnv *env, const std::vector<float> &v) {
    if (v.empty()) return nullptr;
    return jFloatArray(env, v);
}

static jbyteArray jByteArray(JNIEnv *env, const std::string &s) {
    jbyteArray a = env->NewByteArray((jsize)s.size());
    if (a && !s.empty())
        env->SetByteArrayRegion(a, 0, (jsize)s.size(), reinterpret_cast<const jbyte *>(s.data()));
    return a;
}

static jobjectArray jStringArray(JNIEnv *env, const std::vector<std::string> &v) {
    jclass cls = env->FindClass("java/lang/String");
    jobjectArray arr = env->NewObjectArray((jsize)v.size(), cls, nullptr);
    for (size_t i = 0; i < v.size(); ++i) {
        jstring s = env->NewStringUTF(v[i].c_str());
        env->SetObjectArrayElement(arr, (jsize)i, s);
        env->DeleteLocalRef(s);
    }
    env->DeleteLocalRef(cls);
    return arr;
}

static jobjectArray jFrameList(JNIEnv *env, const FrameList &frames) {
    jclass cls = env->FindClass("[F");
    jobjectArray arr = env->NewObjectArray((jsize)frames.size(), cls, nullptr);
    for (size_t i = 0; i < frames.size(); ++i) {
        jfloatArray f = jFloatArray(env, frames[i]);
        env->SetObjectArrayElement(arr, (jsize)i, f);
        env->DeleteLocalRef(f);
    }
    env->DeleteLocalRef(cls);
    return arr;
}

#define JFN(ret, name) extern "C" JNIEXPORT ret JNICALL Java_com_vitalsynth_VitalEngineWrapper_##name
#define CORE_OR(retval) VitalCore *c = gCore.load(std::memory_order_acquire); if (!c) return retval
#define CORE_VOID       VitalCore *c = gCore.load(std::memory_order_acquire); if (!c) return

// ═════════════════════════════════════════════════════════════════════════════
//  Ciclo de vida / audio / grabación
// ═════════════════════════════════════════════════════════════════════════════

/// initWithSampleRate:
JFN(void, create)(JNIEnv *, jobject, jdouble sampleRate) {
    if (gCore.load()) return;
    gCore.store(new VitalCore(sampleRate), std::memory_order_release);
}

JFN(void, destroy)(JNIEnv *, jobject) {
    gRecorder.stop();
    {
        std::lock_guard<std::mutex> lock(gStreamMutex);
        stopAudioLocked();
    }
    VitalCore *c = gCore.exchange(nullptr);
    delete c;
}

/// Abre Oboe, hace engine.process(64) y arranca el stream.
JFN(jboolean, startAudio)(JNIEnv *, jobject) {
    std::lock_guard<std::mutex> lock(gStreamMutex);
    if (!gCore.load()) return JNI_FALSE;
    if (gStream) return JNI_TRUE;
    gWantAudio.store(true);
    bool ok = openAndStartLocked();
    if (!ok) gWantAudio.store(false);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JFN(void, stopAudio)(JNIEnv *, jobject) {
    gRecorder.stop();
    std::lock_guard<std::mutex> lock(gStreamMutex);
    stopAudioLocked();
}

JFN(jint, streamSampleRate)(JNIEnv *, jobject) {
    std::lock_guard<std::mutex> lock(gStreamMutex);
    return gStream ? gStream->getSampleRate() : 0;
}

/// `fd` = descriptor abierto por Kotlin en Descargas (detachFd). Native toma
/// posesión y lo cierra en stopRecording.
JFN(jboolean, startRecording)(JNIEnv *, jobject, jint fd) {
    int sr = 0;
    {
        std::lock_guard<std::mutex> lock(gStreamMutex);
        if (!gStream) { if (fd >= 0) ::close(fd); return JNI_FALSE; }
        sr = gStream->getSampleRate();
    }
    return gRecorder.start(fd, sr) ? JNI_TRUE : JNI_FALSE;
}

JFN(void, stopRecording)(JNIEnv *, jobject) {
    gRecorder.stop();
}

JFN(jboolean, isRecording)(JNIEnv *, jobject) {
    return gRecorder.isActive() ? JNI_TRUE : JNI_FALSE;
}

// ═════════════════════════════════════════════════════════════════════════════
//  API 1:1 con VitalEngineWrapper.h
// ═════════════════════════════════════════════════════════════════════════════

JFN(void, noteOn)(JNIEnv *, jobject, jint note, jfloat velocity, jint channel) {
    CORE_VOID; c->noteOn(note, velocity, channel);
}
JFN(void, noteOff)(JNIEnv *, jobject, jint note, jfloat lift, jint channel) {
    CORE_VOID; c->noteOff(note, lift, channel);
}
JFN(void, allNotesOff)(JNIEnv *, jobject) {
    CORE_VOID; c->allNotesOff();
}
JFN(void, setPitchWheel)(JNIEnv *, jobject, jfloat value, jint channel) {
    CORE_VOID; c->setPitchWheel(value, channel);
}
JFN(void, setModWheel)(JNIEnv *, jobject, jfloat value, jint channel) {
    CORE_VOID; c->setModWheel(value, channel);
}

JFN(void, setParameter)(JNIEnv *env, jobject, jstring name, jfloat value) {
    CORE_VOID; c->setParameter(jToStr(env, name), value);
}
JFN(void, checkOversampling)(JNIEnv *, jobject) {
    CORE_VOID; c->checkOversampling();
}
JFN(jfloat, getParameter)(JNIEnv *env, jobject, jstring name) {
    CORE_OR(0.0f); return c->getParameter(jToStr(env, name));
}
JFN(jobjectArray, allParameterNames)(JNIEnv *env, jobject) {
    CORE_OR(jStringArray(env, {})); return jStringArray(env, c->allParameterNames());
}

JFN(jfloat, tuneForOscillator)(JNIEnv *, jobject, jint osc) {
    CORE_OR(0.0f); return c->tuneForOscillator(osc);
}
JFN(void, setTune)(JNIEnv *, jobject, jfloat tune, jint osc) {
    CORE_VOID; c->setTune(tune, osc);
}

JFN(void, resetToInit)(JNIEnv *, jobject) {
    CORE_VOID; c->resetToInit();
}

JFN(void, loadDefaultWavetables)(JNIEnv *, jobject) {
    CORE_VOID; c->loadDefaultWavetables();
}

// ── Modulation ───────────────────────────────────────────────────────────────

JFN(jboolean, connectModulation)(JNIEnv *env, jobject, jstring source, jstring dest, jfloat amount) {
    CORE_OR(JNI_FALSE);
    return c->connectModulation(jToStr(env, source), jToStr(env, dest), amount) ? JNI_TRUE : JNI_FALSE;
}
JFN(void, setModulationAmount)(JNIEnv *env, jobject, jfloat amount, jstring source, jstring dest) {
    CORE_VOID; c->setModulationAmount(amount, jToStr(env, source), jToStr(env, dest));
}
JFN(void, setModulationBipolar)(JNIEnv *env, jobject, jboolean bipolar, jstring source, jstring dest) {
    CORE_VOID; c->setModulationBipolar(bipolar == JNI_TRUE, jToStr(env, source), jToStr(env, dest));
}
JFN(void, setModulationStereo)(JNIEnv *env, jobject, jboolean stereo, jstring source, jstring dest) {
    CORE_VOID; c->setModulationStereo(stereo == JNI_TRUE, jToStr(env, source), jToStr(env, dest));
}
JFN(void, setModulationBypass)(JNIEnv *env, jobject, jboolean bypass, jstring source, jstring dest) {
    CORE_VOID; c->setModulationBypass(bypass == JNI_TRUE, jToStr(env, source), jToStr(env, dest));
}
JFN(void, setModulationPower)(JNIEnv *env, jobject, jfloat power, jstring source, jstring dest) {
    CORE_VOID; c->setModulationPower(power, jToStr(env, source), jToStr(env, dest));
}
JFN(void, disconnectModulation)(JNIEnv *env, jobject, jstring source, jstring dest) {
    CORE_VOID; c->disconnectModulation(jToStr(env, source), jToStr(env, dest));
}
JFN(jobjectArray, modulationSourceNames)(JNIEnv *env, jobject) {
    CORE_OR(jStringArray(env, {})); return jStringArray(env, c->modulationSourceNames());
}
JFN(jobjectArray, modulationDestinationNames)(JNIEnv *env, jobject) {
    CORE_OR(jStringArray(env, {})); return jStringArray(env, c->modulationDestinationNames());
}
/// JSON array: [{source,destination,amount,bipolar,stereo,bypass,power,index}, …]
JFN(jstring, listModulationsJSON)(JNIEnv *env, jobject) {
    CORE_OR(env->NewStringUTF("[]")); return env->NewStringUTF(c->listModulationsJSON().c_str());
}

// ── Wavetables ───────────────────────────────────────────────────────────────

JFN(jboolean, loadWavetableFromJSON)(JNIEnv *env, jobject, jbyteArray json, jint osc) {
    CORE_OR(JNI_FALSE);
    return c->loadWavetableFromJSON(jBytesToStr(env, json), osc) ? JNI_TRUE : JNI_FALSE;
}
JFN(jboolean, loadWavetableFromSamples)(JNIEnv *env, jobject, jfloatArray samples, jint sampleRate, jint osc) {
    CORE_OR(JNI_FALSE);
    std::vector<float> v = jToFloats(env, samples);
    return c->loadWavetableFromSamples(v.data(), (int)v.size(), sampleRate, osc) ? JNI_TRUE : JNI_FALSE;
}
JFN(jstring, wavetableNameForOscillator)(JNIEnv *env, jobject, jint osc) {
    CORE_OR(env->NewStringUTF("")); return env->NewStringUTF(c->wavetableNameForOscillator(osc).c_str());
}
JFN(void, setWavetableName)(JNIEnv *env, jobject, jstring name, jint osc) {
    CORE_VOID; c->setWavetableName(jToStr(env, name), osc);
}
JFN(jobjectArray, getDisplayFrames)(JNIEnv *env, jobject, jint osc) {
    CORE_OR(jFrameList(env, {})); return jFrameList(env, c->getDisplayFrames(osc));
}
JFN(jfloatArray, getSampleDisplayBuffer)(JNIEnv *env, jobject) {
    CORE_OR(jFloatArray(env, {})); return jFloatArray(env, c->getSampleDisplayBuffer());
}

JFN(jint, waveformSize)(JNIEnv *, jobject) {
    CORE_OR(vital::WaveFrame::kWaveformSize); return c->waveformSize();
}
JFN(jint, maxWavetableFrames)(JNIEnv *, jobject) {
    CORE_OR(vital::kNumOscillatorWaveFrames); return c->maxWavetableFrames();
}
JFN(jint, numFramesForOscillator)(JNIEnv *, jobject, jint osc) {
    CORE_OR(0); return c->numFramesForOscillator(osc);
}
JFN(jboolean, setNumFrames)(JNIEnv *, jobject, jint numFrames, jint osc) {
    CORE_OR(JNI_FALSE); return c->setNumFrames(numFrames, osc) ? JNI_TRUE : JNI_FALSE;
}
JFN(jfloatArray, getFrameSamples)(JNIEnv *env, jobject, jint osc, jint frame) {
    CORE_OR(nullptr); return jFloatArrayOrNull(env, c->getFrameSamples(osc, frame));
}
JFN(jboolean, setFrameSamples)(JNIEnv *env, jobject, jfloatArray samples, jint osc, jint frame) {
    CORE_OR(JNI_FALSE);
    return c->setFrameSamples(jToFloats(env, samples), osc, frame) ? JNI_TRUE : JNI_FALSE;
}
JFN(jboolean, fillFrameWithShape)(JNIEnv *, jobject, jint shape, jint osc, jint frame) {
    CORE_OR(JNI_FALSE); return c->fillFrameWithShape(shape, osc, frame) ? JNI_TRUE : JNI_FALSE;
}
JFN(jboolean, fillAllFramesWithShape)(JNIEnv *, jobject, jint shape, jint osc) {
    CORE_OR(JNI_FALSE); return c->fillAllFramesWithShape(shape, osc) ? JNI_TRUE : JNI_FALSE;
}
JFN(jboolean, copyFrame)(JNIEnv *, jobject, jint from, jint to, jint osc) {
    CORE_OR(JNI_FALSE); return c->copyFrame(from, to, osc) ? JNI_TRUE : JNI_FALSE;
}
JFN(jboolean, commitWavetable)(JNIEnv *, jobject, jint osc) {
    CORE_OR(JNI_FALSE); return c->commitWavetable(osc) ? JNI_TRUE : JNI_FALSE;
}
JFN(jboolean, expandWavetableToFrames)(JNIEnv *, jobject, jint numFrames, jint osc, jboolean interpolate) {
    CORE_OR(JNI_FALSE);
    return c->expandWavetableToFrames(numFrames, osc, interpolate == JNI_TRUE) ? JNI_TRUE : JNI_FALSE;
}
JFN(jfloatArray, getFrameAmplitudes)(JNIEnv *env, jobject, jint osc, jint frame, jint harmonicCount) {
    CORE_OR(nullptr); return jFloatArrayOrNull(env, c->getFrameAmplitudes(osc, frame, harmonicCount));
}
JFN(jfloatArray, getFramePhases)(JNIEnv *env, jobject, jint osc, jint frame, jint harmonicCount) {
    CORE_OR(nullptr); return jFloatArrayOrNull(env, c->getFramePhases(osc, frame, harmonicCount));
}
/// `phases` puede ser null (conserva las fases existentes).
JFN(jboolean, setFrameSpectrumAmplitudes)(JNIEnv *env, jobject, jfloatArray amps, jfloatArray phases,
                                          jint osc, jint frame) {
    CORE_OR(JNI_FALSE);
    if (!amps) return JNI_FALSE;
    std::vector<float> a = jToFloats(env, amps);
    if (phases) {
        std::vector<float> p = jToFloats(env, phases);
        return c->setFrameSpectrumAmplitudes(a, &p, osc, frame) ? JNI_TRUE : JNI_FALSE;
    }
    return c->setFrameSpectrumAmplitudes(a, nullptr, osc, frame) ? JNI_TRUE : JNI_FALSE;
}
JFN(jboolean, normalizeFrame)(JNIEnv *, jobject, jint frame, jint osc, jboolean removeDC) {
    CORE_OR(JNI_FALSE); return c->normalizeFrame(frame, osc, removeDC == JNI_TRUE) ? JNI_TRUE : JNI_FALSE;
}
JFN(jboolean, interpolateFramesFrom)(JNIEnv *, jobject, jint from, jint to, jint mode, jint osc) {
    CORE_OR(JNI_FALSE); return c->interpolateFramesFrom(from, to, mode, osc) ? JNI_TRUE : JNI_FALSE;
}

// ── LFO shape editing ────────────────────────────────────────────────────────

JFN(jint, lfoPointCount)(JNIEnv *, jobject, jint lfo) {
    CORE_OR(0); return c->lfoPointCount(lfo);
}
JFN(jfloatArray, getLfoPoints)(JNIEnv *env, jobject, jint lfo) {
    CORE_OR(nullptr); return jFloatArrayOrNull(env, c->getLfoPoints(lfo));
}
JFN(jboolean, setLfoPoints)(JNIEnv *env, jobject, jint lfo, jfloatArray xy) {
    CORE_OR(JNI_FALSE); if (!xy) return JNI_FALSE;
    return c->setLfoPoints(lfo, jToFloats(env, xy)) ? JNI_TRUE : JNI_FALSE;
}
JFN(jboolean, setLfoPoint)(JNIEnv *, jobject, jint lfo, jint index, jfloat x, jfloat y) {
    CORE_OR(JNI_FALSE); return c->setLfoPoint(lfo, index, x, y) ? JNI_TRUE : JNI_FALSE;
}
JFN(jboolean, addLfoPoint)(JNIEnv *, jobject, jint lfo, jint afterIndex, jfloat x, jfloat y) {
    CORE_OR(JNI_FALSE); return c->addLfoPoint(lfo, afterIndex, x, y) ? JNI_TRUE : JNI_FALSE;
}
JFN(jboolean, removeLfoPoint)(JNIEnv *, jobject, jint lfo, jint index) {
    CORE_OR(JNI_FALSE); return c->removeLfoPoint(lfo, index) ? JNI_TRUE : JNI_FALSE;
}
JFN(jboolean, initLfoShape)(JNIEnv *, jobject, jint lfo, jint shape) {
    CORE_OR(JNI_FALSE); return c->initLfoShape(lfo, shape) ? JNI_TRUE : JNI_FALSE;
}
JFN(jfloatArray, getLfoPowers)(JNIEnv *env, jobject, jint lfo) {
    CORE_OR(nullptr); return jFloatArrayOrNull(env, c->getLfoPowers(lfo));
}
JFN(jboolean, setLfoPower)(JNIEnv *, jobject, jint lfo, jint index, jfloat value) {
    CORE_OR(JNI_FALSE); return c->setLfoPower(lfo, index, value) ? JNI_TRUE : JNI_FALSE;
}
JFN(jboolean, lfoSmooth)(JNIEnv *, jobject, jint lfo) {
    CORE_OR(JNI_FALSE); return c->lfoSmooth(lfo) ? JNI_TRUE : JNI_FALSE;
}
JFN(jboolean, setLfoSmooth)(JNIEnv *, jobject, jint lfo, jboolean enabled) {
    CORE_OR(JNI_FALSE); return c->setLfoSmooth(lfo, enabled == JNI_TRUE) ? JNI_TRUE : JNI_FALSE;
}
JFN(jboolean, flipLfoHorizontal)(JNIEnv *, jobject, jint lfo) {
    CORE_OR(JNI_FALSE); return c->flipLfoHorizontal(lfo) ? JNI_TRUE : JNI_FALSE;
}
JFN(jboolean, flipLfoVertical)(JNIEnv *, jobject, jint lfo) {
    CORE_OR(JNI_FALSE); return c->flipLfoVertical(lfo) ? JNI_TRUE : JNI_FALSE;
}
JFN(jfloatArray, getLfoDisplayBuffer)(JNIEnv *env, jobject, jint lfo) {
    CORE_OR(nullptr); return jFloatArrayOrNull(env, c->getLfoDisplayBuffer(lfo));
}
JFN(jbyteArray, getLfoStateJSON)(JNIEnv *env, jobject, jint lfo) {
    CORE_OR(nullptr);
    bool ok = false;
    std::string s = c->getLfoStateJSON(lfo, ok);
    return ok ? jByteArray(env, s) : nullptr;
}
JFN(jboolean, setLfoStateJSON)(JNIEnv *env, jobject, jint lfo, jbyteArray data) {
    CORE_OR(JNI_FALSE); return c->setLfoStateJSON(lfo, jBytesToStr(env, data)) ? JNI_TRUE : JNI_FALSE;
}

// ── Preset modulations / LFOs ────────────────────────────────────────────────

JFN(jint, loadModulationsFromPresetJSON)(JNIEnv *env, jobject, jbyteArray json) {
    CORE_OR(-1);
    std::string s = jBytesToStr(env, json);
    return c->loadModulationsFromPresetJSON(s.data(), s.size());
}
JFN(jint, loadLFOsFromPresetJSON)(JNIEnv *env, jobject, jbyteArray json) {
    CORE_OR(-1);
    std::string s = jBytesToStr(env, json);
    return c->loadLFOsFromPresetJSON(s.data(), s.size());
}
JFN(jboolean, loadModulationsAndLFOsFromPresetJSON)(JNIEnv *env, jobject, jbyteArray json) {
    CORE_OR(JNI_FALSE);
    std::string s = jBytesToStr(env, json);
    return c->loadModulationsAndLFOsFromPresetJSON(s.data(), s.size()) ? JNI_TRUE : JNI_FALSE;
}

// ── Sampler (SMP) ────────────────────────────────────────────────────────────

JFN(jboolean, loadSampleFromSamples)(JNIEnv *env, jobject, jfloatArray samples, jint sampleRate) {
    CORE_OR(JNI_FALSE);
    std::vector<float> v = jToFloats(env, samples);
    return c->loadSampleFromSamples(v.data(), (int)v.size(), sampleRate) ? JNI_TRUE : JNI_FALSE;
}
/// Bytes float32 empaquetados (loadSampleFromData:).
JFN(jboolean, loadSampleFromData)(JNIEnv *env, jobject, jbyteArray floatData, jint sampleRate) {
    CORE_OR(JNI_FALSE);
    if (!floatData) return JNI_FALSE;
    std::string raw = jBytesToStr(env, floatData);
    int count = (int)(raw.size() / sizeof(float));
    if (count <= 0) return JNI_FALSE;
    std::vector<float> data((size_t)count);
    memcpy(data.data(), raw.data(), (size_t)count * sizeof(float));
    return c->loadSampleFromSamples(data.data(), count, sampleRate) ? JNI_TRUE : JNI_FALSE;
}

// ── Built-in noise and full wavetable frame helpers ──────────────────────────
#define JFN_EXT(ret, name) extern "C" JNIEXPORT ret JNICALL Java_com_vitalsynth_VitalNativeExt_##name

/// Ruido mono con loop sin clic: 0 = blanco, 1 = rosa, 2 = marrón.
/// Termina con DC fuera, crossfade de empalme y nivel RMS ≈ 0.25.
static std::vector<float> vitalGenerateNoise(int type, int count) {
    if (count <= 4096) return {};
    const int kXfade = 2048;
    const int total = count + kXfade;                 // el exceso se usa para el crossfade
    std::vector<float> raw((size_t)total);

    uint32_t s = 0x9E3779B9u ^ (uint32_t)std::chrono::steady_clock::now().time_since_epoch().count();
    if (s == 0) s = 1u;
    auto rnd = [&s]() -> float {                      // xorshift32 → [-1, 1)
        s ^= s << 13; s ^= s >> 17; s ^= s << 5;
        return (float)((double)s / 2147483648.0 - 1.0);
    };

    float b0 = 0.0f, b1 = 0.0f, b2 = 0.0f, brown = 0.0f;
    for (int i = 0; i < total; ++i) {
        const float w = rnd();
        float v;
        if (type == 1) {                              // rosa (Paul Kellet, versión económica)
            b0 = 0.99765f * b0 + w * 0.0990460f;
            b1 = 0.96300f * b1 + w * 0.2965164f;
            b2 = 0.57000f * b2 + w * 1.0526913f;
            v = b0 + b1 + b2 + w * 0.1848f;
        } else if (type == 2) {                       // marrón (integrador con fuga)
            brown = (brown + 0.02f * w) / 1.02f;
            v = brown * 3.5f;
        } else {                                      // blanco
            v = w;
        }
        raw[(size_t)i] = v;
    }

    // Crossfade equal-power: el inicio se mezcla con la cola descartada → empalme sin clic.
    std::vector<float> out((size_t)count);
    for (int i = 0; i < count; ++i) out[(size_t)i] = raw[(size_t)i];
    for (int i = 0; i < kXfade; ++i) {
        const float t = (float)i / (float)kXfade;
        const float a = std::sin(t * 1.5707963f);
        const float b = std::cos(t * 1.5707963f);
        out[(size_t)i] = raw[(size_t)i] * a + raw[(size_t)(count + i)] * b;
    }

    // Quitar DC y llevar a RMS ≈ 0.25 (sin pasar de ±0.98).
    double mean = 0.0;
    for (float v : out) mean += v;
    mean /= (double)count;
    double sq = 0.0;
    for (float &v : out) { v -= (float)mean; sq += (double)v * (double)v; }
    const double rms = std::sqrt(sq / (double)count);
    const float gain = rms > 1.0e-9 ? (float)(0.25 / rms) : 1.0f;
    for (float &v : out) v = std::max(-0.98f, std::min(0.98f, v * gain));
    return out;
}

/// type: 0 = WHITE · 1 = PINK · 2 = BROWN. Carga el ruido en el sampler (SMP) y
/// devuelve el buffer de display (256 puntos) para dibujar la onda; null si falla.
/// El loop (sample_loop = 1) lo activa Kotlin.
JFN_EXT(jfloatArray, loadBuiltInNoise)(JNIEnv *env, jobject, jint type) {
    CORE_OR(nullptr);
    if (type < 0 || type > 2) return nullptr;

    constexpr int kNoiseRate  = 44100;
    constexpr int kNoiseCount = kNoiseRate * 8;       // 8 s
    std::vector<float> data = vitalGenerateNoise((int)type, kNoiseCount);
    if (data.empty()) return nullptr;

    if (!c->loadSampleFromSamples(data.data(), (int)data.size(), kNoiseRate)) return nullptr;

    static const char *kNames[3] = { "White Noise", "Pink Noise", "Brown Noise" };
    if (!c->setLoadedSampleName(kNames[type])) return nullptr;
    return jFloatArray(env, c->getSampleDisplayBuffer());
}

/// Tabla completa del oscilador `osc` (0..2): numFrames × kWaveformSize (2048) floats
/// concatenados, frame 0 primero. numFrames = length / 2048. null si no hay tabla.
JFN_EXT(jfloatArray, getWavetableFrameSamples)(JNIEnv *env, jobject, jint osc) {
    CORE_OR(nullptr);
    const int kSize = vital::WaveFrame::kWaveformSize;
    const int n = c->numFramesForOscillator(osc);
    if (n <= 0) return nullptr;

    std::vector<float> all((size_t)n * (size_t)kSize, 0.0f);
    for (int f = 0; f < n; ++f) {
        std::vector<float> fr = c->getFrameSamples(osc, f);
        if ((int)fr.size() >= kSize)
            std::copy(fr.begin(), fr.begin() + kSize, all.begin() + (size_t)f * (size_t)kSize);
    }
    return jFloatArray(env, all);
}

/// Reemplaza la tabla del oscilador `osc` por `numFrames` frames de 2048 samples
/// (concatenados). Hace FFT por frame, postProcess y markUsed igual que
/// loadWavetableFromSamples (publicación atómica, sin bloquear el hilo de audio).
JFN_EXT(jboolean, applyWavetableFrameSamples)(JNIEnv *env, jobject, jint osc, jfloatArray samples, jint numFrames) {
    CORE_OR(JNI_FALSE);
    if (!samples) return JNI_FALSE;
    const int kSize = vital::WaveFrame::kWaveformSize;
    const int n = std::max(1, std::min((int)numFrames, vital::kNumOscillatorWaveFrames));

    std::vector<float> v = jToFloats(env, samples);
    if ((int)v.size() < n * kSize) return JNI_FALSE;
    v.resize((size_t)n * (size_t)kSize);
    for (float &x : v)
        if (!std::isfinite(x)) x = 0.0f;

    return c->loadWavetableFromSamples(v.data(), (int)v.size(), 44100, osc) ? JNI_TRUE : JNI_FALSE;
}

// ── NoiseSamplerBridge (sample import from synthesized noise / WAV) ───────────

extern "C" JNIEXPORT jboolean JNICALL
Java_com_vitalsynth_NoiseSamplerBridge_loadSamples(
        JNIEnv *env, jobject, jfloatArray samples, jint sampleRate, jstring sampleName) {
    CORE_OR(JNI_FALSE);
    if (!samples) return JNI_FALSE;

    std::vector<float> data = jToFloats(env, samples);
    if (data.empty() || sampleRate <= 0) return JNI_FALSE;

    if (!c->loadSampleFromSamples(data.data(), (int)data.size(), sampleRate))
        return JNI_FALSE;

    const std::string name = jToStr(env, sampleName);
    if (!name.empty() && !c->setLoadedSampleName(name))
        return JNI_FALSE;

    return JNI_TRUE;
}


// ── SerumBridge (ENV / LFO / MATRIX de Serum; declaraciones en SerumLfoLibrary.kt) ────────────────────────────────
#define JFN_SB(ret, name) extern "C" JNIEXPORT ret JNICALL Java_com_vitalsynth_SerumBridge_##name

JFN_SB(jboolean, applyLfoShape)(JNIEnv *env, jobject, jint lfo, jfloatArray xyc, jboolean smooth) {
    CORE_OR(JNI_FALSE);
    if (!xyc) return JNI_FALSE;
    return c->applyLfoShape(lfo, jToFloats(env, xyc), smooth == JNI_TRUE) ? JNI_TRUE : JNI_FALSE;
}
JFN_SB(jfloatArray, lfoCalibration)(JNIEnv *env, jobject) {
    CORE_OR(nullptr);
    return jFloatArrayOrNull(env, c->lfoCalibration());
}
JFN_SB(jstring, matrixRowsJSON)(JNIEnv *env, jobject) {
    CORE_OR(env->NewStringUTF("[]"));
    return env->NewStringUTF(c->matrixRowsJSON().c_str());
}
JFN_SB(void, matrixSetAmount)(JNIEnv *env, jobject, jstring source, jstring destination, jfloat amount) {
    CORE_VOID; c->matrixSetAmount(jToStr(env, source), jToStr(env, destination), amount);
}
JFN_SB(jboolean, matrixSetAux)(JNIEnv *env, jobject, jstring source, jstring destination, jstring auxSource) {
    CORE_OR(JNI_FALSE);
    return c->matrixSetAux(jToStr(env, source), jToStr(env, destination), jToStr(env, auxSource)) ? JNI_TRUE : JNI_FALSE;
}
JFN_SB(void, matrixSetAuxPower)(JNIEnv *env, jobject, jstring source, jstring destination, jfloat power) {
    CORE_VOID; c->matrixSetAuxPower(jToStr(env, source), jToStr(env, destination), power);
}
JFN_SB(void, matrixSetInvert)(JNIEnv *env, jobject, jstring source, jstring destination, jboolean invert) {
    CORE_VOID; c->matrixSetInvert(jToStr(env, source), jToStr(env, destination), invert == JNI_TRUE);
}
