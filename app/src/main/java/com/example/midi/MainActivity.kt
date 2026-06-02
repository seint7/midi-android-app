package com.example.midi

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.OpenableColumns
import android.util.Base64
import android.util.Log
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.lifecycleScope
import com.example.midi.ui.theme.MIDI変換Theme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipInputStream
import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.roundToInt

// ================================================================
// Data Models & Navigation
// ================================================================
data class MidiTrackInfo(val name: String, var isEnabled: Boolean = true, var volume: Float = 1.0f)
data class SongMetadata(val songId: String, val title: String, val scoreFileName: String, val midiFileName: String, val savedAt: String)
enum class AppScreen { Menu, Player, SavedSongs }

private const val DEBUG_LOGS = false
private const val PERF_LOGS = false
private const val RUN_FLUIDSYNTH_SMOKE_TEST = false

class WebViewHolder {
    @Volatile var webView: WebView? = null
    @Volatile private var isPageReady: Boolean = false
    private val pendingJs = mutableListOf<String>()

    fun attach(view: WebView) {
        webView = view
        isPageReady = false
    }

    fun markPageReady(view: WebView) {
        isPageReady = true
        val pending = synchronized(pendingJs) {
            pendingJs.toList().also { pendingJs.clear() }
        }
        if (pending.isNotEmpty()) {
            PerfTrace.log("webview flush queued js", "count=${pending.size}")
            pending.forEach { js -> view.post { runCatching { view.evaluateJavascript(js, null) } } }
        }
    }

    fun evaluate(jsCall: String) {
        val view = webView
        if (view == null || !isPageReady) {
            synchronized(pendingJs) { pendingJs.add(jsCall) }
            PerfTrace.log("webview queue js", "ready=$isPageReady pending=${pendingJs.size}")
            return
        }
        view.post { runCatching { view.evaluateJavascript(jsCall, null) } }
    }
}

private object PerfTrace {
    private val origin = SystemClock.elapsedRealtime()

    fun log(label: String, extra: String = "") {
        if (!PERF_LOGS) return
        val elapsed = SystemClock.elapsedRealtime() - origin
        Log.d("perf", "[perf] native +${elapsed}ms $label${if (extra.isBlank()) "" else " $extra"}")
    }
}

// ================================================================
// SongManager (File Management)
// ================================================================
object SongManager {
    private const val TAG = "SongManager"
    private const val SONGS_DIR = "songs"
    private const val CACHED_SCORE_XML = "score.xml"
    private const val CACHED_MEASURE_BOUNDARIES = "measure-boundaries.json"

    fun getSongsRoot(context: Context): File {
        val root = File(context.filesDir, SONGS_DIR)
        if (!root.exists()) root.mkdirs()
        return root
    }

