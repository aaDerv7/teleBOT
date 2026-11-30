package com.aistudio.solbot.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aistudio.solbot.model.AgentStatus
import com.aistudio.solbot.model.PortfolioSnapshotEntity
import com.aistudio.solbot.ui.theme.TerminalPalette
import kotlin.math.max

@Composable
fun TerminalCard(
    modifier: Modifier = Modifier,
    containerColor: Color = TerminalPalette.Surface,
    borderColor: Color = TerminalPalette.Border,
    content: @Composable ColumnScope.() -> Unit
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = containerColor,
        border = BorderStroke(1.dp, borderColor)
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            content = content
        )
    }
}

@Composable
fun ConnectionChip(
    label: String,
    active: Boolean,
    activeColor: Color = TerminalPalette.ProfitGreen
) {
    val fg = if (active) activeColor else TerminalPalette.TextMuted
    val bg = if (active) activeColor.copy(alpha = 0.14f) else TerminalPalette.SurfaceElevated
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(bg)
            .border(1.dp, fg.copy(alpha = 0.3f), RoundedCornerShape(999.dp))
            .padding(horizontal = 8.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(6.dp)
                .clip(CircleShape)
                .background(fg)
        )
        Spacer(modifier = Modifier.width(5.dp))
        Text(
            text = label,
            fontFamily = FontFamily.Monospace,
            fontSize = 10.sp,
            fontWeight = FontWeight.Bold,
            color = fg
        )
    }
}

@Composable
fun StatCell(
    label: String,
    value: String,
    valueColor: Color = TerminalPalette.TextPrimary,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(8.dp))
            .background(TerminalPalette.Background)
            .border(1.dp, TerminalPalette.Border, RoundedCornerShape(8.dp))
            .padding(horizontal = 8.dp, vertical = 6.dp)
    ) {
        Text(
            text = label,
            fontFamily = FontFamily.Monospace,
            fontSize = 9.sp,
            color = TerminalPalette.TextMuted,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Spacer(modifier = Modifier.height(2.dp))
        Text(
            text = value,
            fontFamily = FontFamily.Monospace,
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold,
            color = valueColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
fun ModeTogglePill(
    isLiveMode: Boolean,
    onToggle: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(TerminalPalette.SurfaceElevated)
            .border(1.dp, TerminalPalette.BorderStrong, RoundedCornerShape(999.dp))
            .padding(3.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        val paperSelected = !isLiveMode
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(999.dp))
                .background(if (paperSelected) TerminalPalette.CyanSoft else Color.Transparent)
                .clickable { onToggle(false) }
                .padding(horizontal = 10.dp, vertical = 4.dp)
        ) {
            Text(
                text = "PAPER",
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                color = if (paperSelected) TerminalPalette.CyanAccent else TerminalPalette.TextMuted
            )
        }
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(999.dp))
                .background(if (isLiveMode) TerminalPalette.DangerRedSoft else Color.Transparent)
                .clickable { onToggle(true) }
                .padding(horizontal = 10.dp, vertical = 4.dp)
        ) {
            Text(
                text = "LIVE",
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                color = if (isLiveMode) TerminalPalette.DangerRed else TerminalPalette.TextMuted
            )
        }
    }
}

@Composable
fun AgentStatusBadge(status: AgentStatus) {
    val (bg, fg) = when (status) {
        AgentStatus.WATCHING -> TerminalPalette.CyanSoft to TerminalPalette.CyanAccent
        AgentStatus.ARMED -> TerminalPalette.ProfitGreenSoft to TerminalPalette.ProfitGreen
        AgentStatus.READY -> TerminalPalette.LavenderSoft to TerminalPalette.LavenderAccent
        AgentStatus.IDLE -> Color(0xFF1F242A) to TerminalPalette.TextMuted
    }
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(bg)
            .padding(horizontal = 8.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(6.dp)
                .clip(CircleShape)
                .background(fg)
        )
        Spacer(modifier = Modifier.width(5.dp))
        Text(
            text = status.label.uppercase(),
            fontFamily = FontFamily.Monospace,
            fontSize = 10.sp,
            fontWeight = FontWeight.Bold,
            color = fg
        )
    }
}

