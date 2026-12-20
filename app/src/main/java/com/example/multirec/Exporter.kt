package com.example.multirec

import android.content.ContentValues
import android.content.Context
import android.provider.MediaStore
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Saves a take to Music/MultiRec/<Song>/Take N/ :
 * one WAV per selected channel plus a mixed-down MP3 (or WAV if MP3 fails).
 */
object Exporter {

    private const val CH = MultiRecorder.CHANNELS
    private const val RATE = MultiRecorder.SAMPLE_RATE

    fun clean(s: String): String =
        s.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim().trimEnd('.').ifEmpty { "Untitled" }

    /** Moves the raw capture files aside so a new take can start right away. */
    fun stash(context: Context, selected: BooleanArray): String {
        val prefix = "job" + System.currentTimeMillis() + "_"
        for (i in 0 until CH) {
            val raw = File(context.cacheDir, "ch${i + 1}.raw")
            if (selected[i] && raw.exists()) raw.renameTo(File(context.cacheDir, "$prefix${i + 1}.raw"))
        }
        return prefix
    }

    /** Runs on a background thread. Returns a short message for the screen. */
    fun export(
        context: Context,
        song: String,
        take: Int,
        names: List<String>,
        selected: BooleanArray,
        prefix: String
    ): String {
        val folder = "${clean(song)}/Take $take"
        val rel = "Music/MultiRec/$folder"

        val files = ArrayList<File>()
        var saved = 0
        for (i in 0 until CH) {
            if (!selected[i]) continue
            val raw = File(context.cacheDir, "$prefix${i + 1}.raw")
            if (!raw.exists() || raw.length() == 0L) continue
            files.add(raw)
            val ok = save(context, "Ch${i + 1} - ${clean(names[i])}.wav", "audio/wav", rel) { out ->
                out.write(wavHeader(raw.length(), RATE, 1, 16))
                raw.inputStream().use { it.copyTo(out) }
            }
            if (ok) saved++
        }
        if (files.isEmpty()) return "Nothing was recorded."

        val base = "${clean(song)} - Take $take - Mix"
        val mixWav = File(context.cacheDir, "${prefix}mix.wav")
        val mixMp3 = File(context.cacheDir, "${prefix}mix.mp3")
        var mixInfo = ""
        try {
            writeMix(files, mixWav)
            val err = encodeMp3(mixWav, mixMp3)
            if (err == null) {
                save(context, "$base.mp3", "audio/mpeg", rel) { out ->
                    mixMp3.inputStream().use { it.copyTo(out) }
                }
                mixInfo = "MP3 mix"
            } else {
                save(context, "$base.wav", "audio/wav", rel) { out ->
                    mixWav.inputStream().use { it.copyTo(out) }
                }
                mixInfo = "WAV mix (MP3 failed: $err)"
            }
        } catch (e: Exception) {
            mixInfo = "no mix (${e.message})"
        }

        files.forEach { it.delete() }
        mixWav.delete()
        mixMp3.delete()
        return "Saved $saved tracks + $mixInfo\nMusic/MultiRec/$folder"
    }

    private fun save(
        context: Context,
        name: String,
        mime: String,
        relPath: String,
        write: (OutputStream) -> Unit
    ): Boolean {
        val values = ContentValues().apply {
            put(MediaStore.Audio.Media.DISPLAY_NAME, name)
            put(MediaStore.Audio.Media.MIME_TYPE, mime)
            put(MediaStore.Audio.Media.RELATIVE_PATH, relPath)
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values) ?: return false
        resolver.openOutputStream(uri)?.use { write(it) }
        return true
    }

    private fun readFully(s: InputStream, buf: ByteArray): Int {
        var total = 0
        while (total < buf.size) {
            val n = s.read(buf, total, buf.size - total)
            if (n < 0) break
            total += n
        }
        return total
    }

    /** Calls block with the per-frame sum of all files, chunk by chunk. */
    private fun forEachSummedChunk(files: List<File>, frames: Int, block: (IntArray, Int) -> Unit) {
        val ins = files.map { openBuffered(it) }
        try {
            val bytes = ByteArray(frames * 2)
            val sums = IntArray(frames)
            while (true) {
                java.util.Arrays.fill(sums, 0)
                var framesRead = -1
                for (s in ins) {
                    val got = readFully(s, bytes)
                    val f = got / 2
                    if (framesRead < 0 || f < framesRead) framesRead = f
                    for (i in 0 until f) {
                        sums[i] += (bytes[2 * i + 1].toInt() shl 8) or (bytes[2 * i].toInt() and 0xFF)
                    }
                }
                if (framesRead <= 0) break
                block(sums, framesRead)
            }
        } finally {
            ins.forEach { it.close() }
        }
    }

    @Suppress("FunctionName")
    private fun openBuffered(f: File): InputStream = f.inputStream().buffered(65536)

    /** Sums the channels, normalises the peak, writes a stereo 16-bit WAV. */
    private fun writeMix(files: List<File>, out: File) {
        val frames = 4096
        var peak = 0
        forEachSummedChunk(files, frames) { sums, n ->
            for (i in 0 until n) {
                val a = abs(sums[i])
                if (a > peak) peak = a
            }
        }
        val gain = if (peak > 0) minOf(8.0, 29000.0 / peak) else 1.0
        val total = files.minOf { it.length() } / 2

        BufferedOutputStream(FileOutputStream(out), 65536).use { os ->
            os.write(wavHeader(total * 4, RATE, 2, 16))
            val bytes = ByteArray(frames * 4)
            var written = 0L
            forEachSummedChunk(files, frames) { sums, n ->
                val n2 = minOf(n.toLong(), total - written).toInt()
                for (i in 0 until n2) {
                    val v = (sums[i] * gain).roundToInt().coerceIn(-32768, 32767)
                    val lo = (v and 0xFF).toByte()
                    val hi = ((v shr 8) and 0xFF).toByte()
                    bytes[4 * i] = lo
                    bytes[4 * i + 1] = hi
                    bytes[4 * i + 2] = lo
                    bytes[4 * i + 3] = hi
                }
                if (n2 > 0) os.write(bytes, 0, n2 * 4)
                written += n2
            }
        }
    }

    /** Uses the jump3r library by reflection so a library problem can never break the build. */
    private fun encodeMp3(wav: File, mp3: File): String? {
        return try {
            val cls = Class.forName("de.sciss.jump3r.Main")
            val inst = cls.getDeclaredConstructor().newInstance()
            val run = cls.methods.firstOrNull {
                it.name == "run" && it.parameterTypes.size == 1 &&
                    it.parameterTypes[0] == Array<String>::class.java
            } ?: return "encoder entry point not found"
            val args = arrayOf("-S", "-q", "7", "-b", "128", wav.absolutePath, mp3.absolutePath)
            run.invoke(inst, args)
            if (mp3.exists() && mp3.length() > 0) null else "encoder produced no file"
        } catch (t: Throwable) {
            t.cause?.toString() ?: t.toString()
        }
    }
}
