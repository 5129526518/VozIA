package com.tuyo.traductor

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.view.View

/**
 * Pantalla congelada: dibuja encima cada bloque de texto traducido,
 * con el color de fondo del original, para que "sustituya" al texto en otro idioma.
 * Un toque en cualquier parte la cierra.
 */
class ResultView(
    ctx: Context,
    private val bmp: Bitmap,
    private val items: List<Item>,
    onTap: () -> Unit
) : View(ctx) {

    private val bg = Paint()
    private val tp = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val d = ctx.resources.displayMetrics.density

    init {
        setOnClickListener { onTap() }
    }

    private fun px(x: Int, y: Int): Int =
        bmp.getPixel(x.coerceIn(0, bmp.width - 1), y.coerceIn(0, bmp.height - 1))

    private fun bgColor(r: Rect): Int {
        val pts = listOf(
            px(r.left + 1, r.top + 1), px(r.right - 1, r.top + 1),
            px(r.left + 1, r.bottom - 1), px(r.right - 1, r.bottom - 1)
        )
        val red = pts.sumOf { Color.red(it) } / pts.size
        val green = pts.sumOf { Color.green(it) } / pts.size
        val blue = pts.sumOf { Color.blue(it) } / pts.size
        return Color.rgb(red, green, blue)
    }

    private fun layoutFor(text: String, width: Int, size: Float): StaticLayout {
        tp.textSize = size
        return StaticLayout.Builder.obtain(text, 0, text.length, tp, width)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .build()
    }

    override fun onDraw(c: Canvas) {
        for (item in items) {
            val r = item.box
            val col = bgColor(r)
            bg.color = col
            c.drawRect(r.left - 3f, r.top - 2f, r.right + 3f, r.bottom + 2f, bg)

            val lum = (0.299 * Color.red(col) + 0.587 * Color.green(col) + 0.114 * Color.blue(col)) / 255.0
            tp.color = if (lum > 0.5) Color.BLACK else Color.WHITE

            val w = maxOf(r.width(), (60 * d).toInt())
            var size = maxOf(minOf(r.height() * 0.75f, 34f * d), 11f * d)
            var layout = layoutFor(item.text, w, size)
            while (layout.height > r.height() * 1.25f && size > 10f * d) {
                size *= 0.92f
                layout = layoutFor(item.text, w, size)
            }
            c.save()
            c.translate(r.left.toFloat(), r.top.toFloat())
            layout.draw(c)
            c.restore()
        }
    }

    fun release() {
        if (!bmp.isRecycled) bmp.recycle()
    }
}