    fun saveSong(context: Context, title: String, scoreBytes: ByteArray, scoreExt: String, midiBytes: ByteArray, midiExt: String): String? {
        try {
            val safeTitle = title.replace("[^a-zA-Z0-9\u3040-\u309F\u30A0-\u30FF\u4E00-\u9FFF]".toRegex(), "_")
            val songId = "${safeTitle}_${System.currentTimeMillis()}"
            val songFolder = File(getSongsRoot(context), songId)
            if (!songFolder.exists()) songFolder.mkdirs()

            val scoreName = "score.$scoreExt"
            val midiName = "audio.$midiExt"

            File(songFolder, scoreName).writeBytes(scoreBytes)
            File(songFolder, midiName).writeBytes(midiBytes)
            val cachedXml = if (scoreExt.lowercase().trimStart('.') == "mxl") {
                extractMusicXmlFromMxl(scoreBytes)
            } else if (scoreExt.lowercase().trimStart('.') == "xml") {
                scoreBytes.toString(Charsets.UTF_8)
            } else {
                null
            }
            if (!cachedXml.isNullOrBlank()) {
                File(songFolder, CACHED_SCORE_XML).writeText(cachedXml, Charsets.UTF_8)
            }

            val metadata = JSONObject().apply {
                put("songId", songId)
                put("title", title)
                put("scoreFileName", scoreName)
                put("midiFileName", midiName)
                put("cachedScoreXmlFileName", if (!cachedXml.isNullOrBlank()) CACHED_SCORE_XML else JSONObject.NULL)
                put("savedAt", SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date()))
            }
            if (DEBUG_LOGS) Log.d(TAG, "[encoding] metadataTitle=$title")
            File(songFolder, "metadata.json").writeText(metadata.toString(), Charsets.UTF_8)
            return songId
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save song", e)
            return null
        }
    }

    fun deleteSong(context: Context, songId: String): Boolean {
        try {
            val songFolder = File(getSongsRoot(context), songId)
            if (songFolder.exists()) {
                return songFolder.deleteRecursively()
            }
            return false
        } catch (e: Exception) {
            Log.e(TAG, "Failed to delete song", e)
            return false
        }
    }

    fun listSongs(context: Context): List<SongMetadata> {
        val root = getSongsRoot(context)
        val songs = mutableListOf<SongMetadata>()
        root.listFiles()?.forEach { folder ->
            if (folder.isDirectory) {
                val metaFile = File(folder, "metadata.json")
                if (metaFile.exists()) {
                    try {
                        val json = JSONObject(metaFile.readText(Charsets.UTF_8))
                        val title = json.optString("title", "Unknown")
                        if (DEBUG_LOGS) Log.d(TAG, "[encoding] loadedTitle=$title")
                        songs.add(SongMetadata(
                            json.getString("songId"),
                            title,
                            json.getString("scoreFileName"),
                            json.getString("midiFileName"),
                            json.getString("savedAt")
                        ))
                    } catch (e: Exception) {
                        Log.e(TAG, "[encoding] Failed to load metadata for ${folder.name}", e)
                    }
                }
            }
        }
        return songs.sortedByDescending { it.savedAt }
    }

    fun getCachedScoreXmlFile(songFolder: File): File = File(songFolder, CACHED_SCORE_XML)

    fun getCachedMeasureBoundariesFile(songFolder: File): File = File(songFolder, CACHED_MEASURE_BOUNDARIES)

    fun extractMusicXmlFromMxl(mxlBytes: ByteArray): String? {
        return try {
            ZipInputStream(ByteArrayInputStream(mxlBytes)).use { zis ->
                var entry = zis.nextEntry
                while (entry != null) {
                    if (!entry.isDirectory && entry.name.endsWith(".xml") && !entry.name.startsWith("META-INF")) {
                        return@use zis.bufferedReader(Charsets.UTF_8).readText()
                    }
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
                null
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to extract MusicXML from MXL", e)
            null
        }
    }
}

// ================================================================
// MIDI text metadata decoding
// ================================================================
object MidiTrackNameParser {
    fun parseNoteTrackNames(data: ByteArray): List<String> {
        if (data.size < 14 || String(data, 0, 4, Charsets.US_ASCII) != "MThd") return emptyList()
        val result = ArrayList<String>()
        var pos = 8 + readU32(data, 4)
        var noteTrackIndex = 0
        while (pos + 8 <= data.size) {
            val magic = String(data, pos, 4, Charsets.US_ASCII)
            val chunkLen = readU32(data, pos + 4)
            val start = pos + 8
            val end = minOf(start + chunkLen, data.size)
            if (magic == "MTrk") {
                val info = parseTrack(data, start, end)
                if (info.hasNotes) {
                    val decoded = decodeMidiText(info.nameBytes ?: info.instrumentBytes)
                    result.add(decoded?.takeIf { it.isNotBlank() } ?: "パート ${noteTrackIndex + 1}")
                    noteTrackIndex++
                }
            }
            val next = start + chunkLen
            if (next <= pos) break
            pos = next
        }
        return result
    }

    fun cleanDisplayName(name: String, fallbackIndex: Int): String {
        val trimmed = name.trim()
        if (trimmed.isEmpty() || looksBroken(trimmed) || trimmed.startsWith("Track ", ignoreCase = true)) {
            return "パート ${fallbackIndex + 1}"
        }
        return trimmed
    }

    private data class TrackTextInfo(
        val hasNotes: Boolean,
        val nameBytes: ByteArray?,
        val instrumentBytes: ByteArray?
    )

    private fun parseTrack(data: ByteArray, start: Int, end: Int): TrackTextInfo {
        var p = start
        var runningStatus = 0
        var hasNotes = false
        var nameBytes: ByteArray? = null
        var instrumentBytes: ByteArray? = null
        while (p < end) {
            val delta = readVarLen(data, p, end)
            p = delta.next
            if (p >= end) break
            var status = data[p].toInt() and 0xFF
            if (status < 0x80) {
                status = runningStatus
            } else {
                p++
                if (status < 0xF0) runningStatus = status
            }
            when {
                status == 0xFF -> {
                    if (p >= end) break
                    val type = data[p].toInt() and 0xFF
                    p++
                    val len = readVarLen(data, p, end)
                    p = len.next
                    val metaEnd = minOf(p + len.value, end)
                    if (type == 0x03 && nameBytes == null) nameBytes = data.copyOfRange(p, metaEnd)
                    if (type == 0x04 && instrumentBytes == null) instrumentBytes = data.copyOfRange(p, metaEnd)
                    p = metaEnd
                }
                status == 0xF0 || status == 0xF7 -> {
                    val len = readVarLen(data, p, end)
                    p = minOf(len.next + len.value, end)
                }
                status in 0x80..0xEF -> {
                    val eventType = status and 0xF0
                    val needed = if (eventType == 0xC0 || eventType == 0xD0) 1 else 2
                    val a = if (p < end) data[p].toInt() and 0xFF else 0
                    val b = if (p + 1 < end && needed == 2) data[p + 1].toInt() and 0xFF else 0
                    if (eventType == 0x90 && b > 0) hasNotes = true
                    p = minOf(p + needed, end)
                }
                else -> break
            }
        }
        return TrackTextInfo(hasNotes, nameBytes, instrumentBytes)
    }

    private data class VarLen(val value: Int, val next: Int)

    private fun readVarLen(data: ByteArray, offset: Int, end: Int): VarLen {
        var p = offset
        var value = 0
        repeat(4) {
            if (p >= end) return VarLen(value, p)
            val b = data[p].toInt() and 0xFF
            p++
            value = (value shl 7) or (b and 0x7F)
            if ((b and 0x80) == 0) return VarLen(value, p)
        }
        return VarLen(value, p)
    }

    private fun decodeMidiText(bytes: ByteArray?): String? {
        if (bytes == null || bytes.isEmpty()) return null
        val candidates = listOf(
            decodeStrict(bytes, Charsets.UTF_8),
            decodeStrict(bytes, Charset.forName("windows-31j")),
            decodeStrict(bytes, Charset.forName("Shift_JIS")),
            runCatching { String(bytes, Charsets.ISO_8859_1) }.getOrNull()
        ).filterNotNull().map { it.trim('\u0000', ' ', '\t', '\r', '\n') }.filter { it.isNotBlank() }
        return candidates.minByOrNull { scoreBrokenText(it) }
    }

    private fun decodeStrict(bytes: ByteArray, charset: Charset): String? {
        return try {
            charset.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
        } catch (_: CharacterCodingException) {
            null
        } catch (_: Exception) {
            null
        }
    }

    private fun looksBroken(text: String): Boolean = scoreBrokenText(text) >= 8

    private fun scoreBrokenText(text: String): Int {
        var score = 0
        val brokenMarkers = listOf("縺", "繧", "讌", "髻", "譖", "菫", "笨", "竢", "", "Ã", "Â", "�")
        brokenMarkers.forEach { marker -> score += text.windowed(marker.length, 1, true).count { it == marker } * 5 }
        text.forEach { ch ->
            if (Character.isISOControl(ch) && ch != '\t') score += 4
            if (ch.code in 0x80..0x9F) score += 4
        }
        val japaneseCount = text.count {
            it in '\u3040'..'\u30ff' || it in '\u3400'..'\u9fff'
        }
        if (japaneseCount > 0) score -= minOf(6, japaneseCount)
        return score
    }

    private fun readU32(data: ByteArray, offset: Int): Int {
        if (offset + 3 >= data.size) return 0
        return ((data[offset].toInt() and 0xFF) shl 24) or
            ((data[offset + 1].toInt() and 0xFF) shl 16) or
            ((data[offset + 2].toInt() and 0xFF) shl 8) or
            (data[offset + 3].toInt() and 0xFF)
    }
}

// ================================================================
// MidiTrackMuter
// ================================================================
object MidiTrackMuter {
    fun applyMutesAndVolumes(midi: ByteArray, mutedNoteTrackIndices: Set<Int>, trackVolumes: Map<Int, Float>): ByteArray {
        val result = midi.copyOf()
        if (result.size < 14 || String(result, 0, 4, Charsets.US_ASCII) != "MThd") return result
        val headerNumTracks = readU16(result, 10)
        val chunks = ArrayList<Pair<Int, Int>>(headerNumTracks)
        var pos = 14
        while (pos + 8 <= result.size) {
            val magic = String(result, pos, 4, Charsets.US_ASCII)
            val chunkLen = readU32(result, pos + 4)
            val ds = pos + 8
            val de = minOf(ds + chunkLen, result.size)
            if (magic == "MTrk") chunks.add(Pair(ds, de))
            val nextPos = ds + chunkLen
            if (nextPos <= pos) break
            pos = nextPos
        }
        val noteTrackToMTrk = ArrayList<Int>()
        chunks.forEachIndexed { i, (start, end) -> if (hasNoteOn(result, start, end)) noteTrackToMTrk.add(i) }
        
        noteTrackToMTrk.forEachIndexed { jsIdx, mTrkIdx ->
            val isMuted = mutedNoteTrackIndices.contains(jsIdx)
            val vol = trackVolumes[jsIdx] ?: 1.0f
            val finalMultiplier = if (isMuted) 0.0f else vol
            if (finalMultiplier != 1.0f) {
                val (start, end) = chunks[mTrkIdx]
                processTrack(result, start, end, finalMultiplier)
            }
        }
        return result
    }

    private fun hasNoteOn(data: ByteArray, start: Int, end: Int): Boolean {
        var pos = start; var rs = 0
        while (pos < end) {
            var b: Int
            do { if (pos >= end) return false; b = data[pos++].toInt() and 0xFF } while (b and 0x80 != 0)
            if (pos >= end) return false
            val first = data[pos].toInt() and 0xFF
            when {
                first == 0xFF -> { pos += 2; if (pos > end) return false; val (l, lb) = varLen(data, pos); pos += lb + l }
                first == 0xF0 || first == 0xF7 -> { pos++; if (pos >= end) return false; val (l, lb) = varLen(data, pos); pos += lb + l }
                first and 0x80 != 0 -> { rs = first; pos++; if (rs and 0xF0 == 0x90 && pos + 1 < end && data[pos + 1].toInt() and 0xFF > 0) return true; pos += when (rs and 0xF0) { 0x80, 0x90, 0xA0, 0xB0, 0xE0 -> 2; 0xC0, 0xD0 -> 1; else -> 0 } }
                else -> { if (rs and 0xF0 == 0x90 && pos + 1 < end && data[pos + 1].toInt() and 0xFF > 0) return true; pos += when (rs and 0xF0) { 0x80, 0x90, 0xA0, 0xB0, 0xE0 -> 2; 0xC0, 0xD0 -> 1; else -> 1 } }
            }
        }
        return false
    }

    private fun processTrack(data: ByteArray, start: Int, end: Int, multiplier: Float) {
        var pos = start; var rs = 0
        while (pos < end) {
            var b: Int
            do { if (pos >= end) return; b = data[pos++].toInt() and 0xFF } while (b and 0x80 != 0)
            if (pos >= end) return
            val first = data[pos].toInt() and 0xFF
            when {
                first == 0xFF -> { pos += 2; if (pos > end) return; val (l, lb) = varLen(data, pos); pos += lb + l }
                first == 0xF0 || first == 0xF7 -> { pos++; val (l, lb) = varLen(data, pos); pos += lb + l }
                first and 0x80 != 0 -> { rs = first; pos++; pos += applyEvent(data, pos, end, first, multiplier) }
                else -> { pos += applyEvent(data, pos, end, rs, multiplier) }
            }
        }
    }

    private fun applyEvent(data: ByteArray, pos: Int, end: Int, status: Int, multiplier: Float): Int =
        when (status and 0xF0) { 
            0x90 -> { 
                if (pos + 1 < end) {
                    val oldVel = data[pos + 1].toInt() and 0xFF
                    if (oldVel > 0) {
                        val newVel = (oldVel * multiplier).toInt().coerceIn(0, 127)
                        data[pos + 1] = newVel.toByte()
                    }
                }
                2 
            }
            0x80, 0xA0, 0xB0, 0xE0 -> 2; 0xC0, 0xD0 -> 1; else -> 0 
        }

    private fun varLen(data: ByteArray, start: Int): Pair<Int, Int> {
        var v = 0; var bytes = 0; var pos = start; var b: Int
        do { if (pos >= data.size) break; b = data[pos++].toInt() and 0xFF; v = (v shl 7) or (b and 0x7F); bytes++ } while (b and 0x80 != 0 && bytes < 4)
        return Pair(v, bytes)
    }

    private fun readU16(d: ByteArray, p: Int) = ((d[p].toInt() and 0xFF) shl 8) or (d[p + 1].toInt() and 0xFF)
    private fun readU32(d: ByteArray, p: Int) = ((d[p].toInt() and 0xFF) shl 24) or ((d[p+1].toInt() and 0xFF) shl 16) or ((d[p+2].toInt() and 0xFF) shl 8) or (d[p+3].toInt() and 0xFF)
}

object MidiClipper {
    fun clipFromTick(data: ByteArray, startTick: Int): ByteArray {
        if (startTick <= 0 || data.size < 14 || String(data, 0, 4, Charsets.US_ASCII) != "MThd") return data
        val headerLength = readU32(data, 4)
        if (headerLength < 6 || data.size < 8 + headerLength) return data
        val headerEnd = 8 + headerLength
        val chunks = mutableListOf<Pair<Int, Int>>()
        var pos = headerEnd
        while (pos + 8 <= data.size) {
            val magic = String(data, pos, 4, Charsets.US_ASCII)
            val len = readU32(data, pos + 4)
            val start = pos + 8
            val end = minOf(start + len, data.size)
            if (magic == "MTrk") chunks.add(start to end)
            pos = start + len
            if (pos <= start) break
        }
        if (chunks.isEmpty()) return data

        val out = ByteArrayOutputStream()
        out.write(data, 0, headerEnd)
        chunks.forEach { (start, end) ->
            val track = clipTrack(data, start, end, startTick)
            out.write(byteArrayOf('M'.code.toByte(), 'T'.code.toByte(), 'r'.code.toByte(), 'k'.code.toByte()))
            writeU32(out, track.size)
            out.write(track)
        }
        return out.toByteArray()
    }

    private data class Event(val tick: Int, val bytes: ByteArray, val status: Int, val metaType: Int = -1)

    private fun clipTrack(data: ByteArray, start: Int, end: Int, startTick: Int): ByteArray {
        val events = parseTrack(data, start, end)
        val carry = buildCarryEvents(events, startTick)
        val kept = events
            .filter { it.tick >= startTick && !(it.status == 0xFF && it.metaType == 0x2F) }
            .map { Event(it.tick - startTick, it.bytes, it.status, it.metaType) }
        val outEvents = (carry + kept).sortedWith(compareBy<Event> { it.tick }.thenBy { eventOrder(it) })
        val out = ByteArrayOutputStream()
        var lastTick = 0
        outEvents.forEach { ev ->
            val delta = (ev.tick - lastTick).coerceAtLeast(0)
            writeVarLen(out, delta)
            out.write(ev.bytes)
            lastTick = ev.tick
        }
        writeVarLen(out, 0)
        out.write(byteArrayOf(0xFF.toByte(), 0x2F.toByte(), 0x00))
        return out.toByteArray()
    }

    private fun eventOrder(ev: Event): Int = when {
        ev.status == 0xFF && ev.metaType == 0x51 -> 0
        ev.status == 0xFF -> 1
        ev.status and 0xF0 == 0xB0 -> 2
        ev.status and 0xF0 == 0xC0 -> 3
        ev.status and 0xF0 == 0xE0 -> 4
        else -> 5
    }

    private fun buildCarryEvents(events: List<Event>, startTick: Int): List<Event> {
        val meta = linkedMapOf<Int, Event>()
        val program = linkedMapOf<Int, Event>()
        val controls = linkedMapOf<Pair<Int, Int>, Event>()
        val pitch = linkedMapOf<Int, Event>()
        events.filter { it.tick < startTick }.forEach { ev ->
            if (ev.status == 0xFF && (ev.metaType == 0x51 || ev.metaType == 0x58 || ev.metaType == 0x59)) {
                meta[ev.metaType] = ev
            } else {
                val hi = ev.status and 0xF0
                val ch = ev.status and 0x0F
                when (hi) {
                    0xB0 -> if (ev.bytes.size >= 3) controls[ch to (ev.bytes[1].toInt() and 0x7F)] = ev
                    0xC0 -> program[ch] = ev
                    0xE0 -> pitch[ch] = ev
                }
            }
        }
        return (meta.values + controls.values + program.values + pitch.values)
            .map { Event(0, it.bytes, it.status, it.metaType) }
    }

    private fun parseTrack(data: ByteArray, start: Int, end: Int): List<Event> {
        val events = mutableListOf<Event>()
        var pos = start
        var tick = 0
        var runningStatus = 0
        while (pos < end) {
            val (delta, deltaBytes) = readVarLen(data, pos, end)
            pos += deltaBytes
            tick += delta
            if (pos >= end) break
            var first = data[pos].toInt() and 0xFF
            var status = first
            val body = ByteArrayOutputStream()
            if (first >= 0x80) {
                pos++
                body.write(first)
                if (first < 0xF0) runningStatus = first
            } else {
                status = runningStatus
                if (status == 0) break
            }

            when {
                status == 0xFF -> {
                    if (pos >= end) break
                    val type = data[pos++].toInt() and 0xFF
                    val (len, lenBytes) = readVarLen(data, pos, end)
                    body.write(type)
                    writeVarLen(body, len)
                    pos += lenBytes
                    val safeLen = minOf(len, end - pos)
                    body.write(data, pos, safeLen)
                    pos += safeLen
                    events.add(Event(tick, body.toByteArray(), 0xFF, type))
                }
                status == 0xF0 || status == 0xF7 -> {
                    val (len, lenBytes) = readVarLen(data, pos, end)
                    writeVarLen(body, len)
                    pos += lenBytes
                    val safeLen = minOf(len, end - pos)
                    body.write(data, pos, safeLen)
                    pos += safeLen
                    events.add(Event(tick, body.toByteArray(), status))
                }
                else -> {
                    val dataLen = when (status and 0xF0) { 0xC0, 0xD0 -> 1; else -> 2 }
                    if (first < 0x80) {
                        body.write(first)
                        pos++
                        repeat(dataLen - 1) {
                            if (pos < end) body.write(data[pos++].toInt())
                        }
                        val raw = ByteArrayOutputStream()
                        raw.write(status)
                        raw.write(body.toByteArray())
                        events.add(Event(tick, raw.toByteArray(), status))
                    } else {
                        repeat(dataLen) {
                            if (pos < end) body.write(data[pos++].toInt())
                        }
                        events.add(Event(tick, body.toByteArray(), status))
                    }
                }
            }
        }
        return events
    }

    private fun readVarLen(data: ByteArray, start: Int, end: Int): Pair<Int, Int> {
        var value = 0
        var pos = start
        var count = 0
        do {
            if (pos >= end || count >= 4) break
            val b = data[pos++].toInt() and 0xFF
            value = (value shl 7) or (b and 0x7F)
            count++
        } while (b and 0x80 != 0)
        return value to count
    }

    private fun writeVarLen(out: ByteArrayOutputStream, value: Int) {
        var buffer = value and 0x7F
        var v = value ushr 7
        while (v > 0) {
            buffer = (buffer shl 8) or ((v and 0x7F) or 0x80)
            v = v ushr 7
        }
        while (true) {
            out.write(buffer and 0xFF)
            if (buffer and 0x80 != 0) buffer = buffer ushr 8 else break
        }
    }

    private fun writeU32(out: ByteArrayOutputStream, value: Int) {
        out.write((value ushr 24) and 0xFF)
        out.write((value ushr 16) and 0xFF)
        out.write((value ushr 8) and 0xFF)
        out.write(value and 0xFF)
    }

    private fun readU32(d: ByteArray, p: Int) =
        ((d[p].toInt() and 0xFF) shl 24) or ((d[p + 1].toInt() and 0xFF) shl 16) or
            ((d[p + 2].toInt() and 0xFF) shl 8) or (d[p + 3].toInt() and 0xFF)
}

data class SynthNote(val startMs: Int, val endMs: Int, val pitch: Int, val velocity: Int)

object NativeFluidSynth {
    init {
        System.loadLibrary("fluidsynth")
        System.loadLibrary("native_fluidsynth")
    }

    external fun nativeCreate(sampleRate: Int): Long
    external fun nativeDestroy(handle: Long)
    external fun nativeLoadSoundFont(handle: Long, path: String): Int
    external fun nativeSetGain(handle: Long, gain: Float)
    external fun nativeProgramChange(handle: Long, channel: Int, program: Int)
    external fun nativeControlChange(handle: Long, channel: Int, control: Int, value: Int)
    external fun nativePitchBend(handle: Long, channel: Int, value: Int)
    external fun nativeNoteOn(handle: Long, channel: Int, key: Int, velocity: Int)
    external fun nativeNoteOff(handle: Long, channel: Int, key: Int)
    external fun nativeAllSoundsOff(handle: Long)
    external fun nativeRender(handle: Long, buffer: ShortArray, frames: Int): Int
    external fun nativePlayerCreate(handle: Long): Long
    external fun nativePlayerDestroy(playerHandle: Long)
    external fun nativePlayerAddMem(playerHandle: Long, midiData: ByteArray): Int
    external fun nativePlayerPlay(playerHandle: Long): Int
    external fun nativePlayerStop(playerHandle: Long): Int
    external fun nativePlayerSeek(playerHandle: Long, tick: Int): Int
    external fun nativePlayerSetTempo(playerHandle: Long, tempoFactor: Double): Int
    external fun nativePlayerGetStatus(playerHandle: Long): Int
    external fun nativePlayerGetCurrentTick(playerHandle: Long): Int
    external fun nativePlayerGetTotalTicks(playerHandle: Long): Int
}

private const val USE_FLUIDSYNTH_ENGINE = true
private const val TAP_SEEK_PREROLL_MS = 500

object FluidSynthSmokeTest {
    @Volatile private var hasRun = false

    fun runOnce(context: Context) {
        if (hasRun) return
        hasRun = true
        Thread {
            var handle = 0L
            try {
                if (DEBUG_LOGS) Log.d("FluidSynthTest", "[fluidTest] start")
                val sfPath = copySoundFont(context)
                if (DEBUG_LOGS) Log.d("FluidSynthTest", "[fluidTest] soundFont path=$sfPath size=${File(sfPath).length()}")
                handle = NativeFluidSynth.nativeCreate(44100)
                if (DEBUG_LOGS) Log.d("FluidSynthTest", "[fluidTest] nativeCreate handle=$handle")
                if (handle == 0L) error("nativeCreate returned 0")
                val sfid = NativeFluidSynth.nativeLoadSoundFont(handle, sfPath)
                if (DEBUG_LOGS) Log.d("FluidSynthTest", "[fluidTest] sfload id=$sfid")
                if (sfid < 0) error("sfload failed: $sfid")
                NativeFluidSynth.nativeProgramChange(handle, 0, 0)
                NativeFluidSynth.nativeNoteOn(handle, 0, 60, 96)
                val buffer = ShortArray(512 * 2)
                val renderResult = NativeFluidSynth.nativeRender(handle, buffer, 512)
                NativeFluidSynth.nativeNoteOff(handle, 0, 60)
                NativeFluidSynth.nativeRender(handle, buffer, 512)
                val peak = buffer.maxOfOrNull { kotlin.math.abs(it.toInt()) } ?: 0
                if (DEBUG_LOGS) Log.d("FluidSynthTest", "[fluidTest] render result=$renderResult peak=$peak")
                if (DEBUG_LOGS) Log.d("FluidSynthTest", "[fluidTest] success")
            } catch (t: Throwable) {
                Log.e("FluidSynthTest", "[fluidTest] failed", t)
            } finally {
                if (handle != 0L) {
                    runCatching { NativeFluidSynth.nativeAllSoundsOff(handle) }
                    runCatching { NativeFluidSynth.nativeDestroy(handle) }
                }
            }
        }.start()
    }

    private fun copySoundFont(context: Context): String {
        val dir = File(context.filesDir, "soundfonts").apply { mkdirs() }
        val out = File(dir, "GeneralUser-GS.sf2")
        if (!out.exists() || out.length() == 0L) {
            context.assets.open("GeneralUser-GS.sf2").use { input ->
                out.outputStream().use { output -> input.copyTo(output) }
            }
        }
        return out.absolutePath
    }
}

data class FluidMidiEvent(val timeMs: Int, val order: Int, val type: Int, val channel: Int, val a: Int, val b: Int)

data class FluidMidiTimeline(
    val ppq: Int,
    val tempos: List<TempoPoint>,
    val totalTicks: Int
) {
    data class TempoPoint(val tick: Int, val usPerQuarter: Int)

    val durationMs: Int get() = tickToMs(totalTicks)

    fun tickToMs(tick: Int): Int {
        var ms = 0.0
        var lastTick = 0
        var tempo = 500000
        tempos.forEach {
            if (it.tick > tick) return (ms + (tick - lastTick) * tempo / ppq / 1000.0).roundToInt()
            ms += (it.tick - lastTick) * tempo / ppq / 1000.0
            lastTick = it.tick
            tempo = it.usPerQuarter
        }
        return (ms + (tick - lastTick) * tempo / ppq / 1000.0).roundToInt()
    }

    fun msToTick(ms: Int): Int {
        val targetMs = ms.coerceAtLeast(0)
        var elapsedMs = 0.0
        var lastTick = 0
        var tempo = 500000
        val sorted = tempos.sortedBy { it.tick }
        for (i in sorted.indices) {
            val next = sorted.getOrNull(i + 1) ?: break
            val segmentMs = (next.tick - lastTick) * tempo / ppq / 1000.0
            if (elapsedMs + segmentMs >= targetMs) {
                val remainMs = targetMs - elapsedMs
                return (lastTick + remainMs * 1000.0 * ppq / tempo).roundToInt().coerceIn(0, totalTicks)
            }
            elapsedMs += segmentMs
            lastTick = next.tick
            tempo = next.usPerQuarter
        }
        val remainMs = targetMs - elapsedMs
        return (lastTick + remainMs * 1000.0 * ppq / tempo).roundToInt().coerceIn(0, totalTicks)
    }

    companion object {
        fun parse(data: ByteArray): FluidMidiTimeline {
            if (data.size < 14 || String(data, 0, 4, Charsets.US_ASCII) != "MThd") {
                return FluidMidiTimeline(480, listOf(TempoPoint(0, 500000)), 0)
            }
            val ppq = readU16(data, 12).coerceAtLeast(1)
            val tempos = mutableListOf(TempoPoint(0, 500000))
            var totalTick = 0
            val headerLen = readU32(data, 4)
            var pos = 8 + headerLen
            while (pos + 8 <= data.size) {
                val magic = String(data, pos, 4, Charsets.US_ASCII)
                val len = readU32(data, pos + 4)
                val start = pos + 8
                val end = minOf(start + len, data.size)
                if (magic == "MTrk") {
                    val trackInfo = parseTrackTimeline(data, start, end)
                    tempos.addAll(trackInfo.first)
                    totalTick = maxOf(totalTick, trackInfo.second)
                }
                pos = start + len
                if (pos <= start) break
            }
            return FluidMidiTimeline(
                ppq = ppq,
                tempos = tempos.distinctBy { it.tick to it.usPerQuarter }.sortedBy { it.tick },
                totalTicks = totalTick
            )
        }

        private fun parseTrackTimeline(data: ByteArray, start: Int, end: Int): Pair<List<TempoPoint>, Int> {
            val tempos = mutableListOf<TempoPoint>()
            var pos = start
            var tick = 0
            var runningStatus = 0
            while (pos < end) {
                val (delta, deltaBytes) = readVarLen(data, pos, end)
                pos += deltaBytes
                tick += delta
                if (pos >= end) break
                val first = data[pos].toInt() and 0xFF
                val status: Int
                if (first >= 0x80) {
                    status = first
                    pos++
                    if (status < 0xF0) runningStatus = status
                } else {
                    status = runningStatus
                }
                when {
                    status == 0xFF -> {
                        if (pos >= end) break
                        val type = data[pos++].toInt() and 0xFF
                        val (metaLen, metaLenBytes) = readVarLen(data, pos, end)
                        pos += metaLenBytes
                        if (type == 0x51 && metaLen == 3 && pos + 2 < end) {
                            val tempo = ((data[pos].toInt() and 0xFF) shl 16) or
                                ((data[pos + 1].toInt() and 0xFF) shl 8) or
                                (data[pos + 2].toInt() and 0xFF)
                            tempos.add(TempoPoint(tick, tempo))
                        }
                        pos += metaLen
                    }
                    status == 0xF0 || status == 0xF7 -> {
                        val (sysexLen, sysexLenBytes) = readVarLen(data, pos, end)
                        pos += sysexLenBytes + sysexLen
                    }
                    status != 0 -> {
                        val hi = status and 0xF0
                        val dataBytes = if (hi == 0xC0 || hi == 0xD0) 1 else 2
                        pos += dataBytes
                    }
                }
            }
            return tempos to tick
        }

        private fun readVarLen(data: ByteArray, start: Int, end: Int): Pair<Int, Int> {
            var value = 0
            var pos = start
            var count = 0
            var b: Int
            do {
                if (pos >= end || count >= 4) break
                b = data[pos++].toInt() and 0xFF
                value = (value shl 7) or (b and 0x7F)
                count++
            } while (b and 0x80 != 0)
            return value to count
        }

        private fun readU16(d: ByteArray, p: Int) = ((d[p].toInt() and 0xFF) shl 8) or (d[p + 1].toInt() and 0xFF)
        private fun readU32(d: ByteArray, p: Int) =
            ((d[p].toInt() and 0xFF) shl 24) or ((d[p + 1].toInt() and 0xFF) shl 16) or
                ((d[p + 2].toInt() and 0xFF) shl 8) or (d[p + 3].toInt() and 0xFF)
    }
}

class FluidSynthMidiPlayer(
    private val context: Context,
    private val midi: ByteArray,
    expectedDurationMs: Int = 0
) {
    companion object {
        private const val FLUID_PLAYER_PLAYING = 1
    }

    private val sampleRate = 44100
    private val timeline = FluidMidiTimeline.parse(midi)
    private val nativeDurationMs = timeline.durationMs.coerceAtLeast(1)
    private val soundFontPath by lazy { copySoundFont() }
    @Volatile private var running = false
    @Volatile private var positionMs = 0
    @Volatile private var gain = 0.7f
    @Volatile private var speed = 1.0f
    private var thread: Thread? = null
    private var audioTrack: AudioTrack? = null

    val durationMs: Int = if (expectedDurationMs > 0) {
        expectedDurationMs
    } else {
        (timeline.durationMs + 1000).coerceAtLeast(1000)
    }
    private val timelineScaleReliable: Boolean =
        expectedDurationMs <= 0 ||
            (nativeDurationMs >= expectedDurationMs * 0.5 && nativeDurationMs <= expectedDurationMs * 1.5)
    val isPlaying: Boolean get() = running
    val currentPosition: Int get() = positionMs

    fun setGain(v: Float) { gain = v.coerceIn(0f, 1f) }
    fun setSpeed(v: Float) { speed = v.coerceIn(0.5f, 1.5f) }

    private fun externalToNativeMs(ms: Int): Int =
        if (timelineScaleReliable && durationMs > 0) (ms.toDouble() * nativeDurationMs / durationMs).roundToInt().coerceIn(0, nativeDurationMs)
        else ms.coerceAtLeast(0)

    private fun nativeToExternalMs(ms: Double): Int =
        if (timelineScaleReliable && nativeDurationMs > 0) (ms * durationMs / nativeDurationMs).roundToInt().coerceIn(0, durationMs)
        else ms.roundToInt().coerceAtLeast(0)

    fun play(fromMs: Int, seekTick: Int? = null) {
        stop()
        positionMs = fromMs.coerceAtLeast(0)
        running = true
        thread = Thread { renderLoop(positionMs, seekTick) }.also { it.start() }
    }

    fun pause() { stop() }

    fun stop() {
        running = false
        closeTrack()
        thread?.join(120)
        thread = null
    }

    private fun renderLoop(startMs: Int, seekTick: Int?) {
        var handle = 0L
        var playerHandle = 0L
        try {
            handle = NativeFluidSynth.nativeCreate(sampleRate)
            if (handle == 0L) error("FluidSynth create failed")
            val sfid = NativeFluidSynth.nativeLoadSoundFont(handle, soundFontPath)
            if (sfid < 0) error("SoundFont load failed: $soundFontPath")
            NativeFluidSynth.nativeSetGain(handle, gain)
            playerHandle = NativeFluidSynth.nativePlayerCreate(handle)
            if (playerHandle == 0L) error("FluidSynth player create failed")
            val addResult = NativeFluidSynth.nativePlayerAddMem(playerHandle, midi)
            if (addResult != 0) error("FluidSynth player add_mem failed: $addResult")
            NativeFluidSynth.nativePlayerSetTempo(playerHandle, speed.toDouble())
            val nativeStartMs = externalToNativeMs(startMs)
            val startTick = seekTick ?: timeline.msToTick(nativeStartMs)
            val seekResult = NativeFluidSynth.nativePlayerSeek(playerHandle, startTick)
            if (DEBUG_LOGS) Log.d("FluidSynth", "[fluidPlayer] addMem=$addResult seekTick=$startTick explicitTick=${seekTick != null} seekResult=$seekResult startMs=$startMs nativeStartMs=$nativeStartMs durationMs=$durationMs nativeDurationMs=$nativeDurationMs scaleReliable=$timelineScaleReliable")

            val minBuffer = AudioTrack.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT)
                .coerceAtLeast(4096)
            val track = AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                .setAudioFormat(AudioFormat.Builder().setSampleRate(sampleRate).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                .setBufferSizeInBytes(minBuffer * 2)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            audioTrack = track
            val frames = 512
            val pcm = ShortArray(frames * 2)
            track.play()
            val playResult = NativeFluidSynth.nativePlayerPlay(playerHandle)
            if (playResult != 0) error("FluidSynth player play failed: $playResult")
            var nativeRenderMs = nativeStartMs.toDouble()
            while (running) {
                val blockSpeed = speed.toDouble()
                NativeFluidSynth.nativeSetGain(handle, gain)
                NativeFluidSynth.nativePlayerSetTempo(playerHandle, blockSpeed)
                NativeFluidSynth.nativeRender(handle, pcm, frames)
                track.write(pcm, 0, pcm.size)
                nativeRenderMs += frames * 1000.0 * blockSpeed / sampleRate
                positionMs = nativeToExternalMs(nativeRenderMs)
                val status = NativeFluidSynth.nativePlayerGetStatus(playerHandle)
                if (status != FLUID_PLAYER_PLAYING && positionMs >= durationMs - 1200) break
                if (positionMs >= durationMs && durationMs > 1000) break
            }
        } catch (e: Exception) {
            Log.e("FluidSynth", "renderLoop failed", e)
        } finally {
            if (playerHandle != 0L) {
                runCatching { NativeFluidSynth.nativePlayerStop(playerHandle) }
                runCatching { NativeFluidSynth.nativePlayerDestroy(playerHandle) }
            }
            if (handle != 0L) {
                runCatching { NativeFluidSynth.nativeAllSoundsOff(handle) }
                runCatching { NativeFluidSynth.nativeDestroy(handle) }
            }
            running = false
            closeTrack()
        }
    }

    private fun copySoundFont(): String {
        val dir = File(context.filesDir, "soundfonts").apply { mkdirs() }
        val out = File(dir, "GeneralUser-GS.sf2")
        if (!out.exists() || out.length() == 0L) {
            context.assets.open("GeneralUser-GS.sf2").use { input ->
                out.outputStream().use { output -> input.copyTo(output) }
            }
        }
        return out.absolutePath
    }

    private fun closeTrack() {
        val t = audioTrack
        audioTrack = null
        runCatching { t?.pause() }
        runCatching { t?.flush() }
        runCatching { t?.release() }
    }
}

class DeterministicMidiSynth(private val midi: ByteArray) {
    private val sampleRate = 22050
    private val notes = MidiNoteParser.parse(midi)
    @Volatile private var running = false
    @Volatile private var paused = false
    @Volatile private var positionMs = 0
    @Volatile private var gain = 0.25f
    @Volatile private var speed = 1.0f
    private var thread: Thread? = null
    private var audioTrack: AudioTrack? = null

    val durationMs: Int = notes.maxOfOrNull { it.endMs } ?: 0
    val isPlaying: Boolean get() = running && !paused
    val currentPosition: Int get() = positionMs

    fun setGain(v: Float) { gain = v.coerceIn(0f, 1f) }
    fun setSpeed(v: Float) { speed = v.coerceIn(0.5f, 1.5f) }

    fun play(fromMs: Int) {
        stop()
        positionMs = fromMs.coerceAtLeast(0)
        running = true
        paused = false
        thread = Thread { renderLoop() }.also { it.start() }
    }

    fun pause() { paused = true; running = false; closeTrack() }
    fun stop() { running = false; paused = false; closeTrack(); thread?.join(80); thread = null }

    private fun renderLoop() {
        val minBuffer = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(2048)
        val track = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(sampleRate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setBufferSizeInBytes(minBuffer * 2)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        audioTrack = track
        val frames = 512
        val pcm = ShortArray(frames)
        val phases = HashMap<Int, Double>()
        var renderMs = positionMs.toDouble()
        track.play()
        while (running && renderMs <= durationMs + 1000) {
            if (paused) break
            val blockStartMs = renderMs
            val blockEndMs = renderMs + frames * 1000.0 * speed / sampleRate
            val active = notes.filter { it.startMs <= blockEndMs && it.endMs >= blockStartMs }.take(48)
            for (i in 0 until frames) {
                val tMs = renderMs + i * 1000.0 * speed / sampleRate
                var sample = 0.0
                active.forEach { note ->
                    if (tMs >= note.startMs && tMs < note.endMs) {
                        val freq = 440.0 * Math.pow(2.0, (note.pitch - 69) / 12.0)
                        val phase = phases[note.pitch] ?: 0.0
                        sample += sin(phase) * (note.velocity / 127.0)
                        phases[note.pitch] = (phase + 2.0 * PI * freq / sampleRate) % (2.0 * PI)
                    }
                }
                val mixed = (sample / 10.0 * gain).coerceIn(-1.0, 1.0)
                pcm[i] = (mixed * Short.MAX_VALUE).toInt().toShort()
            }
            track.write(pcm, 0, pcm.size)
            renderMs = blockEndMs
            positionMs = renderMs.toInt()
        }
        running = false
        closeTrack()
    }

    private fun closeTrack() {
        val t = audioTrack
        audioTrack = null
        runCatching { t?.pause() }
        runCatching { t?.flush() }
        runCatching { t?.release() }
    }
}

object MidiNoteParser {
    private data class RawNote(val startTick: Int, val endTick: Int, val pitch: Int, val velocity: Int)
    private data class Tempo(val tick: Int, val usPerQuarter: Int)

    fun parse(data: ByteArray): List<SynthNote> {
        if (data.size < 14 || String(data, 0, 4, Charsets.US_ASCII) != "MThd") return emptyList()
        val ppq = readU16(data, 12).coerceAtLeast(1)
        val tempos = mutableListOf(Tempo(0, 500000))
        val notes = mutableListOf<RawNote>()
        val headerLen = readU32(data, 4)
        var pos = 8 + headerLen
        while (pos + 8 <= data.size) {
            val magic = String(data, pos, 4, Charsets.US_ASCII)
            val len = readU32(data, pos + 4)
            val start = pos + 8
            val end = minOf(start + len, data.size)
            if (magic == "MTrk") parseTrack(data, start, end, tempos, notes)
            pos = start + len
            if (pos <= start) break
        }
        val tempoMap = tempos.distinctBy { it.tick to it.usPerQuarter }.sortedBy { it.tick }
        return notes.map {
            SynthNote(
                startMs = tickToMs(it.startTick, tempoMap, ppq),
                endMs = tickToMs(it.endTick, tempoMap, ppq).coerceAtLeast(tickToMs(it.startTick, tempoMap, ppq) + 80),
                pitch = it.pitch,
                velocity = it.velocity
            )
        }.sortedBy { it.startMs }
    }

    private fun parseTrack(data: ByteArray, start: Int, end: Int, tempos: MutableList<Tempo>, notes: MutableList<RawNote>) {
        val active = HashMap<Pair<Int, Int>, Pair<Int, Int>>()
        var pos = start
        var tick = 0
        var runningStatus = 0
        while (pos < end) {
            val (delta, deltaBytes) = readVarLen(data, pos, end)
            pos += deltaBytes
            tick += delta
            if (pos >= end) break
            var b = data[pos].toInt() and 0xFF
            val status: Int
            if (b >= 0x80) {
                status = b
                pos++
                if (status < 0xF0) runningStatus = status
            } else {
                status = runningStatus
            }
            when {
                status == 0xFF -> {
                    if (pos >= end) break
                    val type = data[pos++].toInt() and 0xFF
                    val (len, lenBytes) = readVarLen(data, pos, end)
                    pos += lenBytes
                    if (type == 0x51 && len == 3 && pos + 2 < end) {
                        val tempo = ((data[pos].toInt() and 0xFF) shl 16) or ((data[pos + 1].toInt() and 0xFF) shl 8) or (data[pos + 2].toInt() and 0xFF)
                        tempos.add(Tempo(tick, tempo))
                    }
                    pos += len
                }
                status == 0xF0 || status == 0xF7 -> {
                    val (len, lenBytes) = readVarLen(data, pos, end)
                    pos += lenBytes + len
                }
                else -> {
                    val hi = status and 0xF0
                    val ch = status and 0x0F
                    val d1 = if (b < 0x80) b else if (pos < end) data[pos++].toInt() and 0xFF else 0
                    val d2 = if (hi == 0xC0 || hi == 0xD0) 0 else if (pos < end) data[pos++].toInt() and 0xFF else 0
                    if (hi == 0x90 && d2 > 0) {
                        active[ch to d1] = tick to d2
                    } else if (hi == 0x80 || hi == 0x90) {
                        active.remove(ch to d1)?.let { (st, vel) -> if (tick > st) notes.add(RawNote(st, tick, d1, vel)) }
                    }
                }
            }
        }
    }

    private fun tickToMs(tick: Int, tempos: List<Tempo>, ppq: Int): Int {
        var ms = 0.0
        var lastTick = 0
        var tempo = 500000
        tempos.forEach {
            if (it.tick > tick) return (ms + (tick - lastTick) * tempo / ppq / 1000.0).roundToInt()
            ms += (it.tick - lastTick) * tempo / ppq / 1000.0
            lastTick = it.tick
            tempo = it.usPerQuarter
        }
        return (ms + (tick - lastTick) * tempo / ppq / 1000.0).roundToInt()
    }

    private fun readVarLen(data: ByteArray, start: Int, end: Int): Pair<Int, Int> {
        var value = 0
        var pos = start
        var count = 0
        var b: Int
        do {
            if (pos >= end || count >= 4) break
            b = data[pos++].toInt() and 0xFF
            value = (value shl 7) or (b and 0x7F)
            count++
        } while (b and 0x80 != 0)
        return value to count
    }

    private fun readU16(d: ByteArray, p: Int) = ((d[p].toInt() and 0xFF) shl 8) or (d[p + 1].toInt() and 0xFF)
    private fun readU32(d: ByteArray, p: Int) =
        ((d[p].toInt() and 0xFF) shl 24) or ((d[p + 1].toInt() and 0xFF) shl 16) or
            ((d[p + 2].toInt() and 0xFF) shl 8) or (d[p + 3].toInt() and 0xFF)
}

object FluidMidiEventParser {
    private data class RawEvent(val tick: Int, val order: Int, val type: Int, val channel: Int, val a: Int, val b: Int)
    private data class Tempo(val tick: Int, val usPerQuarter: Int)

    private const val TYPE_CC = 1
    private const val TYPE_PROGRAM = 2
    private const val TYPE_PITCH = 3
    private const val TYPE_NOTE_OFF = 4
    private const val TYPE_NOTE_ON = 5

    fun parse(data: ByteArray): List<FluidMidiEvent> {
        if (data.size < 14 || String(data, 0, 4, Charsets.US_ASCII) != "MThd") return emptyList()
        val ppq = readU16(data, 12).coerceAtLeast(1)
        val tempos = mutableListOf(Tempo(0, 500000))
        val raw = mutableListOf<RawEvent>()
        val headerLen = readU32(data, 4)
        var pos = 8 + headerLen
        while (pos + 8 <= data.size) {
            val magic = String(data, pos, 4, Charsets.US_ASCII)
            val len = readU32(data, pos + 4)
            val start = pos + 8
            val end = minOf(start + len, data.size)
            if (magic == "MTrk") parseTrack(data, start, end, tempos, raw)
            pos = start + len
            if (pos <= start) break
        }
        val tempoMap = tempos.sortedBy { it.tick }
        return raw
            .sortedWith(compareBy<RawEvent> { it.tick }.thenBy { it.order })
            .map { FluidMidiEvent(tickToMs(it.tick, tempoMap, ppq), it.order, it.type, it.channel, it.a, it.b) }
    }

    private fun parseTrack(data: ByteArray, start: Int, end: Int, tempos: MutableList<Tempo>, raw: MutableList<RawEvent>) {
        var pos = start
        var tick = 0
        var runningStatus = 0
        while (pos < end) {
            val (delta, deltaBytes) = readVarLen(data, pos, end)
            pos += deltaBytes
            tick += delta
            if (pos >= end) break
            val first = data[pos].toInt() and 0xFF
            val status: Int
            val firstData: Int?
            if (first >= 0x80) {
                status = first
                firstData = null
                pos++
                if (status < 0xF0) runningStatus = status
            } else {
                status = runningStatus
                firstData = first
            }
            when {
                status == 0xFF -> {
                    if (pos >= end) break
                    val type = data[pos++].toInt() and 0xFF
                    val (len, lenBytes) = readVarLen(data, pos, end)
                    pos += lenBytes
                    if (type == 0x51 && len == 3 && pos + 2 < end) {
                        val tempo = ((data[pos].toInt() and 0xFF) shl 16) or ((data[pos + 1].toInt() and 0xFF) shl 8) or (data[pos + 2].toInt() and 0xFF)
                        tempos.add(Tempo(tick, tempo))
                    }
                    pos += len
                }
                status == 0xF0 || status == 0xF7 -> {
                    val (len, lenBytes) = readVarLen(data, pos, end)
                    pos += lenBytes + len
                }
                status != 0 -> {
                    val hi = status and 0xF0
                    val ch = status and 0x0F
                    val d1 = firstData ?: if (pos < end) data[pos++].toInt() and 0xFF else 0
                    val d2 = if (hi == 0xC0 || hi == 0xD0) 0 else if (pos < end) data[pos++].toInt() and 0xFF else 0
                    when (hi) {
                        0x80 -> raw.add(RawEvent(tick, 4, TYPE_NOTE_OFF, ch, d1, 0))
                        0x90 -> raw.add(RawEvent(tick, if (d2 > 0) 5 else 4, if (d2 > 0) TYPE_NOTE_ON else TYPE_NOTE_OFF, ch, d1, d2))
                        0xB0 -> raw.add(RawEvent(tick, 1, TYPE_CC, ch, d1, d2))
                        0xC0 -> raw.add(RawEvent(tick, 2, TYPE_PROGRAM, ch, d1, 0))
                        0xE0 -> raw.add(RawEvent(tick, 3, TYPE_PITCH, ch, ((d2 and 0x7F) shl 7) or (d1 and 0x7F), 0))
                    }
                }
            }
        }
    }

    private fun tickToMs(tick: Int, tempos: List<Tempo>, ppq: Int): Int {
        var ms = 0.0
        var lastTick = 0
        var tempo = 500000
        tempos.forEach {
            if (it.tick > tick) return (ms + (tick - lastTick) * tempo / ppq / 1000.0).roundToInt()
            ms += (it.tick - lastTick) * tempo / ppq / 1000.0
            lastTick = it.tick
            tempo = it.usPerQuarter
        }
        return (ms + (tick - lastTick) * tempo / ppq / 1000.0).roundToInt()
    }

    private fun readVarLen(data: ByteArray, start: Int, end: Int): Pair<Int, Int> {
        var value = 0
        var pos = start
        var count = 0
        var b: Int
        do {
            if (pos >= end || count >= 4) break
            b = data[pos++].toInt() and 0xFF
            value = (value shl 7) or (b and 0x7F)
            count++
        } while (b and 0x80 != 0)
        return value to count
    }

    private fun readU16(d: ByteArray, p: Int) = ((d[p].toInt() and 0xFF) shl 8) or (d[p + 1].toInt() and 0xFF)
    private fun readU32(d: ByteArray, p: Int) =
        ((d[p].toInt() and 0xFF) shl 24) or ((d[p + 1].toInt() and 0xFF) shl 16) or
            ((d[p + 2].toInt() and 0xFF) shl 8) or (d[p + 3].toInt() and 0xFF)
}

// ================================================================
// MidiPlayer
// ================================================================
class MidiPlayer(
    private val context: Context,
    private val webViewHolder: WebViewHolder
) {
    private val tag = "MidiPlayer"
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile private var rawBytes: ByteArray? = null
    @Volatile private var measureBoundaryCacheFile: File? = null
    private var mediaPlayer: MediaPlayer? = null
    private var synthPlayer: FluidSynthMidiPlayer? = null
    private val mutedTracks = mutableSetOf<Int>()
    private val trackVolumes = mutableMapOf<Int, Float>()

    @Volatile private var cachedDuration: Int = 0
    @Volatile private var fullDuration: Int = 0
    @Volatile private var playbackBaseMs: Int = 0
    private var playGeneration = 0
    private var seekGeneration = 0
    private var mixerRestartGeneration = 0

    var totalMeasures by mutableIntStateOf(0)
        private set
    var lastMeasureIndex by mutableIntStateOf(-1)
        private set

    @Volatile private var measureStartMs: IntArray = IntArray(0)
    @Volatile private var measureStartTick: IntArray = IntArray(0)
    @Volatile private var measureSeekMs: IntArray = IntArray(0)
    @Volatile private var measureSeekTick: IntArray = IntArray(0)
    @Volatile private var measureMapDurationMs: Int = 0

    fun setMeasureBoundaryCacheFile(file: File?) {
        measureBoundaryCacheFile = file
    }

    fun setMeasureBoundaries(msArr: IntArray, tickArr: IntArray, seekMsArr: IntArray, seekTickArr: IntArray, durationMs: Int) {
        measureStartMs = msArr
        measureStartTick = tickArr
        measureSeekMs = seekMsArr
        measureSeekTick = seekTickArr
        measureMapDurationMs = durationMs
        lastMeasureIndex = -1
        if (DEBUG_LOGS) Log.d("measureMap", "[measureMap] set ${msArr.size} boundaries, last ms=${msArr.lastOrNull()} last tick=${tickArr.lastOrNull()} first seekMs=${seekMsArr.firstOrNull()} first seekTick=${seekTickArr.firstOrNull()} toneDurationMs=$durationMs")
    }

    fun cacheMeasureBoundariesJson(json: String) {
        val file = measureBoundaryCacheFile ?: return
        if (json.isBlank()) return
        Thread {
            runCatching {
                file.parentFile?.mkdirs()
                file.writeText(json, Charsets.UTF_8)
            }.onFailure {
                Log.e("measureMap", "[measureMap] cache write failed", it)
            }
        }.start()
    }

    private fun mediaToMapTimeMs(mediaMs: Int): Int {
        val mediaDuration = duration
        val mapDuration = measureMapDurationMs
        if (mediaDuration <= 0 || mapDuration <= 0) return mediaMs
        return (mediaMs.toDouble() * mapDuration / mediaDuration).roundToInt()
    }

    private fun mapToMediaTimeMs(mapMs: Int): Int {
        val mediaDuration = duration
        val mapDuration = measureMapDurationMs
        if (mediaDuration <= 0 || mapDuration <= 0) return mapMs
        return (mapMs.toDouble() * mediaDuration / mapDuration).roundToInt()
    }

    private fun timeToMeasureIdx(ms: Int): Int {
        val arr = measureStartMs
        if (arr.isEmpty()) {
            return -1
        }
        val mapMs = mediaToMapTimeMs(ms)
        var lo = 0; var hi = arr.size - 1; var ans = 0
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (arr[mid] <= mapMs) { ans = mid; lo = mid + 1 } else { hi = mid - 1 }
        }
        val cap = if (totalMeasures > 0) totalMeasures - 1 else arr.size - 1
        return ans.coerceIn(0, cap)
    }

    fun measureToTimeMs(idx: Int): Int {
        val arr = measureStartMs
        if (arr.isEmpty()) {
            return 0
        }
        val safeIdx = idx.coerceIn(0, arr.size - 1)
        val seekArr = measureSeekMs
        val mapMs = if (safeIdx in seekArr.indices) seekArr[safeIdx] else arr[safeIdx]
        return mapToMediaTimeMs(mapMs)
    }

    val midiTracks = mutableStateListOf<MidiTrackInfo>()

    var currentPosition by mutableIntStateOf(0)
        private set
    var duration by mutableIntStateOf(0)
        private set
    var isPlaying by mutableStateOf(false)
        private set
    var speed by mutableFloatStateOf(1.0f)
        private set
    var volume by mutableFloatStateOf(1.0f)
        private set
    var zoomScale by mutableFloatStateOf(1.0f)
        private set
    var isLoopEnabled by mutableStateOf(false)

    var scoreFileName by mutableStateOf<String?>(null)
    var midiFileName by mutableStateOf<String?>(null)
    var isScoreLoaded by mutableStateOf(false)
    var isScoreRendering by mutableStateOf(false)
        private set
    var isMidiLoaded by mutableStateOf(false)

    @Volatile private var resumePosition: Int = 0

    private val progressRunnable = object : Runnable {
        override fun run() {
            val synth = synthPlayer
            if (synth != null) {
                val cur = synth.currentPosition
                val dur = if (fullDuration > 0) fullDuration else synth.durationMs
                currentPosition = cur
                duration = dur
                if (synth.isPlaying) {
                    isPlaying = true
                    webViewHolder.webView?.evaluateJavascript("window.updateProgress($cur,$dur)", null)
                    if (totalMeasures > 0) {
                        val mIdx = timeToMeasureIdx(cur)
                        if (mIdx >= 0 && mIdx != lastMeasureIndex) {
                            lastMeasureIndex = mIdx
                            webViewHolder.webView?.evaluateJavascript("window.setCursorMeasure($mIdx)", null)
                        }
                    }
                } else if (isPlaying || cur >= dur - 1500) {
                    handlePlaybackCompleted("synth", cur, dur)
                    return
                } else {
                    isPlaying = false
                }
            } else {
                val mp = mediaPlayer
                if (mp != null) {
                try {
                    val cur = playbackBaseMs + mp.currentPosition
                    val dur = if (fullDuration > 0) fullDuration else if (cachedDuration > 0) cachedDuration else mp.duration
                    currentPosition = cur
                    duration = dur
                    isPlaying = mp.isPlaying
                    if (mp.isPlaying) {
                        webViewHolder.webView?.evaluateJavascript("window.updateProgress($cur,$dur)", null)
                        if (totalMeasures > 0) {
                            val mIdx = timeToMeasureIdx(cur)
                            if (mIdx >= 0 && mIdx != lastMeasureIndex) {
                                val msArr = measureStartMs; val tkArr = measureStartTick
                                val startMs = if (mIdx in msArr.indices) msArr[mIdx] else -1
                                val endMs = if (mIdx + 1 in msArr.indices) msArr[mIdx + 1] else dur
                                val startTk = if (mIdx in tkArr.indices) tkArr[mIdx] else -1
                                val endTk = if (mIdx + 1 in tkArr.indices) tkArr[mIdx + 1] else -1
                                if (DEBUG_LOGS) Log.d("measureSync", "[measureSync] playMs=$cur measure=$mIdx startMs=$startMs endMs=$endMs startTick=$startTk endTick=$endTk -> OSMD=$mIdx")
                                lastMeasureIndex = mIdx
                                webViewHolder.webView?.evaluateJavascript("window.setCursorMeasure($mIdx)", null)
                            }
                        }
                    }
                } catch (_: Exception) {
                    isPlaying = false; stopInternal(); notifyJsPlaybackStopped(); return
                }
                } else {
                isPlaying = false; currentPosition = resumePosition
                }
            }
            mainHandler.postDelayed(this, if (synthPlayer != null) 100 else 250)
        }
    }

    private fun startProgressLoop() {
        mainHandler.removeCallbacks(progressRunnable); mainHandler.postDelayed(progressRunnable, 100)
    }

    private fun stopProgressLoop() { mainHandler.removeCallbacks(progressRunnable) }

    private fun notifyJsPlaybackStopped() {
        try { webViewHolder.webView?.evaluateJavascript("window.onNativePlaybackStopped && window.onNativePlaybackStopped()", null) } catch (_: Exception) {}
    }

    private fun handlePlaybackCompleted(source: String, actualPosition: Int, actualDuration: Int) {
        if (DEBUG_LOGS) Log.d(tag, "[loop] completed source=$source loop=$isLoopEnabled pos=$actualPosition duration=$actualDuration resume=$resumePosition")
        stopProgressLoop()
        if (isLoopEnabled) {
            resumePosition = 0
            currentPosition = 0
            lastMeasureIndex = -1
            webViewHolder.webView?.evaluateJavascript("window.updateProgress(0,${actualDuration.coerceAtLeast(1)})", null)
            webViewHolder.webView?.evaluateJavascript("window.setCursorMeasure(0)", null)
            launchSynthOrMediaFromStart()
        } else {
            resumePosition = 0
            currentPosition = 0
            isPlaying = false
            stopInternal()
            notifyJsPlaybackStopped()
        }
    }

    private fun launchSynthOrMediaFromStart() {
        if (USE_FLUIDSYNTH_ENGINE) launchSynthPlayback(0) else launchPlayback(0)
    }

    fun loadMidi(base64: String) {
        try {
            stopInternal()
            rawBytes = Base64.decode(base64, Base64.DEFAULT)
            resumePosition = 0; currentPosition = 0; isMidiLoaded = true
            fullDuration = 0; playbackBaseMs = 0
            measureStartMs = IntArray(0); measureStartTick = IntArray(0)
            measureSeekMs = IntArray(0); measureSeekTick = IntArray(0)
            measureMapDurationMs = 0
            if (DEBUG_LOGS) Log.d(tag, "MIDI Loaded (boundaries cleared, awaiting JS rebuild)")
        } catch (e: Exception) { Log.e(tag, "loadMidi error", e) }
    }

    fun clearRuntimeCaches() {
        setMeasureBoundaryCacheFile(null)
    }

    fun play() = mainHandler.post {
        isPlaying = true
        if (USE_FLUIDSYNTH_ENGINE) {
            launchSynthPlayback(resumePosition)
        } else {
            val mp = mediaPlayer
            if (mp != null) {
                try {
                    seekMediaPlayer(mp, resumePosition, restartAfterSeek = true, reason = "play")
                } catch (_: Exception) { launchPlayback(resumePosition) }
            } else { launchPlayback(resumePosition) }
        }
    }

    fun stop() = mainHandler.post {
        isPlaying = false; val pos = safeGetPos(); resumePosition = pos; currentPosition = pos
        synthPlayer?.pause()
        mediaPlayer?.pause(); stopProgressLoop()
    }

    fun seekTo(timeMs: Int) = mainHandler.post {
        resumePosition = timeMs; currentPosition = timeMs
        if (USE_FLUIDSYNTH_ENGINE) {
            launchSynthPlayback(timeMs)
        } else {
            try {
                val mp = mediaPlayer
                if (mp != null) {
                    seekMediaPlayer(mp, timeMs, restartAfterSeek = mp.isPlaying, reason = "seekTo")
                }
            } catch (_: Exception) {}
        }
        lastMeasureIndex = -1
    }

    fun seekToMeasure(mIdx: Int) = mainHandler.post {
        if (DEBUG_LOGS) Log.d("tapSeek", "[tapSeek] player.seekToMeasure index=$mIdx totalMeasures=$totalMeasures duration=$duration mapSize=${measureStartMs.size}")
        if (totalMeasures <= 0 || duration <= 0) {
            if (DEBUG_LOGS) Log.d("tapSeek", "[tapSeek] seekToMeasure aborted: totalMeasures or duration is 0")
            return@post
        }
        if (measureStartMs.isEmpty()) {
            if (DEBUG_LOGS) Log.d("tapSeek", "[tapSeek] seekToMeasure aborted: measure map is empty")
            return@post
        }
        val targetMs = measureToTimeMs(mIdx)
        val tk = if (mIdx in measureSeekTick.indices) measureSeekTick[mIdx] else if (mIdx in measureStartTick.indices) measureStartTick[mIdx] else -1
        val clipTick = if (mIdx in measureStartTick.indices) measureStartTick[mIdx] else tk
        val boundaryMs = if (mIdx in measureStartMs.indices) measureStartMs[mIdx] else -1
        val seekMapMs = if (mIdx in measureSeekMs.indices) measureSeekMs[mIdx] else -1
        val boundaryMediaMs = if (boundaryMs >= 0) mapToMediaTimeMs(boundaryMs) else targetMs
        val prevBoundaryMs = if (mIdx > 0 && mIdx - 1 in measureStartMs.indices) mapToMediaTimeMs(measureStartMs[mIdx - 1]) else 0
        val maxPreroll = (boundaryMediaMs - prevBoundaryMs).coerceAtLeast(0)
        val prerollMs = minOf(TAP_SEEK_PREROLL_MS, maxPreroll)
        val clipBaseMs = (boundaryMediaMs - prerollMs).coerceAtLeast(0)
        val prevTick = if (mIdx > 0 && mIdx - 1 in measureStartTick.indices) measureStartTick[mIdx - 1] else 0
        val startTick = if (mIdx in measureStartTick.indices) measureStartTick[mIdx] else clipTick
        val tickSpan = (startTick - prevTick).coerceAtLeast(1)
        val msSpan = (boundaryMediaMs - prevBoundaryMs).coerceAtLeast(1)
        val prerollTick = (tickSpan.toDouble() * prerollMs / msSpan).roundToInt()
        val seekTickForSynth = (startTick - prerollTick).coerceAtLeast(prevTick).coerceAtLeast(0)
        if (DEBUG_LOGS) Log.d("tapSeek", "[tapSeek] targetMeasure=$mIdx prerollMs=$prerollMs targetMs=$targetMs boundaryMs=$boundaryMs seekMapMs=$seekMapMs tick=$tk clipTick=$clipTick synthSeekTick=$seekTickForSynth clipBaseMs=$clipBaseMs -> OSMD=$mIdx")
        resumePosition = clipBaseMs
        currentPosition = clipBaseMs
        if (USE_FLUIDSYNTH_ENGINE) launchSynthPlayback(clipBaseMs, seekTickForSynth)
        else if (clipTick >= 0) launchPlaybackFromTick(clipTick, clipBaseMs)
        else launchPlayback(targetMs)
        lastMeasureIndex = mIdx
        webViewHolder.webView?.evaluateJavascript("window.setCursorMeasure($mIdx)", null)
    }

    fun setMute(trackIndex: Int, muted: Boolean) = mainHandler.post {
        if (muted) mutedTracks.add(trackIndex) else mutedTracks.remove(trackIndex)
        if (trackIndex in midiTracks.indices) { midiTracks[trackIndex] = midiTracks[trackIndex].copy(isEnabled = !muted) }
        if (USE_FLUIDSYNTH_ENGINE) {
            scheduleSynthMixerRestart()
        } else if (mediaPlayer != null) launchPlayback(safeGetPos())
    }

    fun setTrackVolume(trackIndex: Int, v: Float) = mainHandler.post {
        val finalVol = v.coerceIn(0.0f, 1.5f); trackVolumes[trackIndex] = finalVol
        if (trackIndex in midiTracks.indices) { midiTracks[trackIndex] = midiTracks[trackIndex].copy(volume = finalVol) }
        if (USE_FLUIDSYNTH_ENGINE) {
            scheduleSynthMixerRestart()
        } else if (mediaPlayer != null) launchPlayback(safeGetPos())
    }

    private fun scheduleSynthMixerRestart() {
        if (synthPlayer == null && mediaPlayer == null && !isPlaying) return
        val requestedPos = safeGetPos()
        mixerRestartGeneration++
        val gen = mixerRestartGeneration
        mainHandler.postDelayed({
            if (gen != mixerRestartGeneration) return@postDelayed
            val latestPos = maxOf(safeGetPos(), requestedPos)
            if (DEBUG_LOGS) Log.d("tapSeek", "[tapSeek] mixer restart pos=$latestPos requested=$requestedPos current=$currentPosition")
            launchSynthPlayback(latestPos)
        }, 350)
    }

    fun setPlaybackSpeed(s: Float) = mainHandler.post {
        val newSpeed = (s * 10f).roundToInt() / 10f
        val clampedSpeed = newSpeed.coerceIn(0.5f, 1.5f)
        if (speed != clampedSpeed) { speed = clampedSpeed; if (USE_FLUIDSYNTH_ENGINE) synthPlayer?.setSpeed(clampedSpeed); mediaPlayer?.let { applySpeedToMp(it) } }
    }

    private fun applySpeedToMp(mp: MediaPlayer) {
        try { val params = mp.playbackParams; params.speed = speed; mp.playbackParams = params } catch (_: Exception) {}
    }

    fun setGlobalVolume(v: Float) = mainHandler.post {
        volume = v.coerceIn(0.0f, 1.0f); if (USE_FLUIDSYNTH_ENGINE) synthPlayer?.setGain(volume); mediaPlayer?.let { applyVolumeToMp(it) }
    }

    private fun applyVolumeToMp(mp: MediaPlayer) {
        try { mp.setVolume(volume, volume) } catch (_: Exception) {}
    }

    private fun seekMediaPlayer(mp: MediaPlayer, timeMs: Int, restartAfterSeek: Boolean, reason: String) {
        seekGeneration++
        val gen = seekGeneration
        val target = timeMs.coerceAtLeast(0)
        var completed = false
        stopProgressLoop()
        if (restartAfterSeek) {
            runCatching { if (mp.isPlaying) mp.pause() }
            isPlaying = true
        }

        fun finishSeek(source: String) {
            if (gen != seekGeneration || mediaPlayer !== mp) return
            completed = true
            resumePosition = target
            currentPosition = target
            if (DEBUG_LOGS) Log.d("tapSeek", "[tapSeek] seekComplete source=$source reason=$reason targetMs=$target restart=$restartAfterSeek actual=${safeGetPos()}")
            if (restartAfterSeek) {
                runCatching {
                    applySpeedToMp(mp)
                    applyVolumeToMp(mp)
                    mp.start()
                    isPlaying = true
                    startProgressLoop()
                }
            } else {
                isPlaying = false
            }
        }

        mp.setOnSeekCompleteListener { finishSeek("callback") }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                mp.seekTo(target.toLong(), MediaPlayer.SEEK_CLOSEST)
            } else {
                mp.seekTo(target)
            }
            mainHandler.postDelayed({ if (!completed) finishSeek("fallback") }, 350)
        } catch (e: Exception) {
            Log.e("tapSeek", "[tapSeek] seek failed reason=$reason targetMs=$target", e)
            if (restartAfterSeek) runCatching { mp.start(); startProgressLoop() }
        }
    }

    fun setZoomScale(s: Float) = mainHandler.post {
        zoomScale = s.coerceIn(0.45f, 2.0f)
        sendToJs("window.setZoomScale($zoomScale)")
    }

    fun updateZoomFromJs(s: Float) = mainHandler.post {
        zoomScale = s.coerceIn(0.45f, 2.0f)
    }

    fun setMidiTracksInfo(tracks: List<MidiTrackInfo>) {
        midiTracks.clear(); midiTracks.addAll(tracks); mutedTracks.clear(); trackVolumes.clear()
        tracks.forEachIndexed { index, info ->
            if (!info.isEnabled) mutedTracks.add(index)
            trackVolumes[index] = info.volume
        }
    }

    fun decodedMidiTrackNames(): List<String> {
        return rawBytes?.let { MidiTrackNameParser.parseNoteTrackNames(it) } ?: emptyList()
    }

    fun updateTotalMeasures(count: Int) {
        totalMeasures = count; lastMeasureIndex = -1; isScoreLoaded = true; isScoreRendering = false
    }

    fun beginScoreRendering() {
        isScoreLoaded = false
        isScoreRendering = true
    }

    fun failScoreRendering() {
        isScoreRendering = false
    }

    fun release() = mainHandler.post { stopInternal() }

    fun sendToJs(jsCall: String) {
        mainHandler.post { webViewHolder.evaluate(jsCall) }
    }

    private fun launchPlayback(seekMs: Int) {
        val bytes = rawBytes ?: return
        stopInternal(); isPlaying = true; val gen = playGeneration
        val mutedSnapshot = mutedTracks.toSet(); val volSnapshot = trackVolumes.toMap()
        Thread {
            try {
                val processed = MidiTrackMuter.applyMutesAndVolumes(bytes, mutedSnapshot, volSnapshot)
                val tmp = File(context.cacheDir, "play.mid"); tmp.writeBytes(processed)
        val path = tmp.absolutePath
                mainHandler.post { if (gen == playGeneration) setupMediaPlayer(path, seekMs, gen, 0) }
            } catch (_: Exception) {}
        }.start()
    }

    private fun launchSynthPlayback(seekMs: Int, seekTick: Int? = null) {
        val bytes = rawBytes ?: return
        stopInternal()
        isPlaying = true
        val gen = playGeneration
        val mutedSnapshot = mutedTracks.toSet()
        val volSnapshot = trackVolumes.toMap()
        Thread {
            try {
                val processed = MidiTrackMuter.applyMutesAndVolumes(bytes, mutedSnapshot, volSnapshot)
                val synth = FluidSynthMidiPlayer(context, processed, measureMapDurationMs)
                synth.setGain(volume)
                synth.setSpeed(speed)
                mainHandler.post {
                    if (gen != playGeneration) {
                        synth.stop()
                        return@post
                    }
                    synthPlayer = synth
                    val synthDuration = synth.durationMs.coerceAtLeast(1000)
                    fullDuration = synthDuration
                    duration = synthDuration
                    playbackBaseMs = 0
                    resumePosition = seekMs.coerceAtLeast(0)
                    currentPosition = resumePosition
                    if (DEBUG_LOGS) Log.d("tapSeek", "[tapSeek] fluidsynth playback startMs=$resumePosition seekTick=$seekTick duration=$synthDuration safePos=${safeGetPos()} events=${FluidMidiEventParser.parse(processed).size}")
                    synth.play(resumePosition, seekTick)
                    startProgressLoop()
                }
            } catch (e: Exception) {
                Log.e("tapSeek", "[tapSeek] synth playback failed, falling back to MediaPlayer", e)
                mainHandler.post { if (gen == playGeneration) launchPlayback(seekMs) }
            }
        }.start()
    }

    private fun launchPlaybackFromTick(startTick: Int, baseMs: Int) {
        val bytes = rawBytes ?: return
        stopInternal(); isPlaying = true; val gen = playGeneration
        val mutedSnapshot = mutedTracks.toSet(); val volSnapshot = trackVolumes.toMap()
        Thread {
            try {
                val processed = MidiTrackMuter.applyMutesAndVolumes(bytes, mutedSnapshot, volSnapshot)
                val clipped = MidiClipper.clipFromTick(processed, startTick)
                val tmp = File(context.cacheDir, "play_clip.mid"); tmp.writeBytes(clipped)
                val path = tmp.absolutePath
                if (DEBUG_LOGS) Log.d("tapSeek", "[tapSeek] clipped playback startTick=$startTick baseMs=$baseMs bytes=${clipped.size}")
                mainHandler.post { if (gen == playGeneration) setupMediaPlayer(path, 0, gen, baseMs) }
            } catch (e: Exception) {
                Log.e("tapSeek", "[tapSeek] clip playback failed, falling back to seek", e)
                mainHandler.post { if (gen == playGeneration) launchPlayback(baseMs) }
            }
        }.start()
    }

    private fun setupMediaPlayer(path: String, seekMs: Int, gen: Int, baseMs: Int) {
        val mp = try { MediaPlayer().apply { setDataSource(path) } } catch (_: Exception) { return }
        mp.setOnPreparedListener { prepared ->
            if (gen != playGeneration) { runCatching { prepared.release() }; return@setOnPreparedListener }
            playbackBaseMs = baseMs
            cachedDuration = prepared.duration
            if (baseMs == 0) fullDuration = prepared.duration
            duration = if (fullDuration > 0) fullDuration else prepared.duration
            try { seekMediaPlayer(prepared, seekMs, restartAfterSeek = true, reason = "prepare") } catch (_: Exception) {}
        }
        mp.setOnCompletionListener { 
            handlePlaybackCompleted("mediaPlayer", playbackBaseMs + runCatching { it.currentPosition }.getOrDefault(0), duration)
        }
        mp.setOnErrorListener { _, _, _ -> isPlaying = false; stopInternal(); notifyJsPlaybackStopped(); true }
        mediaPlayer = mp; try { mp.prepareAsync() } catch (_: Exception) { runCatching { mp.release() }; mediaPlayer = null; isPlaying = false }
    }

    private fun stopInternal() {
        isPlaying = false; playGeneration++; stopProgressLoop(); lastMeasureIndex = -1
        val synth = synthPlayer; synthPlayer = null
        synth?.stop()
        val mp = mediaPlayer; mediaPlayer = null; cachedDuration = 0
        if (mp != null) { Thread { runCatching { if (mp.isPlaying) mp.stop() }; runCatching { mp.release() } }.start() }
    }

    private fun safeGetPos() = try {
        val synthPos = synthPlayer?.currentPosition ?: -1
        val mediaPos = mediaPlayer?.let { playbackBaseMs + it.currentPosition } ?: -1
        maxOf(synthPos, mediaPos, currentPosition, resumePosition, playbackBaseMs, 0)
    } catch (_: Exception) {
        maxOf(currentPosition, resumePosition, playbackBaseMs, 0)
    }
}

