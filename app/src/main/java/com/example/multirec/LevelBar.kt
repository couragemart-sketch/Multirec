package com.example.multirec

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.View

/** A thin rounded level meter. */
class LevelBar(context: Context) : View(context) {

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#2A2F3A") }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private val green = Color.parseColor("#3DDC97")
    private val amber = Color.parseColor("#FFC24B")
    private val red = Color.parseColor("#FF5C5C")
    private val dim = Color.parseColor("#4A5060")

    var level = 0f
        set(value) {
            field = value.coerceIn(0f, 1f)
            invalidate()
        }

    var active = true
        set(value) {
            field = value
            invalidate()
        }

    override fun onDraw(canvas: Canvas) {
        val r = height / 2f
        rect.set(0f, 0f, width.toFloat(), height.toFloat())
        canvas.drawRoundRect(rect, r, r, trackPaint)
        if (level > 0f) {
            fillPaint.color = when {
                !active -> dim
                level > 0.92f -> red
                level > 0.75f -> amber
                else -> green
            }
            rect.set(0f, 0f, width * level, height.toFloat())
            canvas.drawRoundRect(rect, r, r, fillPaint)
        }
    }
}
