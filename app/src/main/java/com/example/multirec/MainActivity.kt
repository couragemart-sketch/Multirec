package com.example.multirec

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.view.Gravity
import android.view.WindowManager
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.log10

class MainActivity : Activity() {

    private val cBg = Color.parseColor("#0F1117")
    private val cCard = Color.parseColor("#181B24")
    private val cText = Color.parseColor("#ECEFF4")
    private val cMuted = Color.parseColor("#8A93A6")
    private val cAccent = Color.parseColor("#6C8CFF")
    private val cRed = Color.parseColor("#FF4D4D")

    private val ch = MultiRecorder.CHANNELS
    private lateinit var prefs: SharedPreferences
    private lateinit var recorder: MultiRecorder
    private lateinit var songView: TextView
    private lateinit var takeView: TextView
    private lateinit var timerView: TextView
    private lateinit var statusView: TextView
    private lateinit var recBtn: TextView
    private val checks = ArrayList<CheckBox>()
    private val nameFields = ArrayList<EditText>()
    private val bars = ArrayList<LevelBar>()

    private var song = ""
    private var recording = false
    private var startMs = 0L
    private var recTake = 1
    private var recSelected = BooleanArray(ch)
    private var recNames: List<String> = emptyList()

    private val ui = Handler(Looper.getMainLooper())
    private val ticker = object : Runnable {
        override fun run() {
            val s = (SystemClock.elapsedRealtime() - startMs) / 1000
            timerView.text = String.format("%02d:%02d", s / 60, s % 60)
            ui.postDelayed(this, 250)
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun shape(color: Int, radius: Float, oval: Boolean = false): GradientDrawable {
        val d = GradientDrawable()
        d.setColor(color)
        if (oval) d.setShape(GradientDrawable.OVAL) else d.setCornerRadius(radius)
        return d
    }

    private fun label(t: String, size: Float, color: Int, bold: Boolean = false): TextView {
        val v = TextView(this)
        v.text = t
        v.textSize = size
        v.setTextColor(color)
        if (bold) v.typeface = Typeface.DEFAULT_BOLD
        return v
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences("multirec", MODE_PRIVATE)
        recorder = MultiRecorder(this)
        song = prefs.getString("song", "") ?: ""
        window.statusBarColor = cBg
        window.navigationBarColor = cBg

        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setPadding(dp(20), dp(44), dp(20), dp(32))

        val brand = label("MULTIREC", 12f, cMuted, true)
        brand.letterSpacing = 0.2f
        root.addView(brand)

        songView = label("", 30f, cText, true)
        songView.setOnClickListener { if (!recording) askSong(true) }
        songView.setPadding(0, dp(4), 0, 0)
        root.addView(songView)

        takeView = label("", 14f, cAccent)
        root.addView(takeView)

        // Channel card
        val card = LinearLayout(this)
        card.orientation = LinearLayout.VERTICAL
        card.background = shape(cCard, dp(20).toFloat())
        card.setPadding(dp(16), dp(12), dp(16), dp(6))
        val cardParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        )
        cardParams.topMargin = dp(24)
        root.addView(card, cardParams)

        val savedMask = prefs.getInt("sel", 3)
        for (i in 0 until ch) {
            val cb = CheckBox(this)
            cb.isChecked = ((savedMask shr i) and 1) == 1
            cb.buttonTintList = ColorStateList.valueOf(cAccent)

            val et = EditText(this)
            et.setText(prefs.getString("name$i", "Input ${i + 1}"))
            et.setTextColor(cText)
            et.textSize = 16f
            et.background = null
            et.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            et.alpha = if (cb.isChecked) 1f else 0.45f

            val bar = LevelBar(this)
            bar.active = cb.isChecked
            cb.setOnCheckedChangeListener { _, on ->
                bar.active = on
                et.alpha = if (on) 1f else 0.45f
            }

            val top = LinearLayout(this)
            top.orientation = LinearLayout.HORIZONTAL
            top.gravity = Gravity.CENTER_VERTICAL
            top.addView(cb)
            top.addView(et, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            card.addView(top)

            val barParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(8))
            barParams.setMargins(dp(8), 0, dp(8), dp(10))
            card.addView(bar, barParams)

            checks.add(cb)
            nameFields.add(et)
            bars.add(bar)
        }

        // Record button, timer, status
        recBtn = label("REC", 18f, Color.WHITE, true)
        recBtn.gravity = Gravity.CENTER
        recBtn.background = shape(cRed, 0f, true)
        recBtn.setOnClickListener { toggle() }
        val recParams = LinearLayout.LayoutParams(dp(96), dp(96))
        recParams.gravity = Gravity.CENTER_HORIZONTAL
        recParams.topMargin = dp(28)
        root.addView(recBtn, recParams)

        timerView = label("00:00", 22f, cText)
        timerView.typeface = Typeface.MONOSPACE
        timerView.gravity = Gravity.CENTER
        timerView.setPadding(0, dp(12), 0, 0)
        root.addView(timerView)

        statusView = label("Pick your channels, then hit REC.", 14f, cMuted)
        statusView.gravity = Gravity.CENTER
        statusView.setPadding(0, dp(8), 0, 0)
        root.addView(statusView)

        val scroll = ScrollView(this)
        scroll.setBackgroundColor(cBg)
        scroll.isFillViewport = true
        scroll.addView(root)
        setContentView(scroll)

        updateLabels()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
        }
        askSong(song.isNotEmpty())
    }