// ================================================================
// AndroidAppBridge
// ================================================================
class AndroidAppBridge(private val player: MidiPlayer) {
    @JavascriptInterface fun loadScore(base64: String, extension: String) {
        if (extension.lowercase().trimStart('.') == "mxl" && base64.isNotEmpty()) processMxlAsync(base64)
    }
    @JavascriptInterface fun loadMidi(base64: String) = player.loadMidi(base64)
    @JavascriptInterface fun playMidi() = player.play()
    @JavascriptInterface fun stopMidi() = player.stop()
    @JavascriptInterface fun seekTo(timeMs: Int) = player.seekTo(timeMs)
    @JavascriptInterface fun seekToMeasure(index: Int) {
        if (DEBUG_LOGS) Log.d("tapSeek", "[tapSeek] bridge received measure=$index")
        player.seekToMeasure(index)
    }
    @JavascriptInterface fun toggleMute(trackIndex: Int, isMuted: Boolean) = player.setMute(trackIndex, isMuted)
    @JavascriptInterface fun onScoreLoaded(measureCount: Int) = player.updateTotalMeasures(measureCount)
    @JavascriptInterface fun onScoreRenderFailed() = player.failScoreRendering()
    @JavascriptInterface fun setScoreFileName(name: String) { player.scoreFileName = name }
    @JavascriptInterface fun setMidiFileName(name: String) { player.midiFileName = name }
    @JavascriptInterface fun updateZoomFromJs(scale: Float) = player.updateZoomFromJs(scale)
    @JavascriptInterface fun setMeasureBoundaries(json: String) {
        try {
            val obj = JSONObject(json)
            val msJson = obj.getJSONArray("ms"); val tkJson = obj.getJSONArray("tick")
            val n = minOf(msJson.length(), tkJson.length())
            val ms = IntArray(n) { msJson.getInt(it) }
            val tk = IntArray(n) { tkJson.getInt(it) }
            val seekMsJson = obj.optJSONArray("seekMs")
            val seekTkJson = obj.optJSONArray("seekTick")
            val seekMs = IntArray(n) { i -> if (seekMsJson != null && i < seekMsJson.length()) seekMsJson.getInt(i) else ms[i] }
            val seekTk = IntArray(n) { i -> if (seekTkJson != null && i < seekTkJson.length()) seekTkJson.getInt(i) else tk[i] }
            val durationMs = obj.optInt("durationMs", 0)
            player.setMeasureBoundaries(ms, tk, seekMs, seekTk, durationMs)
            player.cacheMeasureBoundariesJson(json)
        } catch (e: Exception) { Log.e("measureMap", "[measureMap] parse failed", e) }
    }

