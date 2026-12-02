/* SPDX-License-Identifier: GPL-3.0-or-later */
package com.dd3boh.outertune.ui.omo

import android.content.Context
import android.content.res.Configuration
import android.media.AudioFormat
import android.media.AudioManager
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.io.File
import java.io.OutputStream
import java.io.RandomAccessFile
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.ceil
import kotlin.math.roundToInt

private object LocalMix {
    const val RATE = 44100
    const val LIMIT = 600L
    data class Pcm(val file: File, val rate: Int, val channels: Int) {
        val frames get() = file.length() / (channels * 2)
    }
    suspend fun decode(context: Context, uri: Uri, target: File): Pcm {
        val ex = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            ex.setDataSource(context, uri, null)
            val index = (0 until ex.trackCount).firstOrNull {
                ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: error("No audio track")
            ex.selectTrack(index)
            val format = ex.getTrackFormat(index)
            if (format.containsKey(MediaFormat.KEY_DURATION))
                require(format.getLong(MediaFormat.KEY_DURATION) <= LIMIT * 1_000_000L) { "Maximum 10 minutes per track" }
            format.setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
            val d = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME) ?: error("No MIME"))
            codec = d
            d.configure(format, null, null, 0)
            d.start()
            var rate = 0
            var channels = 0
            var written = 0L
            var inputEnded = false
            var outputEnded = false
            var idle = 0
            val info = MediaCodec.BufferInfo()
            val bytes = ByteArray(16384)
            target.outputStream().buffered().use { out ->
                while (!outputEnded) {
                    currentCoroutineContext().ensureActive()
                    var progressed = false
                    if (!inputEnded) {
                        val input = d.dequeueInputBuffer(10000)
                        if (input >= 0) {
                            val buf = d.getInputBuffer(input) ?: error("No input buffer")
                            buf.clear()
                            val size = ex.readSampleData(buf, 0)
                            if (size < 0) {
                                d.queueInputBuffer(input, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputEnded = true
                            } else {
                                d.queueInputBuffer(input, 0, size, ex.sampleTime, 0)
                                ex.advance()
                            }
                            progressed = true
                        }
                    }
                    val output = d.dequeueOutputBuffer(info, 10000)
                    if (output == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        val f = d.outputFormat
                        val r = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        val c = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        val enc = if (f.containsKey(MediaFormat.KEY_PCM_ENCODING)) f.getInteger(MediaFormat.KEY_PCM_ENCODING) else AudioFormat.ENCODING_PCM_16BIT
                        require(r in 8000..96000 && c in 1..2 && enc == AudioFormat.ENCODING_PCM_16BIT) { "Unsupported audio format (mono/stereo PCM16 required)" }
                        require(written == 0L || (r == rate && c == channels)) { "Audio format changed" }
                        rate = r; channels = c; progressed = true
                    } else if (output >= 0) {
                        try {
                            if (info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                                check(rate > 0 && channels > 0)
                                require(info.size % (channels * 2) == 0)
                                written += info.size
                                require(written <= LIMIT * rate * channels * 2) { "Maximum 10 minutes per track" }
                                val buf = d.getOutputBuffer(output) ?: error("No output buffer")
                                buf.position(info.offset)
                                buf.limit(info.offset + info.size)
                                while (buf.hasRemaining()) {
                                    val n = minOf(bytes.size, buf.remaining())
                                    buf.get(bytes, 0, n); out.write(bytes, 0, n)
                                }
                            }
                            outputEnded = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        } finally { d.releaseOutputBuffer(output, false) }
                        progressed = true
                    }
                    idle = if (progressed) 0 else idle + 1
                    check(idle < 500) { "Decoder stalled" }
                }
            }
            require(rate > 0 && channels > 0 && written > 0) { "Empty track" }
            return Pcm(target, rate, channels)
        } finally {
            try { codec?.release() } finally { ex.release() }
        }
    }

    class Reader(private val pcm: Pcm) : java.io.Closeable {
        private val file = RandomAccessFile(pcm.file, "r")
        private val cache = ByteArray(16384)
        private var start = -1L
        private var count = 0
        private val frames = pcm.frames
        private fun sample(frame: Long, ch: Int): Double {
            if (frame !in 0 until frames) return 0.0
            val p = (frame * pcm.channels + minOf(ch, pcm.channels - 1)) * 2
            if (p < start || p + 1 >= start + count) {
                start = p / cache.size * cache.size
                file.seek(start)
                count = minOf(cache.size.toLong(), file.length() - start).toInt()
                file.readFully(cache, 0, count)
            }
            val i = (p - start).toInt()
            return ((cache[i].toInt() and 255) or (cache[i+1].toInt() shl 8)).toShort().toDouble()
        }
        fun at(frame: Double, ch: Int): Double {
            if (frame < 0 || frame >= frames) return 0.0
            val i = frame.toLong()
            val f = frame - i
            return sample(i, ch) * (1 - f) + sample(i+1, ch) * f
        }
        override fun close() = file.close()
    }

    private fun OutputStream.le(n: Long, bytes: Int) {
        repeat(bytes) { write((n ushr (8*it)).toInt() and 255) }
    }
    /** Both workflows stream decoded PCM from temporary files and clean up on cancellation. */
    suspend fun render(ctx: Context, a: Uri, b: Uri, dest: File,
                       ga: Float, gb: Float, delay: Float, speed: Float,
                       stage: (String) -> Unit) {
        require(ga in 0f..1f && gb in 0f..1f && delay in -10f..10f && speed in 0.75f..1.25f)
        process(ctx, a, b, dest, stage) { pa, pb ->
            stage("3/3")
            renderPcm(pa, pb, dest, ga.toDouble(), gb.toDouble(), delay.toDouble(), speed.toDouble())
        }
    }

    /** Detect beats, align beat phase and conservative levels, then render the result. */
    suspend fun renderAuto(ctx: Context, a: Uri, b: Uri, dest: File,
                           stage: (String) -> Unit): OmoMixDsp.AutoSettings {
        return process(ctx, a, b, dest, stage) { pa, pb ->
            stage("Analyzing beats")
            currentCoroutineContext().ensureActive()
            val cancellationContext = currentCoroutineContext()
            val gridA = OmoMixDsp.estimateBeats(pa.file, pa.rate, pa.channels) { cancellationContext.ensureActive() }
                ?: error("No reliable beat grid in track A. Use manual mixing.")
            currentCoroutineContext().ensureActive()
            val gridB = OmoMixDsp.estimateBeats(pb.file, pb.rate, pb.channels) { cancellationContext.ensureActive() }
                ?: error("No reliable beat grid in track B. Use manual mixing.")
            val settings = OmoMixDsp.autoSettings(gridA, gridB)
                ?: error("Tempos are outside the safe ±25% range. Use manual mixing.")
            stage("Mixing beats: ${gridA.bpm.roundToInt()} + ${gridB.bpm.roundToInt()} BPM")
            renderPcm(pa, pb, dest, settings.volumeA, settings.volumeB,
                      settings.offsetSecondsB, settings.speedB)
            settings
        }
    }

    private suspend fun <T> process(ctx: Context, a: Uri, b: Uri, dest: File,
                                    stage: (String) -> Unit,
                                    mix: suspend (Pcm, Pcm) -> T): T {
        require(ctx.cacheDir.usableSpace > 512L * 1024 * 1024) {
            "At least 512 MB of free space required for decoded audio"
        }
        val tmp = mutableListOf<File>()
        var success = false
        try {
            stage("1/3")
            val pa = decode(ctx, a, File.createTempFile("omo-a-", ".pcm", ctx.cacheDir).also { tmp.add(it) })
            stage("2/3")
            val pb = decode(ctx, b, File.createTempFile("omo-b-", ".pcm", ctx.cacheDir).also { tmp.add(it) })
            currentCoroutineContext().ensureActive()
            val result = mix(pa, pb)
            success = true
            return result
        } finally {
            tmp.forEach { it.delete() }
            if (!success) dest.delete()
        }
    }

    /**
     * PCM16 stereo WAV export: strict 44-byte header, source-edge fades and
     * independent conservative peak-safe gains. Reads are buffered, no full-track arrays.
     */
    private suspend fun renderPcm(pa: Pcm, pb: Pcm, dest: File,
                                  gainA: Double, gainB: Double,
                                  delaySeconds: Double, speedB: Double) {
        val shift = delaySeconds * RATE
        val frames = ceil(maxOf(
            pa.frames.toDouble() * RATE / pa.rate,
            shift + pb.frames.toDouble() * RATE / pb.rate / speedB
        )).toLong()
        require(frames in 1..(LIMIT * RATE * 2)) { "Mix duration is outside limit" }
        Reader(pa).use { ra ->
            Reader(pb).use { rb ->
                dest.outputStream().buffered(65536).use { out ->
                    out.write(OmoMixDsp.waveHeader(frames, RATE, 2))
                    for (i in 0 until frames) {
                        if (i % 4096L == 0L) currentCoroutineContext().ensureActive()
                        val x = i.toDouble() * pa.rate / RATE
                        val y = (i - shift) * pb.rate / RATE * speedB
                        val fadeA = OmoMixDsp.fade(x, pa.frames, pa.rate)
                        val fadeB = OmoMixDsp.fade(y, pb.frames, pb.rate)
                        for (ch in 0..1) {
                            val v = OmoMixDsp.safeSample(
                                ra.at(x, ch) * fadeA,
                                rb.at(y, ch) * fadeB,
                                gainA, gainB
                            )
                            out.le(v.toLong(), 2)
                        }
                    }
                }
            }
        }
    }

}

