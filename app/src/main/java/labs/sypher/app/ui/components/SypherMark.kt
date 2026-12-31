package labs.sypher.app.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import labs.sypher.app.ui.theme.LocalSypherTokens
import kotlin.math.cos
import kotlin.math.sin

@Composable
fun SypherMark(
    modifier: Modifier = Modifier,
    size: Dp = 28.dp,
    description: String? = null,
) {
    val tokens = LocalSypherTokens.current
    val semanticModifier = if (description != null) {
        modifier.semantics { contentDescription = description }
    } else {
        modifier
    }

    Canvas(modifier = semanticModifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val cx = w / 2f
        val cy = h / 2f
        val outerR = minOf(w, h) * 0.44f
        val innerR = minOf(w, h) * 0.25f

        val hexPath = Path().apply {
            for (i in 0 until 6) {
                val angle = Math.toRadians((60.0 * i) - 90.0)
                val x = cx + (outerR * cos(angle)).toFloat()
                val y = cy + (outerR * sin(angle)).toFloat()
                if (i == 0) moveTo(x, y) else lineTo(x, y)
            }
            close()
        }

        drawPath(
            path = hexPath,
            color = tokens.primaryText,
            style = Stroke(width = w * 0.08f, join = StrokeJoin.Miter),
        )

        val diamondPath = Path().apply {
            moveTo(cx, cy - innerR)
            lineTo(cx + innerR, cy)
            lineTo(cx, cy + innerR)
            lineTo(cx - innerR, cy)
            close()
        }

        drawPath(
            path = diamondPath,
            color = tokens.secondaryText,
            style = Stroke(width = w * 0.065f, join = StrokeJoin.Miter),
        )

        val coreR = minOf(w, h) * 0.085f
        val corePath = Path().apply {
            moveTo(cx, cy - coreR)
            lineTo(cx + coreR, cy)
            lineTo(cx, cy + coreR)
            lineTo(cx - coreR, cy)
            close()
        }
        drawPath(
            path = corePath,
            color = tokens.primaryText,
        )
    }
}