    @JavascriptInterface fun setMidiTracks(json: String) {
        try {
            val arr = JSONArray(json); val list = mutableListOf<MidiTrackInfo>()
            val decodedNames = player.decodedMidiTrackNames()
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val jsName = obj.optString("name", "")
                val name = decodedNames.getOrNull(i)?.takeIf { it.isNotBlank() }
                    ?: MidiTrackNameParser.cleanDisplayName(jsName, i)
                list.add(MidiTrackInfo(name, obj.getBoolean("enabled"), 1.0f))
            }
            player.setMidiTracksInfo(list)
        } catch (_: Exception) {}
    }

    fun processMxlAsync(base64: String) {
        Thread {
            try {
                val started = SystemClock.elapsedRealtime()
                PerfTrace.log("mxl decode start", "base64Chars=${base64.length}")
                val mxlBytes = Base64.decode(base64, Base64.DEFAULT)
                PerfTrace.log("mxl decoded", "bytes=${mxlBytes.size} decodeMs=${SystemClock.elapsedRealtime() - started}")
                val unzipStarted = SystemClock.elapsedRealtime()
                val xmlString = SongManager.extractMusicXmlFromMxl(mxlBytes)
                if (xmlString != null) {
                    PerfTrace.log("mxl unzipped", "xmlChars=${xmlString.length} unzipMs=${SystemClock.elapsedRealtime() - unzipStarted} totalMs=${SystemClock.elapsedRealtime() - started}")
                    val xmlBase64 = Base64.encodeToString(xmlString.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
                    PerfTrace.log("mxl send to js", "base64Chars=${xmlBase64.length}")
                    player.sendToJs("window.onMusicXmlReceived && window.onMusicXmlReceived('$xmlBase64')")
                }
            } catch (_: Exception) {}
        }.start()
    }
}