@Composable
fun TokenAvatar(symbol: String, modifier: Modifier = Modifier) {
    val clean = symbol.trim().ifBlank { "?" }.take(3).uppercase()
    val hue = (clean.hashCode() and 0x7FFFFFFF) % 4
    val accent = when (hue) {
        0 -> TerminalPalette.CyanAccent
        1 -> TerminalPalette.LavenderAccent
        2 -> TerminalPalette.ProfitGreen
        else -> TerminalPalette.WarnAmber
    }
    Box(
        modifier = modifier
            .size(36.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(accent.copy(alpha = 0.14f))
            .border(1.dp, accent.copy(alpha = 0.35f), RoundedCornerShape(10.dp)),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = clean,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold,
            color = accent
        )
    }
}

@Composable
fun AgentRowCard(
    name: String,
    subtitle: String,
    status: AgentStatus,
    enabled: Boolean,
    onToggle: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(TerminalPalette.SurfaceElevated)
            .border(1.dp, TerminalPalette.Border, RoundedCornerShape(10.dp))
            .clickable { onToggle(!enabled) }
            .padding(horizontal = 12.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = name,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = TerminalPalette.TextPrimary
                )
                Spacer(modifier = Modifier.width(8.dp))
                AgentStatusBadge(status)
            }
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = subtitle,
                fontSize = 11.sp,
                color = TerminalPalette.TextMuted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = if (enabled) "AUTO" else "OFF",
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold,
            color = if (enabled) TerminalPalette.ProfitGreen else TerminalPalette.TextMuted
        )
    }
}

@Composable
fun PortfolioPerformanceChart(
    points: List<PortfolioSnapshotEntity>,
    isProfit: Boolean,
    modifier: Modifier = Modifier
) {
    val lineColor = if (isProfit) TerminalPalette.ProfitGreen else TerminalPalette.DangerRed
    Canvas(
        modifier = modifier
            .fillMaxWidth()
            .height(148.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(TerminalPalette.Background)
            .padding(10.dp)
    ) {
        val vals = if (points.size >= 2) {
            points.map { it.totalValueUsd }
        } else if (points.size == 1) {
            listOf(points.first().totalValueUsd, points.first().totalValueUsd)
        } else {
            listOf(0.0, 0.0)
        }

        val minV = vals.minOrNull() ?: 0.0
        val maxV = vals.maxOrNull() ?: 1.0
        val span = max(1e-6, maxV - minV)

        for (i in 0..2) {
            val y = size.height * (i / 2f)
            drawLine(
                color = TerminalPalette.Border,
                start = Offset(0f, y),
                end = Offset(size.width, y),
                strokeWidth = 1f
            )
        }

        val path = Path()
        val fillPath = Path()
        val stepX = if (vals.size > 1) size.width / (vals.size - 1).toFloat() else size.width

        val coords = vals.mapIndexed { idx, v ->
            val x = idx * stepX
            val norm = ((v - minV) / span).toFloat().coerceIn(0f, 1f)
            val y = size.height - (norm * (size.height * 0.84f) + size.height * 0.08f)
            Offset(x, y)
        }

        path.moveTo(coords.first().x, coords.first().y)
        fillPath.moveTo(coords.first().x, size.height)
        fillPath.lineTo(coords.first().x, coords.first().y)

        for (i in 0 until coords.size - 1) {
            val p0 = coords[i]
            val p1 = coords[i + 1]
            val midX = (p0.x + p1.x) / 2f
            path.cubicTo(midX, p0.y, midX, p1.y, p1.x, p1.y)
            fillPath.cubicTo(midX, p0.y, midX, p1.y, p1.x, p1.y)
        }

        fillPath.lineTo(coords.last().x, size.height)
        fillPath.close()

        drawPath(
            path = fillPath,
            brush = Brush.verticalGradient(
                colors = listOf(lineColor.copy(alpha = 0.28f), Color.Transparent)
            )
        )
        drawPath(
            path = path,
            color = lineColor,
            style = Stroke(width = 3f, cap = StrokeCap.Round)
        )
        val last = coords.last()
        drawCircle(color = lineColor, radius = 5f, center = last)
    }
}