class OmoMixActivity : ComponentActivity() {
    private var player: MediaPlayer? = null
    private var playing by mutableStateOf(false)
    private var playbackError by mutableStateOf<String?>(null)
    private val audio by lazy { getSystemService(Context.AUDIO_SERVICE) as AudioManager }
    private val focus = AudioManager.OnAudioFocusChangeListener { if (it < 0) stopPreview() }
    private fun tr(en: String, ru: String) = if (Locale.getDefault().language == "ru") ru else en
    @Suppress("DEPRECATION")
    private fun stopPreview() {
        val p = player
        player = null
        playing = false
        p?.release()
        if (p != null) audio.abandonAudioFocus(focus)
    }
    @Suppress("DEPRECATION")
    private fun play(file: File) {
        stopPreview(); playbackError = null
        if (audio.requestAudioFocus(focus, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            playbackError = tr("Audio focus unavailable", "Звук занят")
            return
        }
        try {
            val p = MediaPlayer()
            player = p
            p.setDataSource(file.absolutePath)
            p.setOnPreparedListener { if (player === it) it.start() }
            p.setOnCompletionListener { if (player === it) stopPreview() }
            p.setOnErrorListener { failed, _, _ ->
                if (player === failed) { stopPreview(); playbackError = tr("Playback failed", "Ошибка воспроизведения") }
                true
            }
            playing = true
            p.prepareAsync()
        } catch (e: Exception) {
            stopPreview(); audio.abandonAudioFocus(focus)
            playbackError = e.localizedMessage ?: "Playback failed"
        }
    }
    override fun onStop() { stopPreview(); super.onStop() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val dark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
            val scheme = if (Build.VERSION.SDK_INT >= 31) {
                if (dark) dynamicDarkColorScheme(this) else dynamicLightColorScheme(this)
            } else if (dark) darkColorScheme() else lightColorScheme()
            MaterialTheme(colorScheme = scheme) { Studio() }
        }
    }
    private fun name(uri: Uri): String = try {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        } ?: tr("Audio file","Аудиофайл")
    } catch (_: Exception) { tr("Audio file","Аудиофайл") }

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun Studio() {
        var a by rememberSaveable { mutableStateOf<Uri?>(null) }
        var b by rememberSaveable { mutableStateOf<Uri?>(null) }
        var nameA by rememberSaveable { mutableStateOf("") }
        var nameB by rememberSaveable { mutableStateOf("") }
        var ga by rememberSaveable { mutableFloatStateOf(0.8f) }
        var gb by rememberSaveable { mutableFloatStateOf(0.8f) }
        var delay by rememberSaveable { mutableFloatStateOf(0f) }
        var speed by rememberSaveable { mutableFloatStateOf(1f) }
        var ready by remember { mutableStateOf(false) }
        var busy by remember { mutableStateOf(false) }
        var stage by remember { mutableStateOf("") }
        var message by remember { mutableStateOf<String?>(null) }
        val scope = rememberCoroutineScope()
        val out = remember { File(cacheDir, "omo-mix-" + UUID.randomUUID() + ".wav") }
        var job by remember { mutableStateOf<Job?>(null) }
        fun reset() { stopPreview(); ready = false; message = null; playbackError = null; out.delete() }
        DisposableEffect(Unit) { onDispose { job?.cancel(); stopPreview(); out.delete() } }
        val pickA = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                try { contentResolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: SecurityException) { }
                reset(); a = uri; nameA = name(uri)
            }
        }
        val pickB = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                try { contentResolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: SecurityException) { }
                reset(); b = uri; nameB = name(uri)
            }
        }
        val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("audio/wav")) { uri ->
            if (uri != null && ready) {
                busy = true; stage = tr("Saving","Сохранение")
                job = scope.launch {
                    try {
                        withContext(Dispatchers.IO) {
                            val output = contentResolver.openOutputStream(uri, "wt") ?: error("Cannot open destination")
                            output.use { dest -> out.inputStream().use { source -> source.copyTo(dest) } }
                        }
                        message = tr("Mix saved","Микс сохранён")
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) { message = e.localizedMessage ?: "Export failed" }
                    finally { busy = false }
                }
            }
        }
        Scaffold(topBar = { TopAppBar(title = { Text("Omo Mix") }, navigationIcon = {
            TextButton(onClick = { finish() }) { Text(tr("Back","Назад")) }
        }) }) { padding ->
            Column(Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Text(tr("Local mashup studio","Локальная студия миксов"), style = MaterialTheme.typography.headlineSmall)
                Text(tr("Choose two local audio files, or a vocal and an instrumental stem. No AI or internet required.",
                    "Выбери два локальных аудиофайла или вокал и инструментал. Без ИИ и интернета."))
                ElevatedCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(tr("Track A","Трек A"), style = MaterialTheme.typography.titleLarge)
                        Text(nameA.ifBlank { tr("No file selected","Файл не выбран") })
                        FilledTonalButton(onClick = { pickA.launch(arrayOf("audio/*")) }, enabled = !busy) { Text(tr("Choose audio","Выбрать аудио")) }
                        Text(tr("Volume","Громкость") + ": " + (ga*100).toInt() + "%")
                        Slider(ga, { reset(); ga = it }, enabled = !busy)
                    }
                }
                ElevatedCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(tr("Track B","Трек B"), style = MaterialTheme.typography.titleLarge)
                        Text(nameB.ifBlank { tr("No file selected","Файл не выбран") })
                        FilledTonalButton(onClick = { pickB.launch(arrayOf("audio/*")) }, enabled = !busy) { Text(tr("Choose audio","Выбрать аудио")) }
                        Text(tr("Volume","Громкость") + ": " + (gb*100).toInt() + "%")
                        Slider(gb, { reset(); gb = it }, enabled = !busy)
                        Text(tr("Offset (seconds)","Смещение (сек.)") + ": " + String.format(Locale.US, "%+.1f", delay))
                        Slider(delay, { reset(); delay = it }, valueRange = -10f..10f, enabled = !busy)
                        Text(tr("Speed (changes pitch too)","Скорость (меняет высоту тона)") + ": " + String.format(Locale.US, "%.2fx", speed))
                        Slider(speed, { reset(); speed = it }, valueRange = 0.75f..1.25f, enabled = !busy)
                    }
                }
                Text(tr("Stereo WAV · 44.1 kHz · max 10 min per track. No stem separation yet; Auto Mix aligns detected beats and adjusts pitch with speed.",
                    "Стерео WAV · 44,1 кГц · до 10 минут на трек. Отделения вокала пока нет; автомикс синхронизирует биты, изменяя высоту вместе со скоростью."),
                    style = MaterialTheme.typography.bodySmall)
                Button(enabled = a != null && b != null && !busy, modifier = Modifier.fillMaxWidth(), onClick = {
                    val first = a ?: return@Button
                    val second = b ?: return@Button
                    reset(); busy = true; stage = "1/3"
                    val settings = listOf(ga,gb,delay,speed)
                    job = scope.launch {
                        try {
                            withContext(Dispatchers.IO) {
                                LocalMix.render(this@OmoMixActivity, first, second, out, settings[0], settings[1], settings[2], settings[3]) { stage = it }
                            }
                            ready = true; message = tr("Mix ready","Микс готов")
                        } catch (e: CancellationException) { out.delete(); throw e }
                        catch (e: Exception) { out.delete(); message = e.localizedMessage ?: "Mix failed" }
                        finally { busy = false }
                    }
                }) { Text(tr("Create mix","Создать микс")) }
                FilledTonalButton(
                    enabled = a != null && b != null && !busy,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        val first = a ?: return@FilledTonalButton
                        val second = b ?: return@FilledTonalButton
                        reset(); busy = true; stage = tr("Analyzing beats", "Анализ ритма")
                        job = scope.launch {
                            try {
                                val auto = withContext(Dispatchers.IO) {
                                    LocalMix.renderAuto(this@OmoMixActivity, first, second, out) { stage = it }
                                }
                                ga = auto.volumeA.toFloat()
                                gb = auto.volumeB.toFloat()
                                delay = auto.offsetSecondsB.toFloat()
                                speed = auto.speedB.toFloat()
                                ready = true
                                message = tr("Auto Mix ready — adjust and listen", "Автомикс готов — можно подправить и прослушать")
                            } catch (e: CancellationException) {
                                out.delete()
                                throw e
                            } catch (e: Exception) {
                                out.delete()
                                message = e.localizedMessage ?: tr("Beat detection failed", "Не удалось определить ритм")
                            } finally {
                                busy = false
                            }
                        }
                    }
                ) { Text(tr("Auto Mix · beat sync", "Автомикс · синхронизация ритма")) }
                if (busy) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    Text(tr("Processing: ","Обработка: ") + stage)
                    TextButton(onClick = { job?.cancel() }) {
                        Text(tr("Cancel processing", "Отменить обработку"))
                    }
                }
                if (ready) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton(enabled = !busy, onClick = { if (playing) stopPreview() else play(out) }) {
                        Text(if (playing) tr("Stop","Стоп") else tr("Preview","Прослушать"))
                    }
                    Button(enabled = !busy, onClick = { stopPreview(); save.launch("Omo Mix.wav") }) { Text(tr("Export WAV","Сохранить WAV")) }
                }
                (playbackError ?: message)?.let { Text(it) }
            }
        }
    }
}