    override fun onPause() {
        super.onPause()
        var mask = 0
        for (i in 0 until ch) if (checks[i].isChecked) mask = mask or (1 shl i)
        val e = prefs.edit()
        e.putInt("sel", mask)
        for (i in 0 until ch) e.putString("name$i", nameFields[i].text.toString())
        e.apply()
    }

    private fun takeKey(s: String) = "take_" + Exporter.clean(s)
    private fun nextTake() = prefs.getInt(takeKey(song), 0) + 1

    private fun updateLabels() {
        songView.text = if (song.isEmpty()) "Tap to name your song" else song
        takeView.text = "Next: Take ${nextTake()}   -   tap the title to change song"
    }

    private fun setSong(s: String) {
        song = s.trim()
        prefs.edit().putString("song", song).apply()
        updateLabels()
    }

    private fun askSong(cancelable: Boolean) {
        val input = EditText(this)
        input.setText(song)
        input.setSelection(input.text.length)
        input.hint = "Song name"
        input.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
        input.setTextColor(Color.WHITE)
        input.setHintTextColor(cMuted)
        input.setPadding(dp(24), dp(16), dp(24), dp(16))

        val b = AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Song name")
            .setMessage("Each song gets its own folder, with a subfolder for every take.")
            .setView(input)
            .setCancelable(cancelable)
            .setPositiveButton("OK") { _, _ ->
                val s = input.text.toString().trim()
                if (s.isEmpty()) askSong(false) else setSong(s)
            }
        if (cancelable) b.setNegativeButton("Cancel", null)
        b.show()
    }

    private fun toggle() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            statusView.text = "Microphone permission is needed. Allow it, then tap REC again."
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
            return
        }
        if (!recording) startRecording() else stopRecording()
    }

    private fun startRecording() {
        if (song.isEmpty()) {
            askSong(false)
            return
        }
        val selected = BooleanArray(ch) { checks[it].isChecked }
        if (selected.none { it }) {
            statusView.text = "Select at least one channel to record."
            return
        }
        val error = recorder.start(selected) { peaks -> showLevels(peaks) }
        if (error != null) {
            statusView.text = error
            return
        }
        recSelected = selected
        recNames = List(ch) { nameFields[it].text.toString().trim().ifEmpty { "Input ${it + 1}" } }
        recTake = nextTake()
        recording = true
        startMs = SystemClock.elapsedRealtime()
        ui.post(ticker)
        setUiRecording(true)
        statusView.text = "Recording take $recTake of \"$song\""
    }

    private fun stopRecording() {
        recording = false
        ui.removeCallbacks(ticker)
        setUiRecording(false)
        recBtn.isEnabled = false
        statusView.text = "Saving files and building the mix..."
        val s = song
        val take = recTake
        val sel = recSelected
        val names = recNames
        recorder.stop {
            Thread {
                val msg = Exporter.export(applicationContext, s, take, names, sel)
                runOnUiThread {
                    prefs.edit().putInt(takeKey(s), take).apply()
                    updateLabels()
                    statusView.text = msg
                    recBtn.isEnabled = true
                    bars.forEach { it.level = 0f }
                }
            }.start()
        }
    }

    private fun setUiRecording(rec: Boolean) {
        recBtn.text = if (rec) "STOP" else "REC"
        for (i in 0 until ch) {
            checks[i].isEnabled = !rec
            nameFields[i].isEnabled = !rec
        }
        if (rec) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun toLevel(peak: Int): Float {
        if (peak <= 0) return 0f
        val db = 20.0 * log10(peak / 32768.0)
        return ((db + 60.0) / 60.0).coerceIn(0.0, 1.0).toFloat()
    }

    private fun showLevels(peaks: IntArray) {
        for (i in peaks.indices) bars[i].level = toLevel(peaks[i])
    }
}
