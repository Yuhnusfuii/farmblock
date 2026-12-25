package com.farmblock.bot.vision

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import com.farmblock.bot.solver.AxisConstraint
import com.farmblock.bot.solver.BoardState
import com.farmblock.bot.solver.Edge
import com.farmblock.bot.solver.Move
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/** Draws a [DetectedBoard] (grid, block ids, gates, next move arrow) onto a canvas in screen coordinates. */
object DebugRenderer {

    fun draw(
        canvas: Canvas,
        detected: DetectedBoard,
        state: BoardState = detected.boardState,
        nextMove: Move? = null,
        offsetX: Float = 0f,
        offsetY: Float = 0f,
    ) {
        canvas.save()
        canvas.translate(-offsetX, -offsetY)
        val g = detected.gridRect
        val cw = detected.cellWidth
        val ch = detected.cellHeight
        val scale = cw / 50f

        val outline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; color = Color.YELLOW; strokeWidth = 3f * scale
        }
        val thin = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; color = 0x99FFFFFF.toInt(); strokeWidth = 1f * scale
        }
        // board + grid
        canvas.drawRect(detected.boardRect.left, detected.boardRect.top, detected.boardRect.right, detected.boardRect.bottom, outline)
        for (c in 0..state.cols) canvas.drawLine(g.left + c * cw, g.top, g.left + c * cw, g.bottom, thin)
        for (r in 0..state.rows) canvas.drawLine(g.left, g.top + r * ch, g.right, g.top + r * ch, thin)

        // blocks
        val fill = Paint(Paint.ANTI_ALIAS_FLAG)
        val border = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2.5f * scale; color = Color.WHITE }
        val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE; textSize = 16f * scale; textAlign = Paint.Align.CENTER; isFakeBoldText = true
            setShadowLayer(3f * scale, 0f, 0f, Color.BLACK)
        }
        for (b in state.blocks) {
            fill.color = (b.color.argb and 0x00FFFFFF) or 0x66000000
            for (cell in b.cells) {
                val l = g.left + cell.c * cw
                val t = g.top + cell.r * ch
                canvas.drawRect(l + 2, t + 2, l + cw - 2, t + ch - 2, fill)
                canvas.drawRect(l + 2, t + 2, l + cw - 2, t + ch - 2, border)
            }
            // inner layer: a small square in its color on every cell
            if (b.inner != null) {
                fill.color = (b.inner.argb and 0x00FFFFFF) or 0xCC000000.toInt()
                for (cell in b.cells) {
                    val l = g.left + (cell.c + 0.3f) * cw
                    val t = g.top + (cell.r + 0.3f) * ch
                    canvas.drawRect(l, t, l + 0.4f * cw, t + 0.4f * ch, fill)
                }
            }
            val cx = g.left + b.centerC.toFloat() * cw
            val cy = g.top + b.centerR.toFloat() * ch
            val label = when {
                b.isFixed -> "#${b.id}"
                b.constraint == AxisConstraint.HORIZONTAL -> "${b.id}↔"
                b.constraint == AxisConstraint.VERTICAL -> "${b.id}↕"
                else -> "${b.id}"
            }
            canvas.drawText(label, cx, cy + text.textSize / 3, text)
        }

        // gates
        val gatePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = 7f * scale; strokeCap = Paint.Cap.ROUND }
        val gateEdge = Paint(gatePaint).apply { color = Color.WHITE; strokeWidth = 10f * scale }
        for (gate in state.gates) {
            gatePaint.color = gate.color.argb
            val inset = 0.18f
            val line = gate.lastLine(state.rows, state.cols)
            val from = gate.startIdx
            val to = gate.endExclusive
            val (x1, y1, x2, y2) = when (gate.edge) {
                Edge.TOP -> listOf(g.left + from * cw, g.top + (line - inset) * ch, g.left + to * cw, g.top + (line - inset) * ch)
                Edge.BOTTOM -> listOf(g.left + from * cw, g.top + (line + 1 + inset) * ch, g.left + to * cw, g.top + (line + 1 + inset) * ch)
                Edge.LEFT -> listOf(g.left + (line - inset) * cw, g.top + from * ch, g.left + (line - inset) * cw, g.top + to * ch)
                Edge.RIGHT -> listOf(g.left + (line + 1 + inset) * cw, g.top + from * ch, g.left + (line + 1 + inset) * cw, g.top + to * ch)
            }
            canvas.drawLine(x1 + 4, y1 + 4, x2 - 4, y2 - 4, gateEdge)
            canvas.drawLine(x1 + 4, y1 + 4, x2 - 4, y2 - 4, gatePaint)
        }

        // next move arrow
        if (nextMove != null) {
            val b = state.block(nextMove.blockId)
            if (b != null) {
                val (sx, sy) = detected.grabPoint(b)
                val (ex, ey) = if (nextMove.exitEdge != null) detected.exitPoint(b, nextMove.exitEdge, 0.6f)
                else sx + nextMove.dc * cw to sy + nextMove.dr * ch
                drawArrow(canvas, sx, sy, ex, ey, 6f * scale)
            }
        }
        canvas.restore()
    }

    private fun drawArrow(canvas: Canvas, sx: Float, sy: Float, ex: Float, ey: Float, width: Float) {
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFFF1744.toInt(); strokeWidth = width; style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND
            setShadowLayer(4f, 0f, 0f, Color.BLACK)
        }
        canvas.drawLine(sx, sy, ex, ey, p)
        val angle = atan2((ey - sy).toDouble(), (ex - sx).toDouble())
        val head = width * 4
        val path = Path().apply {
            moveTo(ex, ey)
            lineTo((ex - head * cos(angle - 0.5)).toFloat(), (ey - head * sin(angle - 0.5)).toFloat())
            lineTo((ex - head * cos(angle + 0.5)).toFloat(), (ey - head * sin(angle + 0.5)).toFloat())
            close()
        }
        p.style = Paint.Style.FILL
        canvas.drawPath(path, p)
        canvas.drawCircle(sx, sy, width * 1.5f, p)
    }
}
