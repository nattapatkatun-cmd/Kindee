package kindee.wear

import androidx.annotation.DrawableRes
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material3.ColorScheme
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.Text
import kotlin.math.PI
import kotlin.math.sin

val Violet = Color(0xFFB794FF)
val Cyan = Color(0xFF7FE7E4)
val Water = Color(0xFF64B5F6)
val Pulse = Color(0xFFFF6B6B)
val Tile = Color(0xFF2B2638)
val Muted = Color(0xFFB5B0C2)

val KindeeColors = ColorScheme(
    primary = Violet,
    onPrimary = Color(0xFF1C1033),
    primaryContainer = Tile,
    onPrimaryContainer = Color.White,
    surfaceContainer = Tile,
    onSurface = Color.White,
    onSurfaceVariant = Muted,
)

/** A rounded button or, without onClick, a label. */
@Composable
fun Pill(
    text: String,
    modifier: Modifier = Modifier,
    @DrawableRes icon: Int? = null,
    color: Color = Color.White,
    fill: Color = Tile,
    outline: Color = Color.Transparent,
    style: TextStyle = MaterialTheme.typography.labelMedium,
    padH: Dp = 12.dp,
    padV: Dp = 8.dp,
    onClick: (() -> Unit)? = null,
) = Row(
    modifier
        .clip(CircleShape)
        .background(fill)
        .border(1.dp, outline, CircleShape)
        .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
        .padding(horizontal = padH, vertical = padV),
    horizontalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally),
    verticalAlignment = Alignment.CenterVertically,
) {
    icon?.let { Icon(painterResource(it), contentDescription = null, tint = color, modifier = Modifier.size(14.dp)) }
    Text(text, color = color, style = style, maxLines = 1)
}

/** A straight bar, `fraction` full. */
@Composable
fun Bar(fraction: Float, modifier: Modifier = Modifier) = Canvas(modifier) {
    val r = size.height / 2
    fun line(to: Float, color: Color) =
        drawLine(color, Offset(r, r), Offset(r + (size.width - 2 * r) * to, r), size.height, StrokeCap.Round)
    line(1f, Color(0xFF4A4458))
    if (fraction > 0f) line(fraction.coerceAtMost(1f), Violet)
}

/** The day's water: a ring, and the same share of the disc filled. */
@Composable
fun WaterGauge(fraction: Float, modifier: Modifier = Modifier) = Canvas(modifier) {
    val f = fraction.coerceIn(0f, 1f)
    val stroke = 6.dp.toPx()
    val inset = stroke / 2
    val disc = Path().apply {
        addOval(androidx.compose.ui.geometry.Rect(Offset(stroke, stroke), Size(size.width - 2 * stroke, size.height - 2 * stroke)))
    }
    clipPath(disc) {
        drawRect(Color(0xFF0D1B2A))
        if (f > 0f) {
            val top = size.height - stroke - (size.height - 2 * stroke) * f
            val wave = Path().apply {
                moveTo(0f, size.height)
                for (x in 0..size.width.toInt() step 4) lineTo(x.toFloat(), top + 3.dp.toPx() * sin(2 * PI * x / size.width).toFloat())
                lineTo(size.width, top)
                lineTo(size.width, size.height)
                close()
            }
            drawPath(wave, Brush.verticalGradient(listOf(Color(0xFF2F6F9F), Color(0xFF173A56))))
        }
    }
    val ring = Size(size.width - stroke, size.height - stroke)
    drawArc(Color(0xFF1B3247), 0f, 360f, false, Offset(inset, inset), ring, style = Stroke(stroke))
    if (f > 0f) drawArc(Water, -90f, 360f * f, false, Offset(inset, inset), ring, style = Stroke(stroke, cap = StrokeCap.Round))
}

/** The rest left, around the edge of the screen. */
@Composable
fun RestRing(fraction: Float, modifier: Modifier = Modifier) = Canvas(modifier.rotate(-90f)) {
    val stroke = 7.dp.toPx()
    val inset = stroke / 2 + 2.dp.toPx()
    val box = Size(size.width - 2 * inset, size.height - 2 * inset)
    drawArc(Color(0xFF241F30), 0f, 360f, false, Offset(inset, inset), box, style = Stroke(stroke))
    drawArc(
        Brush.sweepGradient(listOf(Cyan, Color(0xFF9DB4FF), Violet, Violet, Cyan)),
        0f, 360f * fraction.coerceIn(0f, 1f), false, Offset(inset, inset), box, style = Stroke(stroke, cap = StrokeCap.Round),
    )
}
