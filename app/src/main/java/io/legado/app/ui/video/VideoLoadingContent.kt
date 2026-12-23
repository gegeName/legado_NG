package io.legado.app.ui.video

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.cos
import kotlin.math.sin
import io.legado.app.ui.design.theme.NgTheme

@Composable
internal fun VideoLoadingContent(
    title: String,
    subtitle: String?,
    canCancel: Boolean,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val snapshot = NgTheme.snapshot
    val accent = Color(snapshot.colors.primary)
    val foreground = Color(snapshot.colors.onSurface)
    val secondary = Color(snapshot.colors.onSurfaceVariant)
    val surface = Color(snapshot.colors.surface).copy(alpha = .94f)
    val shape = RoundedCornerShape(18.dp)

    Surface(
        modifier = modifier,
        shape = shape,
        color = surface,
        contentColor = foreground,
        border = androidx.compose.foundation.BorderStroke(1.dp, accent.copy(alpha = .34f)),
        shadowElevation = 8.dp,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 13.dp, vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            VideoLoadingSpinner(accent, foreground)
            Spacer(Modifier.width(10.dp))
            Column(
                modifier = Modifier.weight(1f, fill = false),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(title, color = foreground, fontSize = 14.sp, lineHeight = 19.sp)
                if (!subtitle.isNullOrBlank()) {
                    Text(subtitle, color = secondary, fontSize = 11.sp, lineHeight = 15.sp)
                }
            }
            if (canCancel) {
                Spacer(Modifier.width(8.dp))
                Box(
                    Modifier
                        .clip(RoundedCornerShape(50))
                        .background(accent.copy(alpha = .14f))
                        .clickable(onClick = onCancel)
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                ) {
                    Text("取消解析", color = accent, fontSize = 12.sp, lineHeight = 16.sp)
                }
            }
        }
    }
}

@Composable
private fun VideoLoadingSpinner(accent: Color, foreground: Color) {
    val transition = rememberInfiniteTransition(label = "video_loading")
    val rotation by transition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(tween(1500, easing = LinearEasing), RepeatMode.Restart),
        label = "video_loading_rotation",
    )
    val pulse by transition.animateFloat(
        initialValue = .72f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(850, easing = LinearEasing), RepeatMode.Reverse),
        label = "video_loading_pulse",
    )

    Canvas(Modifier.size(42.dp)) {
        val stroke = 2.8.dp.toPx()
        val radius = size.minDimension / 2f - stroke / 2f
        val center = Offset(size.width / 2f, size.height / 2f)
        drawCircle(
            color = accent.copy(alpha = .13f),
            radius = radius,
            style = Stroke(stroke),
        )
        withTransform({ rotate(rotation, pivot = center) }) {
            drawArc(
                brush = Brush.sweepGradient(
                    listOf(
                        accent.copy(alpha = .08f),
                        accent.copy(alpha = .98f * pulse),
                        foreground.copy(alpha = .78f),
                        accent.copy(alpha = .12f),
                    ),
                ),
                startAngle = -72f,
                sweepAngle = 255f,
                useCenter = false,
                style = Stroke(stroke, cap = StrokeCap.Round),
            )
            drawArc(
                color = foreground.copy(alpha = .3f),
                startAngle = 155f,
                sweepAngle = 42f,
                useCenter = false,
                style = Stroke(1.5.dp.toPx(), cap = StrokeCap.Round),
            )
        }

        val orbitAngle = Math.toRadians((rotation - 90f).toDouble())
        val orbitRadius = radius * .72f
        drawCircle(
            color = accent.copy(alpha = .95f),
            radius = 3.2.dp.toPx(),
            center = Offset(
                center.x + cos(orbitAngle).toFloat() * orbitRadius,
                center.y + sin(orbitAngle).toFloat() * orbitRadius,
            ),
        )
        drawCircle(
            color = foreground.copy(alpha = .7f),
            radius = 2.dp.toPx(),
            center = Offset(
                center.x - cos(orbitAngle).toFloat() * orbitRadius * .82f,
                center.y - sin(orbitAngle).toFloat() * orbitRadius * .82f,
            ),
        )
        drawCircle(
            color = accent.copy(alpha = .16f + .16f * pulse),
            radius = (4.2f + pulse * 1.5f).dp.toPx(),
            center = center,
        )
        drawCircle(
            color = foreground.copy(alpha = .72f),
            radius = 1.5.dp.toPx(),
            center = center,
        )
    }
}