// ================================================================
// UI Components
// ================================================================

@Composable
fun MidiWebView(bridge: AndroidAppBridge, webViewHolder: WebViewHolder, modifier: Modifier = Modifier) {
    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            PerfTrace.log("webview create start")
            WebView(ctx).apply {
                PerfTrace.log("webview instance created")
                webViewHolder.attach(this)
                webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView?, url: String?) {
                        PerfTrace.log("webview page finished", "url=$url")
                        view?.let { webViewHolder.markPageReady(it) }
                        super.onPageFinished(view, url)
                    }
                }
                webChromeClient = object : android.webkit.WebChromeClient() {
                    override fun onConsoleMessage(m: ConsoleMessage): Boolean {
                        if (DEBUG_LOGS || PERF_LOGS || m.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                            Log.d("WebViewJS", m.message())
                        }
                        return true
                    }
                }
                @Suppress("SetJavaScriptEnabled")
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.allowFileAccess = true
                settings.allowContentAccess = true
                
                // Pinch zoom is handled in JavaScript so WebView's native zoom
                // does not pan/scale the page at the same time.
                settings.setSupportZoom(false)
                settings.builtInZoomControls = false
                settings.displayZoomControls = false
                
                addJavascriptInterface(bridge, "AndroidApp")
                PerfTrace.log("webview loadUrl start")
                loadUrl("file:///android_asset/index.html")
            }
        }
    )
}

