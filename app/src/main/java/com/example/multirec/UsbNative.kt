package com.example.multirec

/** Bridge to libusbaudio.so (isochronous USB reader). */
object UsbNative {
    val loaded: Boolean = try {
        System.loadLibrary("usbaudio")
        true
    } catch (t: Throwable) {
        false
    }

    @JvmStatic external fun start(fd: Int, ep: Int, pktSize: Int, pktsPerUrb: Int, nUrbs: Int): Int
    @JvmStatic external fun read(buf: ByteArray, offset: Int, timeoutMs: Int): Int
    @JvmStatic external fun stop()
    @JvmStatic external fun stats(): String
}
