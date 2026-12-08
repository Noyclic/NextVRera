package com.noyclic.questphonexr.input

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import java.util.Locale
import kotlin.math.cos
import kotlin.math.sin

/**
 * Lightweight 3D cuboid preview for two controllers.
 *
 * RX/RY/RZ are only provisional orientation inputs. This is a visualization
 * aid, not calibrated attitude estimation; do not treat it as IMU proof.
 */
class ControllerOrientationPreview @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var controllers: List<Pair<String, Map<Int, Float>>> = emptyList()

    fun setControllerAxes(values: List<Pair<String, Map<Int, Float>>>) {
        controllers = values.take(2)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawColor(0xFF151F2B.toInt())
        val count = if (controllers.isEmpty()) 1 else controllers.size
        val slotWidth = width.toFloat() / count
        controllers.forEachIndexed { index, item ->
            val centerX = slotWidth * (index + 0.5f)
            drawController(canvas, centerX, height * 0.48f, slotWidth * 0.72f, item.first, item.second)
        }
        if (controllers.isEmpty()) {
            drawController(canvas, width / 2f, height * 0.48f, width * 0.65f, "Ожидание контроллера", emptyMap())
        }
    }

    private fun drawController(canvas: Canvas, cx: Float, cy: Float, size: Float, label: String, axes: Map<Int, Float>) {
        val rx = (axes[MotionEvent.AXIS_RX] ?: 0f).coerceIn(-1f, 1f) * 1.15
        val ry = (axes[MotionEvent.AXIS_RY] ?: 0f).coerceIn(-1f, 1f) * 1.15
        val rz = (axes[MotionEvent.AXIS_RZ] ?: 0f).coerceIn(-1f, 1f) * 1.15
        val halfW = size * 0.25
        val halfH = size * 0.13
        val halfD = size * 0.10
        val points = listOf(
            doubleArrayOf(-halfW, -halfH, -halfD), doubleArrayOf(halfW, -halfH, -halfD),
            doubleArrayOf(halfW, halfH, -halfD), doubleArrayOf(-halfW, halfH, -halfD),
            doubleArrayOf(-halfW, -halfH, halfD), doubleArrayOf(halfW, -halfH, halfD),
            doubleArrayOf(halfW, halfH, halfD), doubleArrayOf(-halfW, halfH, halfD)
        )
        val projected = points.map { p ->
            var x = p[0]; var y = p[1]; var z = p[2]
            val x1 = x * cos(ry) + z * sin(ry)
            val z1 = -x * sin(ry) + z * cos(ry)
            val y2 = y * cos(rx) - z1 * sin(rx)
            val z2 = y * sin(rx) + z1 * cos(rx)
            val x3 = x1 * cos(rz) - y2 * sin(rz)
            val y3 = x1 * sin(rz) + y2 * cos(rz)
            val perspective = 1.0 / (1.0 + z2 / (size * 1.7))
            floatArrayOf((cx + x3 * perspective).toFloat(), (cy + y3 * perspective).toFloat())
        }
        val faces = listOf(
            intArrayOf(0, 1, 2, 3), intArrayOf(4, 5, 6, 7),
            intArrayOf(0, 1, 5, 4), intArrayOf(1, 2, 6, 5),
            intArrayOf(2, 3, 7, 6), intArrayOf(3, 0, 4, 7)
        )
        faces.forEachIndexed { faceIndex, face ->
            val path = Path().apply {
                moveTo(projected[face[0]][0], projected[face[0]][1])
                for (i in 1 until face.size) lineTo(projected[face[i]][0], projected[face[i]][1])
                close()
            }
            paint.style = Paint.Style.FILL
            paint.color = when (faceIndex) {
                0 -> 0xFF3B82A0.toInt()
                1 -> 0xFF65B7A2.toInt()
                else -> 0xFF29475D.toInt()
            }
            canvas.drawPath(path, paint)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 2f
            paint.color = 0xFFE0F2FE.toInt()
            canvas.drawPath(path, paint)
        }
        // Mark the cuboid's forward (+Z) face so physical direction tests
        // have a visible reference. This marker is geometric only; it is not
        // a calibrated controller-forward vector.
        val center = floatArrayOf(
            projected.map { it[0] }.average().toFloat(),
            projected.map { it[1] }.average().toFloat()
        )
        val frontCenter = floatArrayOf(
            (projected[4][0] + projected[5][0] + projected[6][0] + projected[7][0]) / 4f,
            (projected[4][1] + projected[5][1] + projected[6][1] + projected[7][1]) / 4f
        )
        val dx = frontCenter[0] - center[0]
        val dy = frontCenter[1] - center[1]
        val length = kotlin.math.sqrt(dx * dx + dy * dy).coerceAtLeast(1f)
        val ux = dx / length
        val uy = dy / length
        val tipX = center[0] + dx * 0.88f
        val tipY = center[1] + dy * 0.88f
        val baseX = tipX - ux * 10f
        val baseY = tipY - uy * 10f
        val perpX = -uy * 4.5f
        val perpY = ux * 4.5f
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 3f
        paint.strokeCap = Paint.Cap.ROUND
        paint.color = 0xFFFFD18A.toInt()
        canvas.drawLine(center[0], center[1], tipX, tipY, paint)
        paint.style = Paint.Style.FILL
        val arrowHead = Path().apply {
            moveTo(tipX, tipY)
            lineTo(baseX + perpX, baseY + perpY)
            lineTo(baseX - perpX, baseY - perpY)
            close()
        }
        canvas.drawPath(arrowHead, paint)

        paint.style = Paint.Style.FILL
        paint.color = 0xFFE7EEF7.toInt()
        paint.textAlign = Paint.Align.CENTER
        paint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        paint.textSize = 13f * resources.displayMetrics.scaledDensity
        canvas.drawText(label, cx, height - 27f, paint)
        paint.typeface = Typeface.create(Typeface.MONOSPACE, Typeface.NORMAL)
        paint.textSize = 10f * resources.displayMetrics.scaledDensity
        val state = if (axes.keys.any { it == MotionEvent.AXIS_RX || it == MotionEvent.AXIS_RY || it == MotionEvent.AXIS_RZ }) {
            "RX ${fmt(axes[MotionEvent.AXIS_RX])}  RY ${fmt(axes[MotionEvent.AXIS_RY])}  RZ ${fmt(axes[MotionEvent.AXIS_RZ])}"
        } else "Нет данных RX/RY/RZ"
        canvas.drawText(state, cx, height - 9f, paint)
    }

    private fun fmt(value: Float?): String = value?.let { String.format(Locale.US, "%.2f", it) } ?: "—"
}
