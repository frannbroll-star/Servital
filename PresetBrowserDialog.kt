package com.vitalsynth

import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.launch
import kotlin.math.roundToInt
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

private data class BrowserPreset(
    val file: File,
    val name: String,
    val author: String,
    val style: String,
    val notes: String,
    val favorite: Boolean,
    val folder: String
)

private val presetFolders = listOf("ALL", "FAVORITES", "INIT", "USER", "FACTORY")
private val presetStyles = listOf("BASS", "LEAD", "KEYS", "PAD", "PERC", "SEQ", "SFX", "TEMPLATE")

private const val PRESET_FORMAT = 2

private fun isModSlotParam(name: String) = name.startsWith("modulation_")

/**
 * Formato 2: valores CRUDOS del motor (lo que el motor entiende) + snapshot de la UI +
 * forma de los LFOs + modulaciones del motor + nombres de wavetables.
 * Antes se guardaba synth.f(key) (escala de UI, o 0 si la clave no existe en la UI) y al cargar
 * se enviaba al motor como si fuera crudo: cutoff 0.75 como nota MIDI, polyphony 0 = sin voces.
 */
fun SynthState.presetToJSON(name: String): JSONObject {
    val settings = JSONObject()
    engine.parameterNames().forEach { key ->
        if (isModSlotParam(key)) return@forEach
        val v = runCatching { engine.getRawParam(key) }.getOrDefault(Float.NaN)
        if (v.isFinite()) settings.put(key, v.toDouble())
    }
    val ui = JSONObject()
    uiSnapshot().forEach { (k, v) -> if (v.isFinite()) ui.put(k, v.toDouble()) }
    val lfos = JSONArray()
    for (i in 0 until 8) lfos.put(engine.lfoStateJson(i) ?: "")
    val mods = runCatching { JSONArray(engine.listModulationsJSON()) }.getOrDefault(JSONArray())
    val wts = JSONArray()
    for (i in 0 until 3) wts.put(wavetableNames.getOrNull(i) ?: "")
    return JSONObject().apply {
        put("format", PRESET_FORMAT)
        put("name", name)
        put("author", "")
        put("comments", "")
        put("settings", settings)
        put("ui", ui)
        put("lfo_states", lfos)
        put("engine_modulations", mods)
        put("wavetables", wts)
    }
}

private val modSlotDestRegex = Regex("modulation_(\\d+)_(.+)")

/**
 * Restaura las modulaciones guardadas por [presetToJSON] (engine.listModulationsJSON).
 * Esa lista sale ordenada por (fuente, destino), no por slot, y los slots se reasignan en el orden de creación: una fuente
 * aux (destino modulation_K_amount) apuntaba al slot K de ANTES de guardar. Por eso las rutas se restauran en el orden de
 * `index` y a cada destino modulation_K_* se le cambia K por el slot que hoy ocupa la ruta principal correspondiente.
 */
private fun SynthState.restoreEngineModulations(saved: JSONArray) {
    var pending = (0 until saved.length()).mapNotNull { saved.optJSONObject(it) }
        .filter { it.optString("source").isNotBlank() && it.optString("destination").isNotBlank() }
        .sortedBy { it.optInt("index", Int.MAX_VALUE) }
    val newSlotOfSaved = HashMap<Int, Int>()   // slot guardado (1-based) -> slot actual (1-based)
    while (pending.isNotEmpty()) {
        val deferred = ArrayList<JSONObject>()
        for (m in pending) {
            val source = m.optString("source")
            val savedDest = m.optString("destination")
            var dest = savedDest
            val slotDest = modSlotDestRegex.matchEntire(savedDest)
            if (slotDest != null) {
                val slot = newSlotOfSaved[slotDest.groupValues[1].toInt()]
                if (slot == null) { deferred += m; continue }   // su ruta principal aún no se restauró
                dest = "modulation_${slot}_${slotDest.groupValues[2]}"
            }
            engine.restoreModulation(
                source, dest, m.optDouble("amount", 0.0).toFloat(),
                m.optBoolean("bipolar", false), m.optBoolean("stereo", false),
                m.optBoolean("bypass", false), m.optDouble("power", 0.0).toFloat()
            )
            val savedIndex = m.optInt("index", -1)
            if (savedIndex >= 0) {
                val now = runCatching { JSONArray(engine.listModulationsJSON()) }.getOrNull() ?: continue
                for (i in 0 until now.length()) {
                    val r = now.optJSONObject(i) ?: continue
                    if (r.optString("source") == source && r.optString("destination") == dest) {
                        newSlotOfSaved[savedIndex + 1] = r.optInt("index", savedIndex) + 1
                        break
                    }
                }
            }
        }
        if (deferred.size == pending.size) break   // sin progreso: apuntan a un slot que no existe
        pending = deferred
    }
}

