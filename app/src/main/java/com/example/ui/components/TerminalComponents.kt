package com.example.ui.components

import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.data.local.PortfolioSnapshotEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.URL
import com.example.domain.model.AgentStatus
import com.example.ui.theme.LossRed
import com.example.ui.theme.LossRedMuted
import com.example.ui.theme.ProfitGreen
import com.example.ui.theme.ProfitGreenMuted
import com.example.ui.theme.TerminalBorder
import com.example.ui.theme.TerminalDivider
import com.example.ui.theme.TerminalSurface
import com.example.ui.theme.TerminalSurfaceElevated
import com.example.ui.theme.TextMuted
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary
import com.example.ui.theme.WarningAmber
import com.example.ui.theme.WarningAmberMuted

@Composable
fun TerminalCard(
  modifier: Modifier = Modifier,
  onClick: (() -> Unit)? = null,
  content: @Composable () -> Unit
) {
  Surface(
    modifier = modifier
      .fillMaxWidth()
      .then(
        if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier
      ),
    shape = RoundedCornerShape(14.dp),
    color = TerminalSurface,
    border = BorderStroke(1.dp, TerminalBorder)
  ) {
    content()
  }
}

@Composable
fun ModeTogglePill(
  isLiveMode: Boolean,
  onToggle: (Boolean) -> Unit,
  modifier: Modifier = Modifier
) {
  Surface(
    modifier = modifier.testTag("mode_toggle_pill"),
    shape = RoundedCornerShape(20.dp),
    color = TerminalSurface,
    border = BorderStroke(1.dp, TerminalBorder)
  ) {
    Row(
      modifier = Modifier.padding(3.dp),
      verticalAlignment = Alignment.CenterVertically
    ) {
      ModeSegment(
        label = "PAPER MODE",
        selected = !isLiveMode,
        activeColor = ProfitGreen,
        activeBg = ProfitGreenMuted,
        onClick = { onToggle(false) },
        tag = "paper_mode_btn"
      )
      ModeSegment(
        label = "LIVE MODE",
        selected = isLiveMode,
        activeColor = WarningAmber,
        activeBg = WarningAmberMuted,
        onClick = { onToggle(true) },
        tag = "live_mode_btn"
      )
    }
  }
}

@Composable
private fun ModeSegment(
  label: String,
  selected: Boolean,
  activeColor: Color,
  activeBg: Color,
  onClick: () -> Unit,
  tag: String
) {
  Box(
    modifier = Modifier
      .clip(RoundedCornerShape(16.dp))
      .background(if (selected) activeBg else Color.Transparent)
      .clickable(onClick = onClick)
      .testTag(tag)
      .padding(horizontal = 10.dp, vertical = 6.dp),
    contentAlignment = Alignment.Center
  ) {
    Text(
      text = label,
      style = MaterialTheme.typography.labelSmall,
      fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
      color = if (selected) activeColor else TextMuted
    )
  }
}

@Composable
fun AgentRowCard(
  title: String,
  summary: String,
  status: AgentStatus,
  icon: ImageVector,
  iconTint: Color,
  iconContainer: Color,
  tokenName: String? = null,
  tokenImageUrl: String? = null,
  onClick: () -> Unit,
  modifier: Modifier = Modifier
) {
  TerminalCard(
    modifier = modifier,
    onClick = onClick
  ) {
    Row(
      modifier = Modifier
        .fillMaxWidth()
        .padding(horizontal = 14.dp, vertical = 12.dp),
      verticalAlignment = Alignment.CenterVertically
    ) {
      Box(
        modifier = Modifier
          .size(38.dp)
          .clip(CircleShape)
          .background(iconContainer),
        contentAlignment = Alignment.Center
      ) {
        Icon(
          imageVector = icon,
          contentDescription = title,
          tint = iconTint,
          modifier = Modifier.size(19.dp)
        )
      }

      Spacer(modifier = Modifier.width(12.dp))

      Column(modifier = Modifier.weight(1f)) {
        Text(
          text = title,
          style = MaterialTheme.typography.titleMedium,
          color = TextPrimary,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis
        )
        Spacer(modifier = Modifier.height(2.dp))
        Text(
          text = summary,
          style = MaterialTheme.typography.bodySmall,
          color = TextSecondary,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis
        )
      }

      if (!tokenImageUrl.isNullOrBlank() || !tokenName.isNullOrBlank()) {
        TokenAvatar(
          imageUrl = tokenImageUrl,
          tokenName = tokenName ?: "Token",
          modifier = Modifier.size(28.dp)
        )
        Spacer(modifier = Modifier.width(8.dp))
      }

      Spacer(modifier = Modifier.width(2.dp))
      AgentStatusBadge(status = status)
    }
  }
}

@Composable
fun AgentStatusBadge(status: AgentStatus) {
  val (fg, bg) = when (status) {
    AgentStatus.WATCHING -> ProfitGreen to ProfitGreenMuted
    AgentStatus.READY -> Color(0xFF7DD3FC) to Color(0x1A7DD3FC)
    AgentStatus.ARMED -> WarningAmber to WarningAmberMuted
    AgentStatus.IDLE -> TextMuted to TerminalSurfaceElevated
  }

  Surface(
    shape = RoundedCornerShape(12.dp),
    color = bg,
    border = BorderStroke(1.dp, fg.copy(alpha = 0.25f))
  ) {
    Row(
      modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
      verticalAlignment = Alignment.CenterVertically
    ) {
      Box(
        modifier = Modifier
          .size(5.dp)
          .clip(CircleShape)
          .background(fg)
      )
      Spacer(modifier = Modifier.width(5.dp))
      Text(
        text = status.label,
        style = MaterialTheme.typography.labelSmall,
        color = fg
      )
    }
  }
}

