package com.example.multirec

/** A source of multichannel audio: Android's audio system, or direct USB. */
interface Capture {
    fun channelCount(): Int
    fun describe(): String
    fun liveInfo(): String
    fun start(selected: BooleanArray, onPeaks: (IntArray) -> Unit): String?
    fun stop(onDone: () -> Unit)
}
