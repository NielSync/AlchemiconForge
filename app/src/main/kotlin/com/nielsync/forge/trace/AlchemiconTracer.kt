package com.nielsync.forge.trace

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import com.nielsync.forge.util.ForgeLog

/**
 * Android front-end for [TracerCore]: bitmap in, traced loops out. The core
 * pipeline is Android-free so the desktop JVM validation harness runs the
 * exact same code (see scripts in dev-setup/tmp/alchemiconforge-jvm-test).
 */
object AlchemiconTracer {
    /**
     * Traces the bitmap into closed stroked loops, or returns null when
     * nothing could be traced (caller skips the app and logs it).
     */
    fun trace(bitmap: Bitmap): TracedResult? {
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)

        val traced = TracerCore.tracePixels(pixels, bitmap.width, bitmap.height)
            ?: return null

        ForgeLog.debug(
            "Alchemicon trace ${bitmap.width}x${bitmap.height}: ${traced.loops.size} paths" +
                (if (traced.backgroundSuppressed) " (bg suppressed)" else "")
        )

        return TracedResult(traced.loops, traced.width, traced.height, traced.strokeWidth)
    }
}

/**
 * The traced icon: closed loops in viewport coordinates (1-decimal), plus the
 * stroke width in viewport units. Rendered as fill-less stroked paths, which
 * is the Alchemicon style.
 */
class TracedResult(
    val loops: List<List<Pair<Float, Float>>>,
    val width: Int,
    val height: Int,
    val strokeWidth: Float
) {
    val pathCount: Int
        get() = loops.size

    /**
     * All loops as a single vector-drawable pathData string
     * ("M... L... Z M... L... Z"), per-loop subpaths.
     */
    fun toPathData(): String {
        val sb = StringBuilder()
        for ((li, loop) in loops.withIndex()) {
            if (li > 0) {
                sb.append(' ')
            }
            for ((pi, point) in loop.withIndex()) {
                sb.append(if (pi == 0) "M" else "L")
                sb.append(fmt(point.first))
                sb.append(',')
                sb.append(fmt(point.second))
            }
            sb.append("Z")
        }
        return sb.toString()
    }

    /**
     * Renders the traced icon to a bitmap at [sizePx] on a square canvas -
     * the on-screen preview of what the pack will contain.
     */
    fun renderPreview(sizePx: Int, backgroundColor: Int, strokeColor: Int): Bitmap {
        val bitmap = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(backgroundColor)

        val scale = sizePx / maxOf(width, height).toFloat()
        canvas.scale(scale, scale)

        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = strokeColor
            strokeWidth = this@TracedResult.strokeWidth
            strokeCap = Paint.Cap.BUTT
            strokeJoin = Paint.Join.MITER
        }

        for (loop in loops) {
            val path = Path()
            path.moveTo(loop[0].first, loop[0].second)
            for (i in 1 until loop.size) {
                path.lineTo(loop[i].first, loop[i].second)
            }
            path.close()
            canvas.drawPath(path, paint)
        }

        return bitmap
    }

    private fun fmt(value: Float): String {
        val rounded = Math.round(value * 10F) / 10F
        return if (rounded == Math.round(rounded).toFloat()) {
            Math.round(rounded).toString()
        } else {
            rounded.toString()
        }
    }
}
