package com.example.multirec

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream

/**
 * Captures all channels of the USB interface at once, but only writes the
 * channels you selected (one raw temp file per channel). With nothing selected
 * it only reports levels, which is how the input test works.
 */
class MultiRecorder(private val context: Context) : Capture {

    companion object {
        const val SAMPLE_RATE = 48000
        const val CHANNELS = 6
    }

    private var record: AudioRecord? = null
    private var worker: Thread? = null
    @Volatile private var running = false

    var activeChannels = 0
        private set

    private fun rawFile(i: Int) = File(context.cacheDir, "ch${i + 1}.raw")

    override fun channelCount() = activeChannels
    override fun describe() = describeUsbInput()
    override fun liveInfo() = ""

    private fun findUsbInput(): AudioDeviceInfo? {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        return am.getDevices(AudioManager.GET_DEVICES_INPUTS).firstOrNull {
            it.type == AudioDeviceInfo.TYPE_USB_DEVICE ||
                it.type == AudioDeviceInfo.TYPE_USB_HEADSET
        }
    }

    /** What Android says about the USB input, for troubleshooting. */
    fun describeUsbInput(): String {
        val d = findUsbInput() ?: return "No USB audio input found"
        val counts = d.channelCounts.joinToString(",")
        val rates = d.sampleRates.joinToString(",")
        return "${d.productName}: Android offers ${counts.ifEmpty { "unknown" }} channels" +
            " at ${rates.ifEmpty { "any rate" }} Hz"
    }

    private fun build(format: AudioFormat, bufferBytes: Int, source: Int): AudioRecord =
        AudioRecord.Builder()
            .setAudioSource(source)
            .setAudioFormat(format)
            .setBufferSizeInBytes(bufferBytes)
            .build()

    /** Returns null on success, or an error message. onPeaks runs on the main thread. */
    @SuppressLint("MissingPermission")
    override fun start(selected: BooleanArray, onPeaks: (IntArray) -> Unit): String? {
        val device = findUsbInput()
            ?: return "No USB audio interface found. Plug in the M6 first."

        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(SAMPLE_RATE)
            .setChannelIndexMask((1 shl CHANNELS) - 1) // channels 1..6
            .build()

        val bufferBytes = 4096 * CHANNELS * 2 * 4
        // UNPROCESSED avoids Android's voice processing; fall back to MIC if refused.
        val rec = try {
            build(format, bufferBytes, MediaRecorder.AudioSource.UNPROCESSED)
        } catch (e: Exception) {
            try {
                build(format, bufferBytes, MediaRecorder.AudioSource.MIC)
            } catch (e2: Exception) {
                return "Could not open $CHANNELS input channels: ${e2.message}"
            }
        }
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            return "Recorder failed to initialise with $CHANNELS channels."
        }
        rec.setPreferredDevice(device)
        activeChannels = rec.channelCount

        for (i in 0 until CHANNELS) rawFile(i).delete()
        val outs = Array(CHANNELS) { i ->
            if (selected[i]) BufferedOutputStream(FileOutputStream(rawFile(i)), 65536) else null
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
                for (c in 0 until CHANNELS) outs[c]?.write(chBytes[c], 0, frameCount * 2)
                counter++
                if (counter % 5 == 0) {
                    val copy = peaks.copyOf()
                    main.post { onPeaks(copy) }
                }
            }
            outs.forEach { it?.close() }
        }
        worker!!.start()
        return null
    }

    /** Stops capturing. onDone runs on the main thread once the raw files are complete. */
    override fun stop(onDone: () -> Unit) {
        running = false
        val main = Handler(Looper.getMainLooper())
        Thread {
            worker?.join()
            try {
                record?.stop()
            } catch (e: IllegalStateException) {
                // already stopped
            }
            record?.release()
            record = null
            main.post { onDone() }
        }.start()
    }
}
