package com.example.multirec

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Builds a 44-byte WAV header for PCM audio. */
fun wavHeader(dataLen: Long, sampleRate: Int, channels: Int, bits: Int): ByteArray {
    val byteRate = sampleRate * channels * bits / 8
    val bb = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
    bb.put("RIFF".toByteArray())
    bb.putInt((36 + dataLen).toInt())
    bb.put("WAVE".toByteArray())
    bb.put("fmt ".toByteArray())
    bb.putInt(16)
    bb.putShort(1) // PCM
    bb.putShort(channels.toShort())
    bb.putInt(sampleRate)
    bb.putInt(byteRate)
    bb.putShort((channels * bits / 8).toShort())
    bb.putShort(bits.toShort())
    bb.put("data".toByteArray())
    bb.putInt(dataLen.toInt())
    return bb.array()
}