@Composable
fun PortfolioPerformanceChart(
  points: List<PortfolioSnapshotEntity>,
  isPositive: Boolean,
  modifier: Modifier = Modifier
) {
  val lineColor = if (isPositive) ProfitGreen else LossRed

  Box(
    modifier = modifier
      .fillMaxWidth()
      .height(148.dp)
      .clip(RoundedCornerShape(12.dp))
      .background(TerminalSurface)
      .border(1.dp, TerminalBorder, RoundedCornerShape(12.dp))
      .padding(vertical = 12.dp)
  ) {
    Spacer(
      modifier = Modifier
        .fillMaxSize()
        .drawWithCache {
          val width = size.width
          val height = size.height
          if (width <= 0f || height <= 0f) {
            return@drawWithCache onDrawBehind {}
          }

          val values = if (points.size >= 2) {
            points.map { it.totalValueUsd }
          } else {
            val single = points.firstOrNull()?.totalValueUsd ?: 2150.0
            listOf(single, single)
          }

          val minVal = values.minOrNull() ?: 0.0
          val maxVal = values.maxOrNull() ?: 0.0
          val span = (maxVal - minVal).takeIf { it > 0.01 } ?: (maxVal * 0.04).coerceAtLeast(1.0)
          val paddedMin = minVal - span * 0.15
          val paddedSpan = (maxVal + span * 0.15) - paddedMin

          val coords = values.mapIndexed { idx, v ->
            val x = if (values.size == 1) width else (idx.toFloat() / (values.size - 1)) * width
            val normalizedY = ((v - paddedMin) / paddedSpan).toFloat().coerceIn(0.05f, 0.95f)
            val y = height - (normalizedY * height)
            Offset(x, y)
          }

          val linePath = Path().apply {
            moveTo(coords.first().x, coords.first().y)
            for (i in 0 until coords.size - 1) {
              val p0 = coords[i]
              val p1 = coords[i + 1]
              val ctrlX = (p0.x + p1.x) / 2f
              cubicTo(ctrlX, p0.y, ctrlX, p1.y, p1.x, p1.y)
            }
          }

          val fillPath = Path().apply {
            addPath(linePath)
            lineTo(coords.last().x, height)
            lineTo(coords.first().x, height)
            close()
          }

          val fillBrush = Brush.verticalGradient(
            colors = listOf(
              lineColor.copy(alpha = 0.22f),
              lineColor.copy(alpha = 0.0f)
            ),
            startY = 0f,
            endY = height
          )
          val strokeStyle = Stroke(
            width = 2.dp.toPx(),
            cap = StrokeCap.Round,
            join = StrokeJoin.Round
          )
          val gridStrokePx = 1.dp.toPx()
          val haloRadiusPx = 5.dp.toPx()
          val dotRadiusPx = 2.5.dp.toPx()
          val last = coords.last()
          val haloColor = lineColor.copy(alpha = 0.28f)

          onDrawBehind {
            val gridLines = 3
            for (i in 1..gridLines) {
              val y = height * i / (gridLines + 1)
              drawLine(
                color = TerminalDivider,
                start = Offset(0f, y),
                end = Offset(width, y),
                strokeWidth = gridStrokePx
              )
            }
            drawPath(path = fillPath, brush = fillBrush)
            drawPath(path = linePath, color = lineColor, style = strokeStyle)
            drawCircle(color = haloColor, radius = haloRadiusPx, center = last)
            drawCircle(color = lineColor, radius = dotRadiusPx, center = last)
          }
        }
    )
  }
}

private object TokenAvatarCache {
  private val cache = LruCache<String, ImageBitmap>(64)

  fun get(url: String): ImageBitmap? = synchronized(cache) { cache.get(url) }

  fun put(url: String, bitmap: ImageBitmap) {
    synchronized(cache) {
      cache.put(url, bitmap)
    }
  }
}

private const val MAX_AVATAR_DECODE_PX = 128

@Composable
fun TokenAvatar(
  imageUrl: String?,
  tokenName: String,
  modifier: Modifier = Modifier
) {
  val cachedBitmap = remember(imageUrl) {
    if (imageUrl.isNullOrBlank()) null else TokenAvatarCache.get(imageUrl)
  }
  val bitmap by produceState<ImageBitmap?>(initialValue = cachedBitmap, imageUrl) {
    if (cachedBitmap != null) {
      value = cachedBitmap
      return@produceState
    }
    if (imageUrl.isNullOrBlank()) {
      value = null
      return@produceState
    }
    val decoded = withContext(Dispatchers.IO) {
      runCatching {
        val bytes = URL(imageUrl).openConnection().apply {
          connectTimeout = 5_000
          readTimeout = 5_000
        }.getInputStream().use { it.readBytes() }
        if (bytes.isEmpty()) return@runCatching null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val maxDim = maxOf(bounds.outWidth, bounds.outHeight)
        var sampleSize = 1
        while (maxDim / sampleSize > MAX_AVATAR_DECODE_PX) {
          sampleSize *= 2
        }
        val opts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)?.asImageBitmap()
      }.getOrNull()
    }
    if (decoded != null) {
      TokenAvatarCache.put(imageUrl, decoded)
    }
    value = decoded
  }
  Box(
    modifier = modifier.clip(CircleShape).background(TerminalSurfaceElevated),
    contentAlignment = Alignment.Center
  ) {
    if (bitmap != null) {
      Image(bitmap = bitmap!!, contentDescription = "$tokenName token logo", modifier = Modifier.fillMaxSize())
    } else {
      Text(tokenName.take(1).uppercase(), color = TextSecondary, fontWeight = FontWeight.Bold)
    }
  }
}
