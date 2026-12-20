package com.example.multirec

import android.app.Activity
import android.content.Context
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream

/**
 * Direct USB capture for class-compliant UAC2 interfaces such as the MOTU M6.
 * It takes the interface away from Android's audio system and reads the
 * isochronous endpoint itself, so every channel arrives separately.
 */
class UsbCapture(private val activity: Activity) : Capture {

    private var conn: UsbDeviceConnection? = null
    private val claimed = ArrayList<UsbInterface>()
    private var worker: Thread? = null
    @Volatile private var running = false
    @Volatile private var failure = ""
    private var channels = 0
    private var info = ""
    @Volatile private var diag = ""
    private val lastFrame = ByteArray(24)

    override fun channelCount() = channels
    override fun describe() = info
    override fun liveInfo(): String {
        if (!running && failure.isEmpty()) return ""
        return "Direct USB: " + UsbNative.stats() +
            (if (diag.isEmpty()) "" else "\n" + diag) +
            (if (failure.isEmpty()) "" else "\n" + failure)
    }

    private fun rawFile(i: Int) = File(activity.cacheDir, "ch${i + 1}.raw")

    private fun sameSlot(b: ByteArray, a: Int, c: Int, n: Int): Boolean {
        for (k in 0 until n) if (b[a + k] != b[c + k]) return false
        return true
    }

    private fun buildDiag(chCount: Int, sub: Int, act: Long, eq01: Long, eq02: Long): String {
        val sb = StringBuilder()
        if (act == 0L) {
            sb.append("ch1: no loud signal yet")
        } else {
            sb.append("ch1=ch2 identical: ${100 * eq01 / act}%   ch1=ch3: ${100 * eq02 / act}%")
        }
        sb.append("\nraw frame (bytes as received):\n")
        for (k in 0 until minOf(chCount, 6)) {
            for (b in 0 until sub) sb.append(String.format("%02x", lastFrame[k * sub + b]))
            sb.append(' ')
        }
        return sb.toString()
    }

    private fun fail(c: UsbDeviceConnection, msg: String): String {
        for (ui in claimed) {
            try {
                c.releaseInterface(ui)
            } catch (e: Exception) {
                // ignore
            }
        }
        claimed.clear()
        c.close()
        conn = null
        return msg
    }