/** Devuelve null si cargó bien, o el mensaje de error. */
suspend fun SynthState.loadPresetFromJSON(context: Context, json: String): String? {
    return try {
        val root = JSONObject(json)
        val settings = root.optJSONObject("settings") ?: root
        val isOwn = root.optInt("format", 1) >= PRESET_FORMAT
        if (!isOwn && root.optJSONArray("modulations") != null) {
            // formato viejo propio (valores en escala UI): no es seguro cargarlo
            return "Preset en formato viejo: cargalo con el sonido original y volvé a guardarlo"
        }

        val raw = LinkedHashMap<String, Float>()
        val keys = settings.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            if (isModSlotParam(key)) continue
            val n = when (val v = settings.opt(key)) {
                is Number -> v.toFloat()
                is Boolean -> if (v) 1f else 0f
                else -> null
            } ?: continue
            if (!n.isFinite()) continue
            if (key == "polyphony" && n < 1f) continue
            raw[key] = n
        }
        val savedUi = HashMap<String, Float>()
        root.optJSONObject("ui")?.let { u ->
            u.keys().forEach { k -> u.optDouble(k).toFloat().takeIf { it.isFinite() }?.let { savedUi[k] = it } }
        }

        engine.allNotesOff()
        resetToInit()

        // Wavetables
        val wts = root.optJSONArray("wavetables")
        for (i in 0 until 3) {
            val label = wts?.optString(i, "").orEmpty()
            if (label.isBlank()) continue
            val ok = loadEmbeddedWavetableByLabel(context, i + 1, label)
            if (ok) {
                wavetableNames[i] = label
            } else {
                embeddedWavetableFallback(label)?.let {
                    engine.setParam("osc_${i + 1}_waveform", it.toFloat())
                    wavetableNames[i] = label
                    WavetableCache.invalidate(i)
                }
            }
        }
        for (i in 1..3) {
            if ((wavetableNames.getOrNull(i - 1) ?: "").isBlank()) {
                savedUi["osc_${i}_waveform"]?.let { engine.setParam("osc_${i}_waveform", it.roundToInt().toFloat()) }
            }
        }

        // Valores crudos directo al motor
        raw.forEach { (k, v) -> engine.setRawParam(k, v) }

        // Formas de LFO
        root.optJSONArray("lfo_states")?.let { arr ->
            for (i in 0 until minOf(8, arr.length())) {
                val s = arr.optString(i, "")
                if (s.isNotBlank()) engine.applyLfoStateJson(i, s)
            }
        }

        // UI: inverso de los mapeos y luego snapshot guardado (prevalece)
        syncUiFromRaw(raw)
        restoreUi(savedUi)

        val own = root.optJSONArray("engine_modulations")

        // Destinos de LFO rápidos: solo se rearman los chips cuya ruta figura en las modulaciones guardadas (un chip que el
        // usuario había apagado no debe volver a encenderse) e incluye el chip 0 (F1 CUT). El monto lo pisa el restore de abajo.
        if (own != null) {
            for (n in 1..8) {
                val target = savedUi["lfo_${n}_target"]?.roundToInt() ?: continue
                val base = lfoTargetDestinations.getOrNull(target) ?: continue
                val dests = HashSet<String>().apply {
                    add(base)
                    Regex("filter_([12])_cutoff").matchEntire(base)?.let { add("filter_${it.groupValues[1]}_formant_x") }
                }
                val wasSaved = (0 until own.length()).any { i ->
                    val m = own.optJSONObject(i)
                    m != null && m.optString("source") == "lfo_$n" && m.optString("destination") in dests
                }
                if (!wasSaved) continue
                engine.setParam("lfo_${n}_amount", f("lfo_${n}_amount", if (n == 1) 0.3f else 0f))
                engine.setLfoTarget(n - 1, target)
            }
        }

        // Modulaciones
        if (own != null) {
            restoreEngineModulations(own)
        } else {
            engine.loadPresetModulationsAndLfos(json)
        }
        applyEngineModulations(engine.listModulationsJSON())
        null
    } catch (t: Throwable) {
        t.message ?: t.javaClass.simpleName
    }
}

