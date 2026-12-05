package com.streamhub.tv.core.ui.components

import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp

/**
 * A soft glow drawn only outside a rounded rectangle's edge.
 *
 * Use this on see-through glass instead of `Modifier.shadow`. Android paints an elevation
 * shadow under the whole shape, so it shows through a translucent fill as a dark inner
 * rectangle. Put it before `clip` in the chain.
 */
fun Modifier.outerGlow(color: Color, width: Dp, corner: Dp, steps: Int = 18): Modifier = drawBehind {
    val w = width.toPx()
    val r = corner.toPx()
    val band = w / steps
    for (i in 0 until steps) {
        val d = band * (i + 0.5f)
        val fade = 1f - i / steps.toFloat()
        drawRoundRect(
            color = color.copy(alpha = color.alpha * fade * fade * 0.6f),
            topLeft = Offset(-d, -d),
            size = Size(size.width + 2 * d, size.height + 2 * d),
            cornerRadius = CornerRadius(r + d, r + d),
            style = Stroke(band + 0.5f),
        )
    }
}
