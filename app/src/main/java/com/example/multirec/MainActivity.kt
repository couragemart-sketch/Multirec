package com.example.multirec

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ContentUris
import android.content.Intent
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
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.text.InputType
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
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
    private lateinit var usbCap: UsbCapture
    private lateinit var directBox: CheckBox
    private var activeCap: Capture? = null
    private lateinit var songView: TextView
    private lateinit var takeView: TextView
    private lateinit var timerView: TextView
    private lateinit var statusView: TextView
    private lateinit var recBtn: TextView
    private lateinit var testBtn: TextView
    private val checks = ArrayList<CheckBox>()
    private val nameFields = ArrayList<EditText>()
    private val bars = ArrayList<LevelBar>()
    private val dbViews = ArrayList<TextView>()

    private var song = ""
    private var recording = false
    private var previewing = false
    private var previewHeader = ""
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

    private fun pill(t: String): TextView {
        val v = label(t, 13f, cAccent, true)
        v.background = shape(cCard, dp(18).toFloat())
        v.setPadding(dp(14), dp(8), dp(14), dp(8))
        feedback(v)
        return v
    }

    /** Dims a view while it is pressed so taps feel responsive. */
    private fun feedback(v: View) {
        v.setOnTouchListener { view, ev ->
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> view.alpha = 0.55f
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> view.alpha = 1f
            }
            false
        }
    }

    private fun hasMic() =
        checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences("multirec", MODE_PRIVATE)
        recorder = MultiRecorder(this)
        usbCap = UsbCapture(this)
        song = prefs.getString("song", "") ?: ""
        window.statusBarColor = cBg
        window.navigationBarColor = cBg

        val wrap = LinearLayout.LayoutParams.WRAP_CONTENT
        val match = LinearLayout.LayoutParams.MATCH_PARENT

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

        // Recent songs / open folder
        val pills = LinearLayout(this)
        pills.orientation = LinearLayout.HORIZONTAL
        val recentBtn = pill("My songs")
        recentBtn.setOnClickListener { if (!recording) showRecents() }
        pills.addView(recentBtn)
        val pillsParams = LinearLayout.LayoutParams(wrap, wrap)
        pillsParams.topMargin = dp(14)
        root.addView(pills, pillsParams)

        // Channel card
        val card = LinearLayout(this)
        card.orientation = LinearLayout.VERTICAL
        card.background = shape(cCard, dp(20).toFloat())
        card.setPadding(dp(16), dp(12), dp(16), dp(6))
        val cardParams = LinearLayout.LayoutParams(match, wrap)
        cardParams.topMargin = dp(20)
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

            val db = label("", 12f, cMuted)
            db.typeface = Typeface.MONOSPACE
            db.gravity = Gravity.END
            db.minWidth = dp(64)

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
            top.addView(et, LinearLayout.LayoutParams(0, wrap, 1f))
            top.addView(db)
            card.addView(top)

            val barParams = LinearLayout.LayoutParams(match, dp(8))
            barParams.setMargins(dp(8), 0, dp(8), dp(10))
            card.addView(bar, barParams)

            checks.add(cb)
            nameFields.add(et)
            bars.add(bar)
            dbViews.add(db)
        }

        // Test inputs, record button, timer, status
        testBtn = pill("Test inputs")
        testBtn.setOnClickListener { togglePreview() }
        val usbBtn = pill("USB info")
        usbBtn.setOnClickListener { if (!recording && !previewing) UsbInspector.inspect(this) }
        val testRow = LinearLayout(this)
        testRow.orientation = LinearLayout.HORIZONTAL
        testRow.addView(testBtn)
        val usbParams = LinearLayout.LayoutParams(wrap, wrap)
        usbParams.leftMargin = dp(10)
        testRow.addView(usbBtn, usbParams)
        val testParams = LinearLayout.LayoutParams(wrap, wrap)
        testParams.gravity = Gravity.CENTER_HORIZONTAL
        testParams.topMargin = dp(20)
        root.addView(testRow, testParams)

        directBox = CheckBox(this)
        directBox.text = "Direct USB mode (experimental)"
        directBox.setTextColor(cText)
        directBox.buttonTintList = ColorStateList.valueOf(cAccent)
        directBox.isChecked = prefs.getBoolean("direct", false)
        val directParams = LinearLayout.LayoutParams(wrap, wrap)
        directParams.gravity = Gravity.CENTER_HORIZONTAL
        directParams.topMargin = dp(8)
        root.addView(directBox, directParams)

        recBtn = label("REC", 18f, Color.WHITE, true)
        recBtn.gravity = Gravity.CENTER
        recBtn.background = shape(cRed, 0f, true)
        recBtn.setOnClickListener { toggle() }
        feedback(recBtn)
        val recParams = LinearLayout.LayoutParams(dp(96), dp(96))
        recParams.gravity = Gravity.CENTER_HORIZONTAL
        recParams.topMargin = dp(16)
        root.addView(recBtn, recParams)

        timerView = label("00:00", 22f, cText)
        timerView.typeface = Typeface.MONOSPACE
        timerView.gravity = Gravity.CENTER
        timerView.setPadding(0, dp(12), 0, 0)
        root.addView(timerView)

        statusView = label("Tap Test inputs to check your channels, then hit REC.", 14f, cMuted)
        statusView.gravity = Gravity.CENTER
        statusView.setPadding(0, dp(8), 0, 0)
        root.addView(statusView)

        val scroll = ScrollView(this)
        scroll.setBackgroundColor(cBg)
        scroll.isFillViewport = true
        scroll.addView(root)
        setContentView(scroll)

        updateLabels()
        if (!hasMic()) requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
        askSong(song.isNotEmpty())
    }

    override fun onPause() {
        super.onPause()
        var mask = 0
        for (i in 0 until ch) if (checks[i].isChecked) mask = mask or (1 shl i)
        val e = prefs.edit()
        e.putInt("sel", mask)
        e.putBoolean("direct", directBox.isChecked)
        for (i in 0 until ch) e.putString("name$i", nameFields[i].text.toString())
        e.apply()
        if (previewing) stopPreview(null)
    }

    // ---- songs -------------------------------------------------------------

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

    // ---- library: songs and takes saved in Music/MultiRec ---------------------

    private class Row(
        val song: String,
        val take: String,
        val name: String,
        val id: Long,
        val mime: String
    )

    /** Lists the audio files this app saved, newest first. */
    private fun queryRows(songFilter: String?): List<Row> {
        val rows = ArrayList<Row>()
        val proj = arrayOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.DISPLAY_NAME,
            MediaStore.Audio.Media.RELATIVE_PATH,
            MediaStore.Audio.Media.MIME_TYPE
        )
        val like = "Music/MultiRec/" +
            (if (songFilter == null) "" else Exporter.clean(songFilter) + "/") + "%"
        val c = contentResolver.query(
            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, proj,
            MediaStore.Audio.Media.RELATIVE_PATH + " LIKE ?", arrayOf(like),
            MediaStore.Audio.Media.DATE_ADDED + " DESC"
        ) ?: return rows
        c.use {
            while (it.moveToNext()) {
                val parts = (it.getString(2) ?: "").split("/").filter { p -> p.isNotEmpty() }
                if (parts.size < 3) continue
                rows.add(
                    Row(
                        parts[2], parts.getOrElse(3) { "" }, it.getString(1) ?: "",
                        it.getLong(0), it.getString(3) ?: "audio/*"
                    )
                )
            }
        }
        return rows
    }

    private fun recents(): List<String> = queryRows(null).map { it.song }.distinct()

    private fun rowUri(r: Row) =
        ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, r.id)

    private fun playRow(r: Row) {
        val i = Intent(Intent.ACTION_VIEW)
        i.setDataAndType(rowUri(r), r.mime)
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try {
            startActivity(i)
        } catch (e: Exception) {
            Toast.makeText(this, "No app found to play this file", Toast.LENGTH_LONG).show()
        }
    }

    private fun shareRow(r: Row) {
        val i = Intent(Intent.ACTION_SEND)
        i.type = r.mime
        i.putExtra(Intent.EXTRA_STREAM, rowUri(r))
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try {
            startActivity(Intent.createChooser(i, "Share " + r.name))
        } catch (e: Exception) {
            Toast.makeText(this, "Could not share this file", Toast.LENGTH_LONG).show()
        }
    }

    private fun showRecents() {
        val rows = queryRows(null)
        val songs = rows.map { it.song }.distinct()
        if (songs.isEmpty()) {
            statusView.text = "No recordings yet. Record a take first."
            return
        }
        val items = songs.map { s ->
            val takes = rows.filter { it.song == s }.map { it.take }.distinct().size
            s + "   -   " + takes + " take" + (if (takes == 1) "" else "s")
        }.toTypedArray()
        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("My songs")
            .setItems(items) { _, i -> showSong(songs[i]) }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showSong(s: String) {
        val rows = queryRows(s)
        val labels = ArrayList<String>()
        labels.add("Record a new take in this song")
        for (r in rows) labels.add(r.take + "  -  " + r.name)
        val dlg = AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle(s + "\nTap to play, long-press to share")
            .setItems(labels.toTypedArray()) { _, i ->
                if (i == 0) setSong(s) else playRow(rows[i - 1])
            }
            .setNegativeButton("Close", null)
            .create()
        dlg.show()
        dlg.listView.setOnItemLongClickListener { _, _, pos, _ ->
            if (pos > 0) {
                shareRow(rows[pos - 1])
                true
            } else {
                false
            }
        }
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
        if (recents().isNotEmpty()) b.setNeutralButton("Recent") { _, _ -> showRecents() }
        if (cancelable) b.setNegativeButton("Cancel", null)
        b.show()
    }

    private fun pick(): Capture {
        val c: Capture = if (directBox.isChecked) usbCap else recorder
        activeCap = c
        return c
    }

    // ---- input test --------------------------------------------------------

    private fun togglePreview() {
        if (recording) return
        if (!hasMic()) {
            statusView.text = "Microphone permission is needed. Allow it, then tap again."
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
            return
        }
        if (previewing) {
            stopPreview(null)
            return
        }
        val cap = pick()
        val error = cap.start(BooleanArray(ch)) { peaks -> showLevels(peaks) }
        if (error != null) {
            statusView.text = error
            return
        }
        previewing = true
        testBtn.text = "Stop test"
        previewHeader = "Test mode - nothing is saved\n${cap.channelCount()} channels open\n" +
            cap.describe()
        statusView.text = previewHeader
    }

    private fun stopPreview(then: (() -> Unit)?) {
        previewing = false
        testBtn.text = "Test inputs"
        testBtn.isEnabled = false
        recBtn.isEnabled = false
        (activeCap ?: recorder).stop {
            clearMeters()
            testBtn.isEnabled = true
            recBtn.isEnabled = true
            if (then == null) statusView.text = "Test stopped." else then()
        }
    }

    // ---- recording ---------------------------------------------------------

    private fun toggle() {
        if (!hasMic()) {
            statusView.text = "Microphone permission is needed. Allow it, then tap REC again."
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
            return
        }
        if (previewing) {
            stopPreview { startRecording() }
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
        val error = pick().start(selected) { peaks -> showLevels(peaks) }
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
        statusView.text = "Finishing take..."
        val s = song
        val take = recTake
        val sel = recSelected
        val names = recNames
        (activeCap ?: recorder).stop {
            // Move the raw files aside so the next take can start straight away,
            // then save the WAV files and the mix in the background.
            val prefix = Exporter.stash(applicationContext, sel)
            prefs.edit().putInt(takeKey(s), take).apply()
            updateLabels()
            clearMeters()
            recBtn.isEnabled = true
            statusView.text = "Take $take captured. Saving files and the mix in the background..."
            Thread {
                val msg = Exporter.export(applicationContext, s, take, names, sel, prefix)
                runOnUiThread {
                    Toast.makeText(this, "Take $take saved", Toast.LENGTH_SHORT).show()
                    if (!recording && !previewing) statusView.text = msg
                }
            }.start()
        }
    }

    private fun setUiRecording(rec: Boolean) {
        recBtn.text = if (rec) "STOP" else "REC"
        testBtn.isEnabled = !rec
        testBtn.alpha = if (rec) 0.4f else 1f
        for (i in 0 until ch) {
            checks[i].isEnabled = !rec
            nameFields[i].isEnabled = !rec
        }
        if (rec) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    // ---- meters ------------------------------------------------------------

    private fun toLevel(peak: Int): Float {
        if (peak <= 0) return 0f
        val db = 20.0 * log10(peak / 32768.0)
        return ((db + 60.0) / 60.0).coerceIn(0.0, 1.0).toFloat()
    }

    private fun clearMeters() {
        for (i in 0 until ch) {
            bars[i].level = 0f
            dbViews[i].text = ""
        }
    }

    private fun showLevels(peaks: IntArray) {
        for (i in peaks.indices) {
            bars[i].level = toLevel(peaks[i])
            dbViews[i].text = if (peaks[i] <= 0) "-inf"
            else String.format("%.0f dB", 20.0 * log10(peaks[i] / 32768.0))
        }
        if (previewing) {
            val live = peaks.indices.filter { peaks[it] > 150 }.joinToString(", ") { "CH${it + 1}" }
            val extra = activeCap?.liveInfo() ?: ""
            statusView.text = previewHeader + "\nSignal on: " + live.ifEmpty { "none yet" } +
                (if (extra.isEmpty()) "" else "\n" + extra)
        }
    }
}