@Composable
fun MenuScreen(
    player: MidiPlayer,
    onPickScore: () -> Unit,
    onPickMidi: () -> Unit,
    onOpen: () -> Unit,
    onOpenSaved: () -> Unit
) {
    Column(
        modifier = Modifier.fillMaxSize().padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Text("MIDI Player", style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(48.dp))
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.medium,
            color = MaterialTheme.colorScheme.surfaceVariant,
            tonalElevation = 2.dp
        ) {
            Column(Modifier.padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text("楽譜を読み込む", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(16.dp))
                Button(
                    onClick = { onPickScore() },
                    modifier = Modifier.fillMaxWidth().height(56.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = if (player.isScoreLoaded) Color(0xFF388E3C) else MaterialTheme.colorScheme.primary)
                ) {
                    Text(if (player.isScoreLoaded) "✓ 楽譜選択済み" else "🎼 .xml / .mxl を選択")
                }
                player.scoreFileName?.let {
                    Text(it, style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(top = 4.dp))
                }
                Spacer(Modifier.height(12.dp))
                Button(
                    onClick = { onPickMidi() },
                    modifier = Modifier.fillMaxWidth().height(56.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = if (player.isMidiLoaded) Color(0xFF388E3C) else MaterialTheme.colorScheme.primary)
                ) {
                    Text(if (player.isMidiLoaded) "✓ 音源選択済み" else "🎵 .mid / .midi を選択")
                }
                player.midiFileName?.let {
                    Text(it, style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(top = 4.dp))
                }
            }
        }
        Spacer(Modifier.height(24.dp))
        Button(
            onClick = onOpen,
            enabled = player.isScoreLoaded && player.isMidiLoaded,
            modifier = Modifier.fillMaxWidth().height(64.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = MaterialTheme.colorScheme.primary,
                disabledContainerColor = Color.Gray.copy(alpha = 0.5f)
            )
        ) {
            Text("開く", fontSize = 18.sp)
        }
        Spacer(Modifier.height(12.dp))
        Button(
            onClick = onOpenSaved,
            modifier = Modifier.fillMaxWidth().height(64.dp),
            colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.secondary)
        ) {
            Text("保存したファイルを開く", fontSize = 18.sp)
        }
    }
}

