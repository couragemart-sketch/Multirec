package com.example.multirec

import android.app.Activity
import android.app.AlertDialog
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.Typeface
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/** One audio streaming interface setting, read from the raw USB descriptors. */
class UsbAlt(val ifNum: Int, val alt: Int, val proto: Int, val numEndpoints: Int) {
    var channels = 0
    var subslot = 0
    var bits = 0
    var epAddr = -1
    var epAttr = 0
    var epMax = 0
    var epInterval = 0
}

class UsbAnalysis(val alts: List<UsbAlt>, val controlIf: Int, val clockId: Int)

/**
 * Reads the raw USB descriptors of the connected audio interface and prints
 * what it really offers. Also shared helpers for direct USB capture.
 */
object UsbInspector {

    private const val ACTION = "com.example.multirec.USB_PERMISSION"

    private fun u8(b: ByteArray, i: Int) = b[i].toInt() and 0xFF

    fun findAudioDevice(um: UsbManager): UsbDevice? =
        um.deviceList.values.firstOrNull { d ->
            (0 until d.interfaceCount).any { idx ->
                d.getInterface(idx).interfaceClass == UsbConstants.USB_CLASS_AUDIO
            }
        }

    fun requestPermission(activity: Activity, um: UsbManager, device: UsbDevice, onDone: () -> Unit) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                try {
                    activity.unregisterReceiver(this)
                } catch (e: Exception) {
                    // already unregistered
                }
                onDone()
            }
        }
        val filter = IntentFilter(ACTION)
        if (Build.VERSION.SDK_INT >= 33) {
            activity.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            activity.registerReceiver(receiver, filter)
        }
        val intent = Intent(ACTION).setPackage(activity.packageName)
        var flags = PendingIntent.FLAG_UPDATE_CURRENT
        if (Build.VERSION.SDK_INT >= 31) flags = flags or PendingIntent.FLAG_MUTABLE
        um.requestPermission(device, PendingIntent.getBroadcast(activity, 0, intent, flags))
    }

    fun inspect(activity: Activity) {
        val um = activity.getSystemService(Context.USB_SERVICE) as UsbManager
        val device = findAudioDevice(um)
        if (device == null) {
            show(activity, "No USB audio device found.\nPlug in the M6 with a data cable and try again.")
            return
        }
        if (um.hasPermission(device)) {
            show(activity, report(um, device))
            return
        }
        requestPermission(activity, um, device) {
            if (um.hasPermission(device)) show(activity, report(um, device))
            else show(activity, "USB permission was refused.")
        }
    }

    private fun report(um: UsbManager, d: UsbDevice): String {
        val sb = StringBuilder()
        sb.append("Device: ${d.productName ?: "?"} (${d.manufacturerName ?: "?"})\n")
        sb.append(String.format("VID:PID %04x:%04x\n", d.vendorId, d.productId))
        val conn = um.openDevice(d)
        if (conn == null) {
            sb.append("Could not open the device.")
            return sb.toString()
        }
        val raw = conn.rawDescriptors
        conn.close()
        if (raw == null) {
            sb.append("No descriptors returned.")
            return sb.toString()
        }
        sb.append("Descriptor bytes: ${raw.size}\n\n")
        val an = analyze(raw)
        sb.append("Control interface: ${an.controlIf}   Clock source ID: ${an.clockId}\n\n")
        var bestIn: UsbAlt? = null
        for (a in an.alts) {
            val ver = if (a.proto == 0x20) "UAC2" else "UAC1"
            if (a.epAddr < 0) {
                sb.append("If ${a.ifNum} alt ${a.alt}: $ver idle (no endpoint)\n")
                continue
            }
            val isIn = (a.epAddr and 0x80) != 0
            val sync = when ((a.epAttr shr 2) and 3) {
                1 -> "async"
                2 -> "adaptive"
                3 -> "sync"
                else -> "none"
            }
            sb.append(
                String.format(
                    "If %d alt %d: %s %s %dch %dB/%dbit ep 0x%02x max %d int %d %s\n",
                    a.ifNum, a.alt, ver, if (isIn) "IN" else "OUT",
                    a.channels, a.subslot, a.bits, a.epAddr, a.epMax, a.epInterval, sync
                )
            )
            if (isIn) {
                val b = bestIn
                if (b == null || a.channels > b.channels) bestIn = a
            }
        }
        val b = bestIn
        sb.append("\n")
        if (b == null) {
            sb.append("No capture (IN) setting found.")
        } else {
            sb.append("Capture: up to ${b.channels} channels (interface ${b.ifNum}, alt ${b.alt}).")
        }
        return sb.toString()
    }

    fun analyze(raw: ByteArray): UsbAnalysis {
        val alts = ArrayList<UsbAlt>()
        var cur: UsbAlt? = null
        var inControl = false
        var controlIf = -1
        var clockId = -1
        var pos = 0
        while (pos + 2 <= raw.size) {
            val len = u8(raw, pos)
            if (len < 2 || pos + len > raw.size) break
            val type = u8(raw, pos + 1)
            when (type) {
                0x04 -> {
                    if (len >= 9) {
                        val num = u8(raw, pos + 2)
                        val altSet = u8(raw, pos + 3)
                        val nEp = u8(raw, pos + 4)
                        val cls = u8(raw, pos + 5)
                        val sub = u8(raw, pos + 6)
                        val proto = u8(raw, pos + 7)
                        inControl = cls == 1 && sub == 1
                        if (inControl) controlIf = num
                        if (cls == 1 && sub == 2) {
                            val a = UsbAlt(num, altSet, proto, nEp)
                            alts.add(a)
                            cur = a
                        } else {
                            cur = null
                        }
                    }
                }
                0x24 -> {
                    val subtype = if (len >= 3) u8(raw, pos + 2) else -1
                    val c = cur
                    if (inControl && subtype == 0x0A && len >= 5) {
                        clockId = u8(raw, pos + 3)
                    }
                    if (c != null) {
                        if (subtype == 0x01 && c.proto == 0x20 && len >= 11) {
                            c.channels = u8(raw, pos + 10)
                        }
                        if (subtype == 0x02) {
                            if (c.proto == 0x20 && len >= 6) {
                                c.subslot = u8(raw, pos + 4)
                                c.bits = u8(raw, pos + 5)
                            } else if (c.proto != 0x20 && len >= 8) {
                                c.channels = u8(raw, pos + 4)
                                c.subslot = u8(raw, pos + 5)
                                c.bits = u8(raw, pos + 6)
                            }
                        }
                    }
                }
                0x05 -> {
                    val c = cur
                    if (c != null && c.epAddr < 0 && len >= 7) {
                        c.epAddr = u8(raw, pos + 2)
                        c.epAttr = u8(raw, pos + 3)
                        c.epMax = u8(raw, pos + 4) or (u8(raw, pos + 5) shl 8)
                        c.epInterval = u8(raw, pos + 6)
                    }
                }
            }
            pos += len
        }
        return UsbAnalysis(alts, controlIf, clockId)
    }

    private fun show(activity: Activity, text: String) {
        val tv = TextView(activity)
        tv.text = text
        tv.typeface = Typeface.MONOSPACE
        tv.textSize = 11f
        tv.setTextColor(Color.WHITE)
        tv.setPadding(48, 24, 48, 24)
        tv.setTextIsSelectable(true)
        val sv = ScrollView(activity)
        sv.addView(tv)
        AlertDialog.Builder(activity, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("USB report")
            .setView(sv)
            .setPositiveButton("Copy") { _, _ ->
                val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("USB report", text))
                Toast.makeText(activity, "Copied", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Close", null)
            .show()
    }
}
