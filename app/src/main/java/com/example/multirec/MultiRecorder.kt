package com.example.multirec

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Records all channels of a USB audio interface at once.
 * Each channel is written to its own temporary raw file while recording,
 * then saved as a separate mono WAV in Music/MultiRec when you stop.
 */
class MultiRecorder(private val context: Context) {

    companion object {
        const val SAMPLE_RATE = 48000
        const val CHANNELS = 6
    }

    private var record: AudioRecord? = null
    private var worker: Thread? = null
    @Volatile private var running = false
    private var stamp = ""

    var activeChannels = 0
        private set

    private fun findUsbInput(): AudioDeviceInfo? {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        return am.getDevices(AudioManager.GET_DEVICES_INPUTS).firstOrNull {
            it.type == AudioDeviceInfo.TYPE_USB_DEVICE ||
                it.type == AudioDeviceInfo.TYPE_USB_HEADSET
        }
    }

    /** Returns null on success, or an error message. onPeaks runs on the main thread. */
    @SuppressLint("MissingPermission")
    fun start(onPeaks: (IntArray) -> Unit): String? {
        val device = findUsbInput()
            ?: return "No USB audio interface found. Plug in the M6 first."

        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(SAMPLE_RATE)
            .setChannelIndexMask((1 shl CHANNELS) - 1) // channels 1..6
            .build()

        val bufferBytes = 4096 * CHANNELS * 2 * 4
        val rec = try {
            AudioRecord.Builder()
                .setAudioFormat(format)
                .setBufferSizeInBytes(bufferBytes)
                .build()
        } catch (e: Exception) {
            return "Could not open $CHANNELS input channels: ${e.message}"
        }
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            return "Recorder failed to initialise with $CHANNELS channels."
        }
        rec.setPreferredDevice(device)
        activeChannels = rec.channelCount

        stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val outs = Array(CHANNELS) { i ->
            BufferedOutputStream(FileOutputStream(File(context.cacheDir, "ch${i + 1}.raw")))
        }

        record = rec
        running = true
        rec.startRecording()

        val main = Handler(Looper.getMainLooper())
        worker = Thread {
            val frames = 1024
            val buf = ShortArray(frames * CHANNELS)
            val chBytes = Array(CHANNELS) { ByteArray(frames * 2) }
            val peaks = IntArray(CHANNELS)
            var counter = 0
            while (running) {
                val n = rec.read(buf, 0, buf.size)
                if (n < 0) break
                if (n == 0) continue
                val frameCount = n / CHANNELS
                java.util.Arrays.fill(peaks, 0)
                for (f in 0 until frameCount) {
                    for (c in 0 until CHANNELS) {
                        val s = buf[f * CHANNELS + c].toInt()
                        chBytes[c][f * 2] = (s and 0xFF).toByte()
                        chBytes[c][f * 2 + 1] = ((s shr 8) and 0xFF).toByte()
                        val a = if (s < 0) -s else s
                        if (a > peaks[c]) peaks[c] = a
                    }
                }
                for (c in 0 until CHANNELS) outs[c].write(chBytes[c], 0, frameCount * 2)
                counter++
                if (counter % 5 == 0) {
                    val copy = peaks.copyOf()
                    main.post { onPeaks(copy) }
                }
            }
            outs.forEach { it.close() }
        }
        worker!!.start()
        return null
    }

    /** Stops recording and saves one WAV per channel. onDone runs on the main thread. */
    fun stop(onDone: (String) -> Unit) {
        running = false
        Thread {
            worker?.join()
            record?.let {
                it.stop()
                it.release()
            }
            record = null
            val saved = export()
            Handler(Looper.getMainLooper()).post {
                onDone("Saved $saved WAV files in Music/MultiRec")
            }
        }.start()
    }

    private fun export(): Int {
        var saved = 0
        val resolver = context.contentResolver
        for (i in 0 until CHANNELS) {
            val raw = File(context.cacheDir, "ch${i + 1}.raw")
            if (!raw.exists()) continue
            val values = ContentValues().apply {
                put(MediaStore.Audio.Media.DISPLAY_NAME, "${stamp}_ch${i + 1}.wav")
                put(MediaStore.Audio.Media.MIME_TYPE, "audio/wav")
                put(MediaStore.Audio.Media.RELATIVE_PATH, "Music/MultiRec")
            }
            val uri = resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values)
            if (uri != null) {
                resolver.openOutputStream(uri)?.use { out ->
                    out.write(wavHeader(raw.length(), SAMPLE_RATE, 1, 16))
                    raw.inputStream().use { it.copyTo(out) }
                }
                saved++
            }
            raw.delete()
        }
        return saved
    }
}