@Composable
fun SavedSongsScreen(
    context: Context,
    onBack: () -> Unit,
    onSelectSong: (SongMetadata) -> Unit
) {
    val songs = remember { mutableStateListOf<SongMetadata>().apply { addAll(SongManager.listSongs(context)) } }
    var searchQuery by remember { mutableStateOf("") }
    var songToDelete by remember { mutableStateOf<SongMetadata?>(null) }

    val filteredSongs = if (searchQuery.isEmpty()) {
        songs
    } else {
        songs.filter { it.title.contains(searchQuery, ignoreCase = true) }
    }

    if (songToDelete != null) {
        AlertDialog(
            onDismissRequest = { songToDelete = null },
            title = { Text("削除の確認") },
            text = { Text("「${songToDelete?.title}」を削除しますか？") },
            confirmButton = {
                Button(onClick = {
                    songToDelete?.let { song ->
                        if (SongManager.deleteSong(context, song.songId)) {
                            songs.remove(song)
                        }
                    }
                    songToDelete = null
                }) { Text("削除") }
            },
            dismissButton = {
                Button(onClick = { songToDelete = null }) { Text("キャンセル") }
            }
        )
    }

    Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) { Text("←", fontSize = 24.sp) }
            Spacer(Modifier.width(8.dp))
            Text("保存済み曲一覧", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        }
        Spacer(Modifier.height(16.dp))
        
        OutlinedTextField(
            value = searchQuery,
            onValueChange = { searchQuery = it },
            modifier = Modifier.fillMaxWidth(),
            placeholder = { Text("曲名で検索") },
            singleLine = true
        )
        
        Spacer(Modifier.height(16.dp))
        
        if (songs.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("保存済みファイルはありません", color = Color.Gray)
            }
        } else {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(filteredSongs) { song ->
                    Card(
                        modifier = Modifier.fillMaxWidth().clickable { onSelectSong(song) },
                        elevation = CardDefaults.cardElevation(2.dp)
                    ) {
                        Row(
                            modifier = Modifier.padding(16.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(song.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                                Text("保存日: ${song.savedAt}", style = MaterialTheme.typography.labelSmall, color = Color.Gray)
                            }
                            IconButton(onClick = { songToDelete = song }) {
                                Text("🗑", fontSize = 20.sp)
                            }
                        }
                    }
                }
            }
        }
    }
}

private enum class PlayerIconKind { Home, Repeat, Previous, Next, Play, Pause, ExpandLess, ExpandMore }

@Composable
private fun PlayerGlyph(
    kind: PlayerIconKind,
    modifier: Modifier = Modifier,
    color: Color = Color(0xFF111111)
) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val s = minOf(w, h)
        val stroke = Stroke(
            width = s * 0.11f,
            cap = StrokeCap.Round,
            join = StrokeJoin.Round
        )
        fun x(v: Float) = w * v
        fun y(v: Float) = h * v
        when (kind) {
            PlayerIconKind.Home -> {
                val roof = Path().apply {
                    moveTo(x(0.14f), y(0.50f))
                    lineTo(x(0.50f), y(0.18f))
                    lineTo(x(0.86f), y(0.50f))
                }
                drawPath(roof, color, style = stroke)
                val body = Path().apply {
                    moveTo(x(0.25f), y(0.48f))
                    lineTo(x(0.25f), y(0.86f))
                    lineTo(x(0.75f), y(0.86f))
                    lineTo(x(0.75f), y(0.48f))
                }
                drawPath(body, color, style = stroke)
                drawLine(color, start = androidx.compose.ui.geometry.Offset(x(0.45f), y(0.86f)), end = androidx.compose.ui.geometry.Offset(x(0.45f), y(0.63f)), strokeWidth = s * 0.09f, cap = StrokeCap.Round)
                drawLine(color, start = androidx.compose.ui.geometry.Offset(x(0.55f), y(0.86f)), end = androidx.compose.ui.geometry.Offset(x(0.55f), y(0.63f)), strokeWidth = s * 0.09f, cap = StrokeCap.Round)
            }
            PlayerIconKind.Repeat -> {
                drawLine(color, androidx.compose.ui.geometry.Offset(x(0.22f), y(0.34f)), androidx.compose.ui.geometry.Offset(x(0.76f), y(0.34f)), strokeWidth = s * 0.10f, cap = StrokeCap.Round)
                drawLine(color, androidx.compose.ui.geometry.Offset(x(0.78f), y(0.34f)), androidx.compose.ui.geometry.Offset(x(0.64f), y(0.22f)), strokeWidth = s * 0.10f, cap = StrokeCap.Round)
                drawLine(color, androidx.compose.ui.geometry.Offset(x(0.78f), y(0.34f)), androidx.compose.ui.geometry.Offset(x(0.64f), y(0.46f)), strokeWidth = s * 0.10f, cap = StrokeCap.Round)
                drawLine(color, androidx.compose.ui.geometry.Offset(x(0.78f), y(0.66f)), androidx.compose.ui.geometry.Offset(x(0.24f), y(0.66f)), strokeWidth = s * 0.10f, cap = StrokeCap.Round)
                drawLine(color, androidx.compose.ui.geometry.Offset(x(0.22f), y(0.66f)), androidx.compose.ui.geometry.Offset(x(0.36f), y(0.54f)), strokeWidth = s * 0.10f, cap = StrokeCap.Round)
                drawLine(color, androidx.compose.ui.geometry.Offset(x(0.22f), y(0.66f)), androidx.compose.ui.geometry.Offset(x(0.36f), y(0.78f)), strokeWidth = s * 0.10f, cap = StrokeCap.Round)
            }
            PlayerIconKind.Previous, PlayerIconKind.Next -> {
                val flip = kind == PlayerIconKind.Previous
                val barX = if (flip) 0.24f else 0.76f
                drawLine(color, androidx.compose.ui.geometry.Offset(x(barX), y(0.22f)), androidx.compose.ui.geometry.Offset(x(barX), y(0.78f)), strokeWidth = s * 0.12f, cap = StrokeCap.Round)
                val tri = Path().apply {
                    if (flip) {
                        moveTo(x(0.78f), y(0.20f)); lineTo(x(0.34f), y(0.50f)); lineTo(x(0.78f), y(0.80f))
                    } else {
                        moveTo(x(0.22f), y(0.20f)); lineTo(x(0.66f), y(0.50f)); lineTo(x(0.22f), y(0.80f))
                    }
                    close()
                }
                drawPath(tri, color)
            }
            PlayerIconKind.Play -> {
                val tri = Path().apply {
                    moveTo(x(0.28f), y(0.18f)); lineTo(x(0.78f), y(0.50f)); lineTo(x(0.28f), y(0.82f)); close()
                }
                drawPath(tri, color)
            }
            PlayerIconKind.Pause -> {
                drawRoundRect(color, topLeft = androidx.compose.ui.geometry.Offset(x(0.28f), y(0.18f)), size = androidx.compose.ui.geometry.Size(w * 0.16f, h * 0.64f))
                drawRoundRect(color, topLeft = androidx.compose.ui.geometry.Offset(x(0.56f), y(0.18f)), size = androidx.compose.ui.geometry.Size(w * 0.16f, h * 0.64f))
            }
            PlayerIconKind.ExpandLess, PlayerIconKind.ExpandMore -> {
                val up = kind == PlayerIconKind.ExpandLess
                val p1 = if (up) androidx.compose.ui.geometry.Offset(x(0.25f), y(0.62f)) else androidx.compose.ui.geometry.Offset(x(0.25f), y(0.38f))
                val p2 = if (up) androidx.compose.ui.geometry.Offset(x(0.50f), y(0.36f)) else androidx.compose.ui.geometry.Offset(x(0.50f), y(0.64f))
                val p3 = if (up) androidx.compose.ui.geometry.Offset(x(0.75f), y(0.62f)) else androidx.compose.ui.geometry.Offset(x(0.75f), y(0.38f))
                drawLine(color, p1, p2, strokeWidth = s * 0.12f, cap = StrokeCap.Round)
                drawLine(color, p2, p3, strokeWidth = s * 0.12f, cap = StrokeCap.Round)
            }
        }
    }
}