@Composable
fun PresetBrowserDialog(
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val synth = LocalSynth.current
    val scope = rememberCoroutineScope()
    val presetDir = remember { File(context.filesDir, "presets").apply { mkdirs() } }

    var folder by remember { mutableStateOf("ALL") }
    var search by remember { mutableStateOf("") }
    var selected by remember { mutableStateOf<BrowserPreset?>(null) }
    var presets by remember { mutableStateOf(emptyList<BrowserPreset>()) }
    var presetName by remember { mutableStateOf("") }
    var saveDialog by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }

    fun readPreset(file: File): BrowserPreset? = try {
        val json = JSONObject(file.readText())
        val settings = json.optJSONObject("settings") ?: JSONObject()
        val name = json.optString("name", file.nameWithoutExtension)
        val author = json.optString("author", settings.optString("author", ""))
        val style = json.optString("style", settings.optString("style", ""))
        val notes = json.optString("comments", json.optString("notes", ""))
        val isFactory = file.parentFile?.name.equals("factory", true)
        BrowserPreset(
            file, name, author, style.uppercase(Locale.ROOT), notes,
            file.nameWithoutExtension in context.getSharedPreferences("preset_browser", 0)
                .getStringSet("favorites", emptySet()).orEmpty(),
            if (name.equals("Init", true)) "INIT" else if (isFactory) "FACTORY" else "USER"
        )
    } catch (_: Throwable) {
        null
    }

    fun refresh() {
        presets = presetDir.walkTopDown()
            .filter { it.isFile && it.extension.equals("vital", true) }
            .mapNotNull(::readPreset)
            .sortedBy { it.name.lowercase(Locale.ROOT) }
            .toList()
        if (selected != null) selected = presets.firstOrNull { it.file == selected?.file }
    }

    LaunchedEffect(Unit) { refresh() }

    val importLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            runCatching {
                val displayName = context.contentResolver.query(
                    uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME),
                    null, null, null
                )?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else null
                } ?: "Imported_${System.currentTimeMillis()}.vital"
                val safeName = displayName.substringAfterLast('/').substringAfterLast('\\')
                    .let { if (it.endsWith(".vital", true)) it else "$it.vital" }
                val target = File(presetDir, safeName)
                context.contentResolver.openInputStream(uri)?.use { input ->
                    target.outputStream().use { output -> input.copyTo(output) }
                } ?: error("No se pudo abrir el archivo")
                refresh()
                selected = presets.firstOrNull { it.file == target } ?: readPreset(target)
                status = "PRESET IMPORTADO"
            }.onFailure { status = "ERROR AL IMPORTAR: ${it.message ?: "archivo inválido"}" }
        }
    }

    val visiblePresets = presets.filter { preset ->
        val matchesFolder = when (folder) {
            "ALL" -> true
            "FAVORITES" -> preset.favorite
            else -> preset.folder == folder
        }
        val query = search.trim()
        matchesFolder && (query.isEmpty() ||
            preset.name.contains(query, true) || preset.author.contains(query, true))
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Panel(
            modifier = modifier
                .fillMaxWidth(0.97f)
                .fillMaxHeight(0.88f)
        ) {
            Column(
                Modifier.fillMaxSize().background(VC.background).padding(10.dp)
            ) {
                Row(
                    Modifier.fillMaxWidth().height(34.dp)
                        .background(VC.headerBg).padding(horizontal = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Txt("PRESETS", size = 12f, color = VC.bodyText, letterSpacing = 2f)
                    Spacer(Modifier.weight(1f))
                    Box(
                        Modifier.size(28.dp).clip(RoundedCornerShape(3.dp))
                            .background(VC.bodyHeading).tap(onDismiss),
                        contentAlignment = Alignment.Center
                    ) { Txt("X", size = 12f, color = VC.bodyText) }
                }

                Spacer(Modifier.height(8.dp))

                Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    // FOLDERS
                    Column(
                        Modifier.width(132.dp).fillMaxHeight()
                            .background(VC.body).padding(7.dp)
                    ) {
                        Txt("FOLDERS", size = 8f, color = VC.labelText, letterSpacing = 1.4f)
                        Spacer(Modifier.height(8.dp))
                        presetFolders.forEach { item ->
                            val count = when (item) {
                                "ALL" -> presets.size
                                "FAVORITES" -> presets.count { it.favorite }
                                else -> presets.count { it.folder == item }
                            }
                            Row(
                                Modifier.fillMaxWidth().padding(vertical = 2.dp)
                                    .clip(RoundedCornerShape(3.dp))
                                    .background(if (folder == item) VC.bodyHeading else Color.Transparent)
                                    .tap { folder = item },
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Txt(
                                    item, size = 8f,
                                    color = if (folder == item) VC.accent else VC.bodyText,
                                    modifier = Modifier.weight(1f).padding(horizontal = 7.dp, vertical = 8.dp)
                                )
                                Txt("$count", size = 7f, color = VC.labelText,
                                    modifier = Modifier.padding(end = 7.dp))
                            }
                        }
                        Spacer(Modifier.weight(1f))
                        Txt("LOCAL PRESETS", size = 6.5f, color = VC.labelText)
                    }

                    // CENTER LIST
                    Column(
                        Modifier.weight(1.25f).fillMaxHeight()
                            .background(VC.body).padding(8.dp)
                    ) {
                        Txt("SEARCH", size = 7f, color = VC.labelText, letterSpacing = 1.2f)
                        Spacer(Modifier.height(4.dp))
                        BasicTextField(
                            value = search,
                            onValueChange = { search = it },
                            singleLine = true,
                            textStyle = androidx.compose.ui.text.TextStyle(
                                color = VC.bodyText, fontSize = 10.sp
                            ),
                            modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(3.dp))
                                .background(VC.widgetBg).padding(9.dp),
                            decorationBox = { inner ->
                                Box {
                                    if (search.isEmpty()) Txt("Search name or author…", 9f, VC.labelText)
                                    inner()
                                }
                            }
                        )
                        Spacer(Modifier.height(7.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Txt("PRESET NAME", 7f, VC.labelText, modifier = Modifier.weight(1f))
                            Txt("${visiblePresets.size} PRESETS", 7f, VC.labelText)
                        }
                        Spacer(Modifier.height(4.dp))
                        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())) {
                            visiblePresets.forEach { preset ->
                                val active = selected?.file == preset.file
                                Row(
                                    Modifier.fillMaxWidth().padding(vertical = 2.dp)
                                        .clip(RoundedCornerShape(3.dp))
                                        .background(if (active) VC.bodyHeading else VC.widgetBg)
                                        .border(1.dp, if (active) VC.accent.copy(alpha = .55f) else VC.panelEdge,
                                            RoundedCornerShape(3.dp))
                                        .tap { selected = preset }
                                        .padding(horizontal = 7.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Txt(preset.name, 9f,
                                        color = if (active) VC.accent else VC.bodyText,
                                        modifier = Modifier.weight(1f))
                                    Txt(preset.author.ifBlank { preset.folder }, 7f, VC.labelText,
                                        modifier = Modifier.width(72.dp), align = TextAlign.End)
                                    Spacer(Modifier.width(7.dp))
                                    Txt(
                                        if (preset.favorite) "★" else "☆", 13f,
                                        color = if (preset.favorite) VC.gold else VC.labelText,
                                        modifier = Modifier.tap {
                                            val prefs = context.getSharedPreferences("preset_browser", 0)
                                            val favorites = prefs.getStringSet("favorites", emptySet())
                                                .orEmpty().toMutableSet()
                                            if (!favorites.add(preset.file.nameWithoutExtension))
                                                favorites.remove(preset.file.nameWithoutExtension)
                                            prefs.edit().putStringSet("favorites", favorites).apply()
                                            refresh()
                                        }
                                    )
                                }
                            }
                            if (visiblePresets.isEmpty()) {
                                Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                                    Txt("NO PRESETS FOUND", 8f, VC.labelText)
                                }
                            }
                        }
                        Spacer(Modifier.height(7.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Chip("IMPORT .VITAL", false, VC.accent, modifier = Modifier.weight(1f),
                                size = 7f, onClick = { importLauncher.launch(arrayOf("*/*")) })
                            Chip("SAVE PRESET", false, VC.gold, modifier = Modifier.weight(1f),
                                size = 7f, onClick = {
                                    presetName = synth.patchName.ifBlank { "New Preset" }
                                    saveDialog = true
                                })
                        }
                    }

                    // RIGHT DETAILS
                    Column(
                        Modifier.weight(0.9f).fillMaxHeight()
                            .background(VC.body).padding(9.dp)
                    ) {
                        Txt("PRESET DETAILS", 8f, VC.labelText, letterSpacing = 1.2f)
                        Spacer(Modifier.height(9.dp))
                        Txt(selected?.name ?: "NO PRESET SELECTED", 11f, VC.bodyText, maxLines = 2)
                        Spacer(Modifier.height(12.dp))
                        Txt("STYLE", 7f, VC.labelText, letterSpacing = 1.2f)
                        Spacer(Modifier.height(6.dp))
                        var chosenStyle by remember(selected?.file) {
                            mutableStateOf(selected?.style?.takeIf { it in presetStyles } ?: "BASS")
                        }
                        presetStyles.chunked(2).forEach { pair ->
                            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                pair.forEach { style ->
                                    Chip(style, chosenStyle == style, VC.accent,
                                        modifier = Modifier.weight(1f), size = 7f, padH = 3.dp,
                                        onClick = { chosenStyle = style })
                                }
                            }
                            Spacer(Modifier.height(4.dp))
                        }
                        Spacer(Modifier.height(8.dp))
                        Txt("AUTHOR / NOTES", 7f, VC.labelText, letterSpacing = 1.1f)
                        Spacer(Modifier.height(5.dp))
                        Column(
                            Modifier.weight(1f).fillMaxWidth().clip(RoundedCornerShape(3.dp))
                                .background(VC.widgetBg).padding(8.dp)
                        ) {
                            Txt(selected?.author ?: "—", 8f, VC.bodyText)
                            Spacer(Modifier.height(7.dp))
                            Txt(selected?.notes?.ifBlank { "No notes" } ?: "Select a preset to view details.",
                                8f, VC.labelText, weight = FontWeight.Normal, maxLines = 12)
                        }
                        Spacer(Modifier.height(8.dp))
                        Chip(
                            "LOAD", selected != null, VC.accent,
                            modifier = Modifier.fillMaxWidth(), size = 10f, padV = 9.dp,
                            onClick = {
                                selected?.let { preset ->
                                    scope.launch {
                                        val error = runCatching {
                                            synth.loadPresetFromJSON(context, preset.file.readText())
                                        }.getOrElse { it.message ?: "error" }
                                        if (error == null) {
                                            synth.patchName = preset.name
                                            status = "LOADED: ${preset.name}"
                                            onDismiss()
                                        } else status = "ERROR AL CARGAR: $error"
                                    }
                                }
                            }
                        )
                    }
                }
                if (status.isNotBlank()) {
                    Spacer(Modifier.height(5.dp))
                    Txt(status, 7f, VC.accent, modifier = Modifier.fillMaxWidth())
                }
            }
        }
    }

    if (saveDialog) {
        AlertDialog(
            onDismissRequest = { saveDialog = false },
            containerColor = VC.body,
            title = { Txt("SAVE PRESET", 11f, VC.bodyText) },
            text = {
                Column {
                    Txt("PRESET NAME", 7f, VC.labelText)
                    Spacer(Modifier.height(5.dp))
                    BasicTextField(
                        value = presetName,
                        onValueChange = { presetName = it },
                        singleLine = true,
                        textStyle = androidx.compose.ui.text.TextStyle(color = VC.bodyText, fontSize = 12.sp),
                        modifier = Modifier.fillMaxWidth().background(VC.widgetBg).padding(10.dp)
                    )
                }
            },
            confirmButton = {
                Chip("SAVE", true, VC.accent, onClick = {
                    val clean = presetName.trim().replace(Regex("[\\\\/:*?\"<>|]"), "_")
                    if (clean.isNotEmpty()) runCatching {
                        val file = File(presetDir, "$clean.vital")
                        file.writeText(synth.presetToJSON(clean).toString(2))
                        synth.patchName = clean
                        status = "SAVED: $clean"
                        saveDialog = false
                        refresh()
                        selected = presets.firstOrNull { it.file == file } ?: readPreset(file)
                    }.onFailure { status = "ERROR AL GUARDAR: ${it.message ?: "desconocido"}" }
                })
            },
            dismissButton = {
                Chip("CANCEL", false, VC.accentDim, onClick = { saveDialog = false })
            }
        )
    }
}