    override fun start(selected: BooleanArray, onPeaks: (IntArray) -> Unit): String? {
        if (!UsbNative.loaded) return "The native USB library did not load in this build."
        val um = activity.getSystemService(Context.USB_SERVICE) as UsbManager
        val device = UsbInspector.findAudioDevice(um)
            ?: return "No USB audio interface found. Plug in the M6 first."
        if (!um.hasPermission(device)) {
            UsbInspector.requestPermission(activity, um, device) { }
            return "Allow USB access in the popup, then tap again."
        }
        val c = um.openDevice(device) ?: return "Could not open the USB device."
        val raw = c.rawDescriptors
        if (raw == null) {
            c.close()
            return "No USB descriptors returned."
        }
        val an = UsbInspector.analyze(raw)
        val cap = an.alts
            .filter { it.epAddr >= 0 && (it.epAddr and 0x80) != 0 }
            .maxByOrNull { it.channels }
        if (cap == null) {
            c.close()
            return "No capture mode found on this USB device."
        }
        if (cap.proto != 0x20 || an.clockId < 0 || an.controlIf < 0) {
            c.close()
            return "Unsupported USB audio layout (needs USB Audio Class 2)."
        }
        if (cap.subslot < 2 || cap.subslot > 4 || cap.channels < 1) {
            c.close()
            return "Unsupported sample format (${cap.subslot} bytes, ${cap.channels} channels)."
        }

        var ctl: UsbInterface? = null
        var str: UsbInterface? = null
        for (i in 0 until device.interfaceCount) {
            val ui = device.getInterface(i)
            if (ui.id == an.controlIf && ctl == null) ctl = ui
            if (ui.id == cap.ifNum && ui.alternateSetting == cap.alt) str = ui
        }
        if (ctl == null || str == null) {
            c.close()
            return "Could not find the audio interfaces."
        }

        conn = c
        claimed.clear()
        if (!c.claimInterface(ctl, true)) return fail(c, "Could not claim the control interface.")
        claimed.add(ctl)
        if (!c.claimInterface(str, true)) return fail(c, "Could not claim the capture interface.")
        claimed.add(str)

        // Set the sample rate on the clock source (UAC2 SET_CUR, 48000 Hz).
        val rate = 48000
        val idx = (an.clockId shl 8) or an.controlIf
        val data = byteArrayOf(
            (rate and 0xFF).toByte(), ((rate shr 8) and 0xFF).toByte(),
            ((rate shr 16) and 0xFF).toByte(), ((rate shr 24) and 0xFF).toByte()
        )
        val setRes = c.controlTransfer(0x21, 0x01, 0x0100, idx, data, 4, 500)
        val back = ByteArray(4)
        val getRes = c.controlTransfer(0xA1, 0x01, 0x0100, idx, back, 4, 500)
        val actual = if (getRes == 4) {
            (back[0].toInt() and 0xFF) or ((back[1].toInt() and 0xFF) shl 8) or
                ((back[2].toInt() and 0xFF) shl 16) or ((back[3].toInt() and 0xFF) shl 24)
        } else {
            -1
        }
        if (setRes < 0) return fail(c, "Could not set the sample rate (error $setRes).")
        if (actual > 0 && actual != rate) return fail(c, "Interface runs at $actual Hz, not $rate Hz.")

        if (!c.setInterface(str)) return fail(c, "Could not switch the interface to capture mode.")

        val rc = UsbNative.start(c.fileDescriptor, cap.epAddr, cap.epMax, 64, 16)
        if (rc != 0) return fail(c, "Could not start USB streaming (error $rc).")

        channels = cap.channels
        info = "${device.productName ?: "USB"}: ${cap.channels} ch, ${cap.bits}-bit, ${rate / 1000} kHz (direct)"
        failure = ""

        for (i in 0 until MultiRecorder.CHANNELS) rawFile(i).delete()
        val outs = Array(MultiRecorder.CHANNELS) { i ->
            if (selected[i] && i < cap.channels) {
                BufferedOutputStream(FileOutputStream(rawFile(i)), 65536)
            } else {
                null
            }
        }

        running = true
        val main = Handler(Looper.getMainLooper())
        worker = Thread {
            val chans = minOf(cap.channels, MultiRecorder.CHANNELS)
            val sub = cap.subslot
            val fb = cap.channels * sub
            val buf = ByteArray(fb * 1024)
            val maxFrames = buf.size / fb + 1
            val chBytes = Array(MultiRecorder.CHANNELS) { ByteArray(maxFrames * 2) }
            val peaks = IntArray(MultiRecorder.CHANNELS)
            var have = 0
            var act0 = 0L
            var eq01 = 0L
            var eq02 = 0L
            var lastReport = SystemClock.elapsedRealtime()
            while (running) {
                val n = UsbNative.read(buf, have, 100)
                if (n < 0) {
                    failure = "USB stream stopped (the device may have been unplugged)."
                    break
                }
                if (n > 0) {
                    val total = have + n
                    val frames = total / fb
                    for (f in 0 until frames) {
                        val base = f * fb
                        for (ch in 0 until chans) {
                            // The sample sits left-justified in its slot: keep the top 16 bits.
                            val off = base + ch * sub + sub - 2
                            val lo = buf[off].toInt() and 0xFF
                            val hi = buf[off + 1].toInt()
                            chBytes[ch][2 * f] = lo.toByte()
                            chBytes[ch][2 * f + 1] = hi.toByte()
                            val s = (hi shl 8) or lo
                            val a = if (s < 0) -s else s
                            if (a > peaks[ch]) peaks[ch] = a
                        }
                        val s0 = (chBytes[0][2 * f + 1].toInt() shl 8) or (chBytes[0][2 * f].toInt() and 0xFF)
                        if (s0 > 64 || s0 < -64) {
                            act0++
                            if (chans > 1 && sameSlot(buf, base, base + sub, sub)) eq01++
                            if (chans > 2 && sameSlot(buf, base, base + 2 * sub, sub)) eq02++
                        }
                    }
                    if (frames > 0) {
                        System.arraycopy(buf, (frames - 1) * fb, lastFrame, 0, minOf(fb, lastFrame.size))
                    }
                    for (ch in 0 until chans) outs[ch]?.write(chBytes[ch], 0, frames * 2)
                    val rem = total - frames * fb
                    if (rem > 0) System.arraycopy(buf, frames * fb, buf, 0, rem)
                    have = rem
                }
                val now = SystemClock.elapsedRealtime()
                if (now - lastReport >= 100) {
                    val copy = peaks.copyOf()
                    java.util.Arrays.fill(peaks, 0)
                    lastReport = now
                    diag = buildDiag(cap.channels, sub, act0, eq01, eq02)
                    if (act0 > 48000) {
                        act0 = 0
                        eq01 = 0
                        eq02 = 0
                    }
                    main.post { onPeaks(copy) }
                }
            }
            outs.forEach { it?.close() }
        }
        worker!!.start()
        return null
    }

    override fun stop(onDone: () -> Unit) {
        running = false
        val main = Handler(Looper.getMainLooper())
        Thread {
            worker?.join()
            UsbNative.stop()
            val c = conn
            if (c != null) {
                for (ui in claimed) {
                    try {
                        c.releaseInterface(ui)
                    } catch (e: Exception) {
                        // ignore
                    }
                }
                c.close()
            }
            claimed.clear()
            conn = null
            main.post { onDone() }
        }.start()
    }
}
