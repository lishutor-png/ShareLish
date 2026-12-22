package com.example.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.example.R

@Composable
fun ShareLishLogoMark(
    modifier: Modifier = Modifier,
    size: Dp = 44.dp
) {
    val logoDescription = stringResource(R.string.cd_sharelish_logo)
    val gradientStart = MaterialTheme.colorScheme.primary
    val gradientEnd = MaterialTheme.colorScheme.secondary

    Box(
        modifier = modifier
            .size(size)
            .clip(RoundedCornerShape(size * 0.28f))
            .background(
                Brush.linearGradient(
                    colors = listOf(gradientStart, gradientEnd)
                )
            )
            .semantics { contentDescription = logoDescription },
        contentAlignment = Alignment.Center
    ) {
        Canvas(modifier = Modifier.size(size * 0.68f)) {
            val w = this.size.width
            val h = this.size.height

            // Subtle wireless wave arcs top-right
            drawArc(
                color = Color.White.copy(alpha = 0.68f),
                startAngle = -68f,
                sweepAngle = 56f,
                useCenter = false,
                topLeft = Offset(w * 0.56f, h * 0.04f),
                size = Size(w * 0.36f, h * 0.36f),
                style = Stroke(width = w * 0.075f, cap = StrokeCap.Round)
            )
            drawArc(
                color = Color.White.copy(alpha = 0.42f),
                startAngle = -68f,
                sweepAngle = 56f,
                useCenter = false,
                topLeft = Offset(w * 0.64f, h * (-0.05f)),
                size = Size(w * 0.44f, h * 0.44f),
                style = Stroke(width = w * 0.06f, cap = StrokeCap.Round)
            )

            // Geometric paper-plane sharing mark
            val planePath = Path().apply {
                moveTo(w * 0.08f, h * 0.52f)
                lineTo(w * 0.86f, h * 0.18f)
                lineTo(w * 0.58f, h * 0.88f)
                lineTo(w * 0.42f, h * 0.62f)
                close()
            }
            drawPath(path = planePath, color = Color.White)

            val foldPath = Path().apply {
                moveTo(w * 0.42f, h * 0.62f)
                lineTo(w * 0.86f, h * 0.18f)
                lineTo(w * 0.36f, h * 0.58f)
                close()
            }
            drawPath(path = foldPath, color = Color(0xFFD5EFFC))
        }
    }
}

@Composable
fun ShareLishBrandHeader(
    modifier: Modifier = Modifier,
    showStageBadge: Boolean = true
) {
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        ShareLishLogoMark(size = 46.dp)
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = stringResource(R.string.app_name),
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.ExtraBold,
                color = MaterialTheme.colorScheme.onBackground
            )
            Text(
                text = stringResource(R.string.app_tagline),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
                fontWeight = FontWeight.SemiBold
            )
        }
        if (showStageBadge) {
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(50))
                    .background(MaterialTheme.colorScheme.primaryContainer),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = stringResource(R.string.app_stage_badge),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                )
            }
        }
    }
}
