package com.example.multirec

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

class MainActivity : Activity() {

    private lateinit var recorder: MultiRecorder
    private lateinit var status: TextView
    private lateinit var levels: TextView
    private lateinit var button: Button
    private var recording = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        recorder = MultiRecorder(this)

        val pad = (24 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad * 2, pad, pad)
        }
        button = Button(this).apply {
            text = "Record"
            setOnClickListener { toggle() }
        }
        status = TextView(this).apply {
            textSize = 18f
            text = "Plug in your interface, then tap Record."
        }
        levels = TextView(this).apply {
            textSize = 16f
            typeface = Typeface.MONOSPACE
        }
        root.addView(button)
        root.addView(status)
        root.addView(levels)
        setContentView(root)

        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
        }
    }

    private fun toggle() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            status.text = "Microphone permission is needed. Allow it, then tap Record again."
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
            return
        }
        if (!recording) {
            val error = recorder.start { peaks -> showLevels(peaks) }
            if (error == null) {
                recording = true
                button.text = "Stop"
                status.text = "Recording ${recorder.activeChannels} channels..."
            } else {
                status.text = error
            }
        } else {
            recording = false
            button.isEnabled = false
            status.text = "Saving WAV files..."
            recorder.stop { message ->
                status.text = message
                button.text = "Record"
                button.isEnabled = true
                levels.text = ""
            }
        }
    }

    private fun showLevels(peaks: IntArray) {
        levels.text = peaks.indices.joinToString("\n") { i ->
            val bars = peaks[i] * 20 / 32768
            "CH${i + 1} " + "#".repeat(bars)
        }
    }
}
