package app.hermes.android

import kotlin.math.roundToInt

internal enum class CapsuleDock { Left, Right, Free }

internal data class CapsuleAnchor(
    val x: Float,
    val y: Float,
    val dock: CapsuleDock,
)

internal data class CapsuleOffset(
    val x: Int,
    val y: Int,
)

/** A movable overlay keeps its centre in proportional screen coordinates, including when its size changes. */
internal class CapsuleArea(
    private val width: Int,
    private val height: Int,
    private val gap: Int,
    private val threshold: Int,
) {
    init {
        require(width > 0 && height > 0 && gap >= 0 && threshold >= 0)
    }

    fun anchor(
        x: Int,
        y: Int,
    ): CapsuleAnchor {
        val cx = x.coerceIn(0, width)
        val cy = y.coerceIn(0, height)
        val dock =
            when {
                minOf(cx, width - cx) > threshold -> CapsuleDock.Free
                cx < width / 2 -> CapsuleDock.Left
                else -> CapsuleDock.Right
            }
        return CapsuleAnchor(cx.toFloat() / width, cy.toFloat() / height, dock)
    }

    fun position(
        anchor: CapsuleAnchor,
        panelWidth: Int,
        panelHeight: Int,
    ): CapsuleOffset {
        fun place(
            coordinate: Float,
            space: Int,
            occupied: Int,
        ): Int {
            val limit = (space - occupied).coerceAtLeast(0)
            val inset = minOf(gap, limit / 2)
            return (coordinate * space - occupied / 2f).roundToInt().coerceIn(inset, limit - inset)
        }
        val x =
            when (anchor.dock) {
                CapsuleDock.Left -> 0f
                CapsuleDock.Right -> 1f
                CapsuleDock.Free -> anchor.x
            }
        return CapsuleOffset(place(x, width, panelWidth), place(anchor.y, height, panelHeight))
    }
}