@Composable
fun MidiControlBar(player: MidiPlayer, onBackToMenu: () -> Unit) {
    var isExpanded by remember { mutableStateOf(false) }
    var sliderValue by remember(player.currentPosition) { mutableFloatStateOf(player.currentPosition.toFloat()) }
    var isDragging by remember { mutableStateOf(false) }
    var isHorizontalMode by remember { mutableStateOf(true) }
    var isAutoFollow by remember { mutableStateOf(true) }
    var isCursorVisible by remember { mutableStateOf(true) }
    var measureSearch by remember { mutableStateOf("") }

    LaunchedEffect(Unit) {
        player.sendToJs("window.setRenderMode(true)")
        player.sendToJs("window.setAutoFollow(true)")
        player.sendToJs("window.setCursorVisible(true)")
    }

    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.95f),
        tonalElevation = 8.dp, shadowElevation = 8.dp
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onBackToMenu, modifier = Modifier.size(36.dp)) {
                    PlayerGlyph(PlayerIconKind.Home, modifier = Modifier.size(22.dp))
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                    IconButton(onClick = { player.isLoopEnabled = !player.isLoopEnabled }, modifier = Modifier.size(36.dp)) {
                        PlayerGlyph(
                            PlayerIconKind.Repeat,
                            modifier = Modifier.size(22.dp),
                            color = if (player.isLoopEnabled) MaterialTheme.colorScheme.primary else Color(0xFF222222).copy(alpha = 0.62f)
                        )
                    }
                    IconButton(onClick = { if (player.totalMeasures > 0) player.seekToMeasure(maxOf(0, player.lastMeasureIndex - 1)) }, modifier = Modifier.size(34.dp)) {
                        PlayerGlyph(PlayerIconKind.Previous, modifier = Modifier.size(21.dp))
                    }
                    IconButton(onClick = { if (player.isPlaying) player.stop() else player.play() }, modifier = Modifier.size(44.dp)) {
                        PlayerGlyph(
                            if (player.isPlaying) PlayerIconKind.Pause else PlayerIconKind.Play,
                            modifier = Modifier.size(28.dp),
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                    IconButton(onClick = { if (player.totalMeasures > 0) player.seekToMeasure(minOf(player.totalMeasures - 1, player.lastMeasureIndex + 1)) }, modifier = Modifier.size(34.dp)) {
                        PlayerGlyph(PlayerIconKind.Next, modifier = Modifier.size(21.dp))
                    }
                }
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(text = if (player.totalMeasures > 0) "小節 ${player.lastMeasureIndex + 1} / ${player.totalMeasures}" else "小節 - / -", style = MaterialTheme.typography.labelSmall)
                    Text(text = "${formatTime(player.currentPosition)} / ${formatTime(player.duration)}", style = MaterialTheme.typography.labelSmall, fontFamily = FontFamily.Monospace)
                }
                IconButton(onClick = { isExpanded = !isExpanded }, modifier = Modifier.size(34.dp)) {
                    PlayerGlyph(
                        if (isExpanded) PlayerIconKind.ExpandMore else PlayerIconKind.ExpandLess,
                        modifier = Modifier.size(22.dp)
                    )
                }
            }
            Slider(
                value = if (isDragging) sliderValue else player.currentPosition.toFloat(),
                onValueChange = { isDragging = true; sliderValue = it },
                onValueChangeFinished = { isDragging = false; player.seekTo(sliderValue.toInt()) },
                valueRange = 0f..player.duration.toFloat().coerceAtLeast(1f),
                modifier = Modifier.fillMaxWidth().height(24.dp)
            )
            AnimatedVisibility(visible = isExpanded) {
                Column(modifier = Modifier.fillMaxWidth().padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                        Text("音量", style = MaterialTheme.typography.labelMedium, modifier = Modifier.width(40.dp))
                        Slider(value = player.volume, onValueChange = { player.setGlobalVolume(it) }, modifier = Modifier.weight(1f).height(32.dp))
                        Text("${(player.volume * 100).toInt()}%", style = MaterialTheme.typography.labelSmall, modifier = Modifier.width(40.dp))
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                        Text("拡大", style = MaterialTheme.typography.labelMedium, modifier = Modifier.width(40.dp))
                        Slider(value = player.zoomScale, onValueChange = { player.setZoomScale(it) }, valueRange = 0.45f..2.0f, modifier = Modifier.weight(1f).height(32.dp))
                        Text("${((player.zoomScale * 100).toInt())}%", style = MaterialTheme.typography.labelSmall, modifier = Modifier.width(40.dp))
                    }
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("速度", style = MaterialTheme.typography.labelMedium)
                            IconButton(onClick = { player.setPlaybackSpeed(player.speed - 0.1f) }, modifier = Modifier.size(28.dp)) { Text("-") }
                            Text("${((player.speed * 10).toInt() / 10.0)}x", style = MaterialTheme.typography.labelMedium)
                            IconButton(onClick = { player.setPlaybackSpeed(player.speed + 0.1f) }, modifier = Modifier.size(28.dp)) { Text("+") }
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("バー", style = MaterialTheme.typography.labelSmall)
                            Switch(checked = isCursorVisible, onCheckedChange = { isCursorVisible = it; player.sendToJs("window.setCursorVisible($it)") }, modifier = Modifier.scale(0.6f))
                            Spacer(Modifier.width(8.dp))
                            Text("追従", style = MaterialTheme.typography.labelSmall)
                            Switch(checked = isAutoFollow, onCheckedChange = { isAutoFollow = it; player.sendToJs("window.setAutoFollow($it)") }, modifier = Modifier.scale(0.6f))
                            Spacer(Modifier.width(8.dp))
                            Text(if (isHorizontalMode) "横" else "縦", style = MaterialTheme.typography.labelSmall)
                            Switch(checked = isHorizontalMode, onCheckedChange = { isHorizontalMode = it; player.sendToJs("window.setRenderMode($it)") }, modifier = Modifier.scale(0.6f))
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text("小節", style = MaterialTheme.typography.labelMedium, modifier = Modifier.width(40.dp))
                        OutlinedTextField(
                            value = measureSearch,
                            onValueChange = { value -> measureSearch = value.filter { it.isDigit() }.take(4) },
                            modifier = Modifier.width(96.dp),
                            singleLine = true,
                            textStyle = MaterialTheme.typography.bodyMedium,
                            placeholder = { Text("例: 24") }
                        )
                        Button(
                            onClick = {
                                val target = measureSearch.toIntOrNull()
                                if (target != null && player.totalMeasures > 0) {
                                    val idx = (target - 1).coerceIn(0, player.totalMeasures - 1)
                                    player.seekToMeasure(idx)
                                    player.sendToJs("window.jumpToMeasure && window.jumpToMeasure($idx)")
                                }
                            },
                            modifier = Modifier.height(40.dp)
                        ) { Text("再生") }
                    }
                    HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                    Text("パートミキサー", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                    LazyColumn(modifier = Modifier.fillMaxWidth().heightIn(max = 300.dp)) {
                        itemsIndexed(player.midiTracks) { index, track ->
                            Column(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                    Checkbox(checked = track.isEnabled, onCheckedChange = { player.setMute(index, !it) }, modifier = Modifier.scale(0.8f))
                                    Text(text = track.name, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                                    Text(text = "${(track.volume * 100).toInt()}%", style = MaterialTheme.typography.labelSmall, modifier = Modifier.width(40.dp))
                                }
                                Slider(value = track.volume, onValueChange = { trackVolume -> player.setTrackVolume(index, trackVolume) }, valueRange = 0.0f..1.5f, modifier = Modifier.padding(start = 40.dp).height(24.dp))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun ScoreLoadingOverlay(player: MidiPlayer) {
    if (!player.isScoreRendering) return
    Box(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center
    ) {
        Surface(
            color = MaterialTheme.colorScheme.surface.copy(alpha = 0.86f),
            tonalElevation = 6.dp,
            shadowElevation = 6.dp,
            shape = MaterialTheme.shapes.medium
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 3.dp)
                Column {
                    Text("楽譜を表示中", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                    Text("少しお待ちください", style = MaterialTheme.typography.labelSmall, color = Color.Gray)
                }
            }
        }
    }
}

private fun formatTime(ms: Int): String {
    val safeMs = ms.coerceAtLeast(0)
    val s = safeMs / 1000
    return "${s / 60}:${(s % 60).toString().padStart(2, '0')}"
}

class MainActivity : ComponentActivity() {
    private lateinit var midiPlayer: MidiPlayer
    private lateinit var bridge: AndroidAppBridge
    private val webViewHolder = WebViewHolder()

    private var lastScoreBytes: ByteArray? = null
    private var lastScoreExt: String? = null
    private var lastMidiBytes: ByteArray? = null
    private var lastMidiExt: String? = null

    // True only while the staged score/midi is a fresh device import that has not yet
    // been persisted. Recalled saved songs (loadSavedSong) and already-saved imports
    // keep this false, so "Open" never re-saves an existing song — that re-save was
    // creating duplicate copies of the previously-played song.
    private var hasUnsavedImport = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        midiPlayer = MidiPlayer(this, webViewHolder)
        bridge = AndroidAppBridge(midiPlayer)
        if (RUN_FLUIDSYNTH_SMOKE_TEST) FluidSynthSmokeTest.runOnce(this)

        enableEdgeToEdge()
        setContent {
            MIDI変換Theme {
                var currentScreen by remember { mutableStateOf(AppScreen.Menu) }
                var shouldInitWebView by remember { mutableStateOf(false) }
                LaunchedEffect(Unit) {
                    delay(700)
                    shouldInitWebView = true
                    PerfTrace.log("webview delayed init released")
                }
                LaunchedEffect(currentScreen) {
                    PerfTrace.log("screen changed", "screen=$currentScreen")
                    if (currentScreen == AppScreen.Player) shouldInitWebView = true
                }
                val scoreLauncher = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
                    uri?.let { handleFile(it, isMidi = false) }
                }
                val midiLauncher = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
                    uri?.let { handleFile(it, isMidi = true) }
                }

                BackHandler(enabled = currentScreen != AppScreen.Menu) {
                    if (currentScreen == AppScreen.SavedSongs) {
                        currentScreen = AppScreen.Menu
                    } else {
                        currentScreen = AppScreen.Menu; midiPlayer.stop()
                    }
                }

                Box(modifier = Modifier.fillMaxSize()) {
                    if (shouldInitWebView) {
                        MidiWebView(
                            bridge = bridge,
                            webViewHolder = webViewHolder,
                            modifier = if (currentScreen == AppScreen.Player) Modifier.fillMaxSize() else Modifier.size(1.dp).alpha(0f)
                        )
                    }

                    when (currentScreen) {
                        AppScreen.Menu -> {
                            Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                                MenuScreen(
                                    player = midiPlayer,
                                    onPickScore = { scoreLauncher.launch("*/*") },
                                    onPickMidi = { midiLauncher.launch("*/*") },
                                    onOpen = {
                                        performSaveAndOpen { currentScreen = AppScreen.Player }
                                    },
                                    onOpenSaved = { currentScreen = AppScreen.SavedSongs }
                                )
                            }
                        }
                        AppScreen.SavedSongs -> {
                            Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                                SavedSongsScreen(
                                    context = this@MainActivity,
                                    onBack = { currentScreen = AppScreen.Menu },
                                    onSelectSong = { song ->
                                        loadSavedSong(song)
                                        currentScreen = AppScreen.Player
                                    }
                                )
                            }
                        }
                        AppScreen.Player -> {
                            Box(
                                modifier = Modifier.fillMaxSize(),
                                contentAlignment = Alignment.BottomCenter
                            ) {
                                ScoreLoadingOverlay(player = midiPlayer)
                                MidiControlBar(player = midiPlayer, onBackToMenu = { 
                                    currentScreen = AppScreen.Menu; midiPlayer.stop()
                                })
                            }
                        }
                    }
                }
            }
        }
    }

    private fun performSaveAndOpen(onNavigate: () -> Unit) {
        val started = SystemClock.elapsedRealtime()
        PerfTrace.log("open player requested")
        val score = lastScoreBytes; val midi = lastMidiBytes
        val scoreExt = lastScoreExt; val midiExt = lastMidiExt
        
        val midiName = midiPlayer.midiFileName ?: "Unknown"
        val title = midiName.substringBeforeLast('.')
        if (DEBUG_LOGS) Log.d("Main", "[encoding] midiFileName=$midiName")
        if (DEBUG_LOGS) Log.d("Main", "[encoding] titleFromMidi=$title")

        if (hasUnsavedImport && score != null && midi != null && scoreExt != null && midiExt != null) {
            // Consume the flag now so a second "Open" of the same staged song (or a
            // recalled song still sitting in lastScoreBytes/lastMidiBytes) does not
            // create another duplicate copy.
            hasUnsavedImport = false
            lifecycleScope.launch(Dispatchers.IO) {
                val saveStarted = SystemClock.elapsedRealtime()
                SongManager.saveSong(this@MainActivity, title, score, scoreExt, midi, midiExt)
                PerfTrace.log("song saved before open", "saveMs=${SystemClock.elapsedRealtime() - saveStarted}")
                withContext(Dispatchers.Main) {
                    PerfTrace.log("navigate player", "fromOpenMs=${SystemClock.elapsedRealtime() - started}")
                    onNavigate()
                }
            }
        } else {
            PerfTrace.log("navigate player", "fromOpenMs=${SystemClock.elapsedRealtime() - started}")
            onNavigate()
        }
    }

    private fun loadSavedSong(song: SongMetadata) {
        val started = SystemClock.elapsedRealtime()
        PerfTrace.log("load saved song start", "title=${song.title}")
        // A recalled song is already persisted — never let a later "Open" re-save it.
        hasUnsavedImport = false
        val songFolder = File(SongManager.getSongsRoot(this), song.songId)
        val scoreFile = File(songFolder, song.scoreFileName)
        val midiFile = File(songFolder, song.midiFileName)
        val cachedScoreXmlFile = SongManager.getCachedScoreXmlFile(songFolder)
        val cachedMeasureFile = SongManager.getCachedMeasureBoundariesFile(songFolder)

        if (scoreFile.exists() && midiFile.exists()) {
            val readStarted = SystemClock.elapsedRealtime()
            val scoreBytes = scoreFile.readBytes()
            val midiBytes = midiFile.readBytes()
            PerfTrace.log("load saved bytes read", "score=${scoreBytes.size} midi=${midiBytes.size} readMs=${SystemClock.elapsedRealtime() - readStarted}")
            
            midiPlayer.beginScoreRendering()
            midiPlayer.setMeasureBoundaryCacheFile(cachedMeasureFile)
            midiPlayer.scoreFileName = song.title 
            midiPlayer.midiFileName = song.midiFileName
            
            val scoreBase64 = Base64.encodeToString(scoreBytes, Base64.NO_WRAP)
            val midiBase64 = Base64.encodeToString(midiBytes, Base64.NO_WRAP)
            PerfTrace.log("load saved base64 ready", "totalMs=${SystemClock.elapsedRealtime() - started}")

            midiPlayer.loadMidi(midiBase64)
            if (cachedMeasureFile.exists() && cachedMeasureFile.length() > 0L) {
                runCatching { cachedMeasureFile.readText(Charsets.UTF_8) }.getOrNull()?.let { cachedJson ->
                    PerfTrace.log("apply cached measure boundaries", "chars=${cachedJson.length}")
                    bridge.setMeasureBoundaries(cachedJson)
                }
            }
            PerfTrace.log("send saved midi to js", "base64Chars=${midiBase64.length}")
            midiPlayer.sendToJs("window.handleMidiFromNative && window.handleMidiFromNative('$midiBase64')")

            val ext = song.scoreFileName.substringAfterLast('.')
            val cachedXml = if (cachedScoreXmlFile.exists() && cachedScoreXmlFile.length() > 0L) {
                runCatching { cachedScoreXmlFile.readText(Charsets.UTF_8) }.getOrNull()
            } else {
                null
            }
            if (!cachedXml.isNullOrBlank()) {
                val cachedBase64 = Base64.encodeToString(cachedXml.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
                PerfTrace.log("send cached score xml to js", "base64Chars=${cachedBase64.length}")
                midiPlayer.sendToJs("window.onMusicXmlReceived && window.onMusicXmlReceived('$cachedBase64')")
            } else if (ext == "mxl") {
                bridge.processMxlAsync(scoreBase64)
                lifecycleScope.launch(Dispatchers.IO) {
                    SongManager.extractMusicXmlFromMxl(scoreBytes)?.let { xml ->
                        SongManager.getCachedScoreXmlFile(songFolder).writeText(xml, Charsets.UTF_8)
                    }
                }
            } else {
                PerfTrace.log("send saved score xml to js", "base64Chars=${scoreBase64.length}")
                midiPlayer.sendToJs("window.onMusicXmlReceived && window.onMusicXmlReceived('$scoreBase64')")
                runCatching { cachedScoreXmlFile.writeBytes(scoreBytes) }
            }
            
            lastScoreBytes = scoreBytes; lastScoreExt = ext
            lastMidiBytes = midiBytes; lastMidiExt = song.midiFileName.substringAfterLast('.')
        }
    }

    private fun handleFile(uri: Uri, isMidi: Boolean) {
        lifecycleScope.launch {
            try {
                val started = SystemClock.elapsedRealtime()
                val name = getFileName(uri)
                PerfTrace.log("file pick start", "name=$name type=${if (isMidi) "midi" else "score"}")
                val readStarted = SystemClock.elapsedRealtime()
                val bytes = withContext(Dispatchers.IO) {
                    contentResolver.openInputStream(uri)?.use { it.readBytes() }
                } ?: return@launch
                PerfTrace.log("file bytes read", "name=$name bytes=${bytes.size} readMs=${SystemClock.elapsedRealtime() - readStarted}")
                val encodeStarted = SystemClock.elapsedRealtime()
                val base64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
                PerfTrace.log("file base64 ready", "name=$name chars=${base64.length} encodeMs=${SystemClock.elapsedRealtime() - encodeStarted} totalMs=${SystemClock.elapsedRealtime() - started}")
                if (isMidi) {
                    lastMidiBytes = bytes
                    lastMidiExt = name.substringAfterLast('.', "mid")
                    hasUnsavedImport = true
                    midiPlayer.clearRuntimeCaches()
                    midiPlayer.midiFileName = name; midiPlayer.loadMidi(base64)
                    PerfTrace.log("send picked midi to js", "base64Chars=${base64.length}")
                    midiPlayer.sendToJs("window.handleMidiFromNative && window.handleMidiFromNative('$base64')")
                } else {
                    lastScoreBytes = bytes
                    lastScoreExt = name.substringAfterLast('.', "mxl")
                    hasUnsavedImport = true
                    midiPlayer.clearRuntimeCaches()
                    midiPlayer.scoreFileName = name; midiPlayer.beginScoreRendering()
                    val ext = name.substringAfterLast('.', "").lowercase()
                    if (ext == "mxl") bridge.processMxlAsync(base64)
                    else {
                        PerfTrace.log("send picked score to js", "base64Chars=${base64.length}")
                        midiPlayer.sendToJs("window.onMusicXmlReceived && window.onMusicXmlReceived('$base64')")
                    }
                }
            } catch (e: Exception) {
                Log.e("Main", "File handling error", e)
                Toast.makeText(this@MainActivity, "読み込み失敗", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun getFileName(uri: Uri): String {
        var name = "unknown"
        contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx != -1) name = cursor.getString(idx)
            }
        }
        return name
    }

    override fun onDestroy() { super.onDestroy(); midiPlayer.release() }
}
