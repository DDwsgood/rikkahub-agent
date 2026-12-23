package me.rerere.rikkahub.ui.components.rikkaui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.unit.Dp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * 50 handcrafted offline multi-color Compose vector icons for `rikka-ui`.
 * Zero external bitmap/PNG dependencies; crisp layered colors & gradients at any DPI.
 *
 * Categories:
 * 1. Weather (14): sun, moon, cloud-sun, cloud-moon, cloud, cloudy, cloud-fog,
 *    cloud-drizzle, cloud-rain, cloud-rain-wind, cloud-lightning, cloud-snow, sunrise, sunset
 * 2. Status & Achievement (10): trophy, award, crown, sparkles, star, flame, zap,
 *    rocket, target, shield-check
 * 3. Finance & Data (8): coins, wallet, banknote, trending-up, trending-down,
 *    pie-chart, bar-chart, gem
 * 4. Objects, Travel, Tech & Nature (10): compass, globe, map-pin, watch, clock,
 *    calendar, cpu, battery-charging, leaf, droplets
 * 5. Alerts, Knowledge & Docs (8): circle-check, triangle-alert, circle-x, info,
 *    lightbulb, book-open, file-text, heart
 */
internal object RikkaUiColorIcons {
    val SUPPORTED_NAMES: Set<String> = setOf(
        // Weather (14)
        "sun", "moon", "cloud-sun", "cloud-moon", "cloud", "cloudy", "cloud-fog",
        "cloud-drizzle", "cloud-rain", "cloud-rain-wind", "cloud-lightning",
        "cloud-snow", "sunrise", "sunset",
        // Status & Achievement (10)
        "trophy", "award", "crown", "sparkles", "star", "flame", "zap",
        "rocket", "target", "shield-check",
        // Finance & Data (8)
        "coins", "wallet", "banknote", "trending-up", "trending-down",
        "pie-chart", "bar-chart", "gem",
        // Objects, Travel, Tech & Nature (10)
        "compass", "globe", "map-pin", "watch", "clock",
        "calendar", "cpu", "battery-charging", "leaf", "droplets",
        // Alerts, Knowledge & Docs (8)
        "circle-check", "triangle-alert", "circle-x", "info",
        "lightbulb", "book-open", "file-text", "heart",
    )

    fun hasColorIcon(canonicalName: String): Boolean = canonicalName in SUPPORTED_NAMES

    @Composable
    fun ColorIcon(
        canonicalName: String,
        size: Dp,
        modifier: Modifier = Modifier,
    ) {
        Canvas(modifier = modifier.size(size)) {
            val u = this.size.minDimension / 32f
            fun p(x: Float, y: Float) = Offset(x * u, y * u)
            when (canonicalName) {
                // ---------- 1. Weather (14) ----------
                "sun" -> {
                    drawCircle(Color(0xFFF59E0B), 6.5f * u, p(16f, 16f))
                    drawCircle(Color(0xFFFCD34D), 4.4f * u, p(16f, 16f))
                    for (deg in 0 until 360 step 45) {
                        val rad = deg * PI / 180.0
                        val x1 = 16f + 9.6f * cos(rad).toFloat()
                        val y1 = 16f + 9.6f * sin(rad).toFloat()
                        val x2 = 16f + 12.8f * cos(rad).toFloat()
                        val y2 = 16f + 12.8f * sin(rad).toFloat()
                        drawLine(Color(0xFFF59E0B), p(x1, y1), p(x2, y2), strokeWidth = 2.2f * u, cap = StrokeCap.Round)
                    }
                }
                "moon" -> {
                    val moonPath = Path().apply {
                        addOval(Rect(p(6f, 6f), Size(19f * u, 19f * u)))
                    }
                    drawPath(moonPath, Brush.linearGradient(listOf(Color(0xFF818CF8), Color(0xFF4F46E5))))
                    drawCircle(Color(0xFF1E1B4B).copy(alpha = 0.55f), 7.5f * u, p(20.5f, 11.5f))
                    drawCircle(Color(0xFFFCD34D), 1.6f * u, p(23f, 8.5f))
                    drawCircle(Color(0xFFFDE68A), 1.1f * u, p(26.2f, 13f))
                }
                "cloud-sun" -> {
                    drawCircle(Color(0xFFF59E0B), 5.2f * u, p(12f, 11.5f))
                    drawCircle(Color(0xFFFCD34D), 3.4f * u, p(12f, 11.5f))
                    for (deg in listOf(180, 225, 270, 315)) {
                        val rad = deg * PI / 180.0
                        drawLine(
                            Color(0xFFF59E0B),
                            p(12f + 7.2f * cos(rad).toFloat(), 11.5f + 7.2f * sin(rad).toFloat()),
                            p(12f + 9.2f * cos(rad).toFloat(), 11.5f + 9.2f * sin(rad).toFloat()),
                            strokeWidth = 1.8f * u,
                            cap = StrokeCap.Round,
                        )
                    }
                    drawCloud(u, dx = 1.5f, dy = 4f, fill = Color(0xFFE2E8F0), highlight = Color(0xFFF8FAFC), stroke = Color(0xFF94A3B8))
                }
                "cloud-moon" -> {
                    drawCircle(Color(0xFF818CF8), 5f * u, p(11.5f, 10.5f))
                    drawCircle(Color(0xFF312E81).copy(alpha = 0.45f), 3.8f * u, p(13.8f, 8.5f))
                    drawCloud(u, dx = 1.5f, dy = 4f, fill = Color(0xFFCBD5E1), highlight = Color(0xFFE2E8F0), stroke = Color(0xFF94A3B8))
                }
                "cloud", "cloudy" -> {
                    drawCloud(u, dx = 0f, dy = 2f, fill = Color(0xFFCBD5E1), highlight = Color(0xFFF1F5F9), stroke = Color(0xFF94A3B8))
                }
                "cloud-fog" -> {
                    drawCloud(u, dx = 0f, dy = -1f, fill = Color(0xFFCBD5E1), highlight = Color(0xFFF1F5F9), stroke = Color(0xFF94A3B8))
                    drawLine(Color(0xFF94A3B8), p(7f, 23f), p(25f, 23f), 2.1f * u, StrokeCap.Round)
                    drawLine(Color(0xFFCBD5E1), p(10f, 26.8f), p(22f, 26.8f), 2.1f * u, StrokeCap.Round)
                }
                "cloud-drizzle" -> {
                    drawCloud(u, dx = 0f, dy = -1.5f, fill = Color(0xFFCBD5E1), highlight = Color(0xFFF1F5F9), stroke = Color(0xFF94A3B8))
                    for (x in listOf(11.5f, 16.5f, 21.5f)) {
                        drawLine(Color(0xFF38BDF8), p(x, 22.8f), p(x - 1f, 26.5f), 2.1f * u, StrokeCap.Round)
                    }
                }
                "cloud-rain", "cloud-rain-wind" -> {
                    drawCloud(u, dx = 0f, dy = -2f, fill = Color(0xFF94A3B8), highlight = Color(0xFFCBD5E1), stroke = Color(0xFF64748B))
                    val slant = if (canonicalName == "cloud-rain-wind") 2.8f else 1.4f
                    for (x in listOf(11f, 16.2f, 21.4f)) {
                        drawLine(Color(0xFF2563EB), p(x, 22f), p(x - slant, 28f), 2.3f * u, StrokeCap.Round)
                    }
                }
                "cloud-lightning" -> {
                    drawCloud(u, dx = 0f, dy = -2f, fill = Color(0xFF64748B), highlight = Color(0xFF94A3B8), stroke = Color(0xFF475569))
                    val bolt = Path().apply {
                        moveTo(17.8f * u, 18f * u)
                        lineTo(12.2f * u, 24.4f * u)
                        lineTo(16.2f * u, 24.4f * u)
                        lineTo(14.4f * u, 30f * u)
                        lineTo(20.6f * u, 22.4f * u)
                        lineTo(16.6f * u, 22.4f * u)
                        close()
                    }
                    drawPath(bolt, Color(0xFFF59E0B))
                }
                "cloud-snow" -> {
                    drawCloud(u, dx = 0f, dy = -2f, fill = Color(0xFFCBD5E1), highlight = Color(0xFFF8FAFC), stroke = Color(0xFF94A3B8))
                    for ((x, y) in listOf(11f to 24f, 16f to 26.5f, 21f to 24f, 13.5f to 28.5f, 18.5f to 28.5f)) {
                        drawCircle(Color(0xFF38BDF8), 1.6f * u, p(x, y))
                    }
                }
                "sunrise" -> {
                    drawLine(Color(0xFFF59E0B), p(16f, 5f), p(16f, 9f), 2f * u, StrokeCap.Round)
                    drawLine(Color(0xFFF59E0B), p(8.8f, 8.8f), p(11.3f, 11.3f), 2f * u, StrokeCap.Round)
                    drawLine(Color(0xFFF59E0B), p(23.2f, 8.8f), p(20.7f, 11.3f), 2f * u, StrokeCap.Round)
                    drawArc(Color(0xFFF59E0B), 180f, 180f, true, p(9.5f, 14.5f), Size(13f * u, 13f * u))
                    drawArc(Color(0xFFFCD34D), 180f, 180f, true, p(12f, 17f), Size(8f * u, 8f * u))
                    drawLine(Color(0xFF94A3B8), p(4f, 22f), p(28f, 22f), 2f * u, StrokeCap.Round)
                    drawLine(Color(0xFFCBD5E1), p(8f, 26f), p(24f, 26f), 1.8f * u, StrokeCap.Round)
                }
                "sunset" -> {
                    drawArc(Color(0xFFEA580C), 180f, 180f, true, p(9.5f, 14.5f), Size(13f * u, 13f * u))
                    drawArc(Color(0xFFFBBF24), 180f, 180f, true, p(12f, 17f), Size(8f * u, 8f * u))
                    drawLine(Color(0xFF64748B), p(4f, 22f), p(28f, 22f), 2f * u, StrokeCap.Round)
                    drawLine(Color(0xFF38BDF8), p(8f, 26f), p(24f, 26f), 2f * u, StrokeCap.Round)
                }

                // ---------- 2. Status & Achievement (10) ----------
                "trophy" -> {
                    val cup = Path().apply {
                        moveTo(9f * u, 6f * u)
                        lineTo(23f * u, 6f * u)
                        lineTo(21.5f * u, 16f * u)
                        cubicTo(21f * u, 20.5f * u, 11f * u, 20.5f * u, 10.5f * u, 16f * u)
                        close()
                    }
                    drawPath(cup, Brush.verticalGradient(listOf(Color(0xFFFDE047), Color(0xFFF59E0B))))
                    drawArc(Color(0xFFD97706), 90f, 180f, false, p(5f, 8f), Size(6f * u, 7f * u), style = Stroke(2f * u))
                    drawArc(Color(0xFFD97706), 270f, 180f, false, p(21f, 8f), Size(6f * u, 7f * u), style = Stroke(2f * u))
                    drawRect(Color(0xFFD97706), p(14.4f, 19.5f), Size(3.2f * u, 4.5f * u))
                    drawRoundRect(Color(0xFFB45309), p(10f, 24f), Size(12f * u, 3.5f * u), CornerRadius(1.6f * u))
                }
                "award" -> {
                    val leftRibbon = Path().apply {
                        moveTo(12f * u, 18f * u); lineTo(9f * u, 28f * u); lineTo(14f * u, 25.5f * u); lineTo(16f * u, 19f * u); close()
                    }
                    val rightRibbon = Path().apply {
                        moveTo(20f * u, 18f * u); lineTo(23f * u, 28f * u); lineTo(18f * u, 25.5f * u); lineTo(16f * u, 19f * u); close()
                    }
                    drawPath(leftRibbon, Color(0xFFEF4444))
                    drawPath(rightRibbon, Color(0xFFDC2626))
                    drawCircle(Color(0xFFF59E0B), 8f * u, p(16f, 13f))
                    drawCircle(Color(0xFFFDE047), 5.3f * u, p(16f, 13f))
                }
                "crown" -> {
                    val crown = Path().apply {
                        moveTo(5f * u, 23f * u); lineTo(4f * u, 10f * u); lineTo(11f * u, 15f * u)
                        lineTo(16f * u, 7f * u); lineTo(21f * u, 15f * u); lineTo(28f * u, 10f * u)
                        lineTo(27f * u, 23f * u); close()
                    }
                    drawPath(crown, Brush.verticalGradient(listOf(Color(0xFFFDE047), Color(0xFFF59E0B))))
                    drawRoundRect(Color(0xFFD97706), p(5f, 23f), Size(22f * u, 3f * u), CornerRadius(1.2f * u))
                    drawCircle(Color(0xFFEF4444), 1.5f * u, p(16f, 18f))
                    drawCircle(Color(0xFF38BDF8), 1.3f * u, p(10.5f, 19f))
                    drawCircle(Color(0xFF38BDF8), 1.3f * u, p(21.5f, 19f))
                }
                "sparkles" -> {
                    drawFourPointStar(u, 14f, 15f, 9f, Color(0xFFF59E0B))
                    drawFourPointStar(u, 14f, 15f, 5.2f, Color(0xFFFEF08A))
                    drawFourPointStar(u, 24f, 8.5f, 4.2f, Color(0xFF38BDF8))
                    drawFourPointStar(u, 23.5f, 23.5f, 3.2f, Color(0xFFA855F7))
                }
                "star" -> {
                    drawFivePointStar(u, 16f, 16.5f, 11.5f, 5f, Color(0xFFF59E0B))
                    drawFivePointStar(u, 16f, 16.5f, 7.2f, 3.2f, Color(0xFFFDE047))
                }
                "flame" -> {
                    val outer = Path().apply {
                        moveTo(16f * u, 4f * u)
                        cubicTo(22f * u, 10f * u, 26f * u, 15f * u, 25f * u, 21f * u)
                        cubicTo(24f * u, 26.5f * u, 20.5f * u, 28.5f * u, 16f * u, 28.5f * u)
                        cubicTo(11.5f * u, 28.5f * u, 8f * u, 26.5f * u, 7f * u, 21f * u)
                        cubicTo(6f * u, 15.5f * u, 10f * u, 12f * u, 12f * u, 9f * u)
                        cubicTo(12.5f * u, 12f * u, 14f * u, 12.5f * u, 14.5f * u, 10f * u)
                        cubicTo(15f * u, 7.5f * u, 15.5f * u, 5.5f * u, 16f * u, 4f * u)
                        close()
                    }
                    drawPath(outer, Brush.verticalGradient(listOf(Color(0xFFFB923C), Color(0xFFEF4444))))
                    drawCircle(Color(0xFFFDE047), 4.2f * u, p(16f, 22.5f))
                }
                "zap" -> {
                    val bolt = Path().apply {
                        moveTo(18f * u, 3.5f * u); lineTo(7.5f * u, 17.5f * u); lineTo(15.5f * u, 17.5f * u)
                        lineTo(13.5f * u, 28.5f * u); lineTo(24.5f * u, 14.5f * u); lineTo(16.5f * u, 14.5f * u)
                        close()
                    }
                    drawPath(bolt, Brush.verticalGradient(listOf(Color(0xFFFDE047), Color(0xFFF59E0B))))
                }
                "rocket" -> {
                    val body = Path().apply {
                        moveTo(25f * u, 7f * u)
                        cubicTo(19f * u, 7f * u, 13.5f * u, 10.5f * u, 10f * u, 16f * u)
                        lineTo(16f * u, 22f * u)
                        cubicTo(21.5f * u, 18.5f * u, 25f * u, 13f * u, 25f * u, 7f * u)
                        close()
                    }
                    drawPath(body, Brush.linearGradient(listOf(Color(0xFFF8FAFC), Color(0xFFCBD5E1))))
                    val fin1 = Path().apply { moveTo(11f * u, 14f * u); lineTo(6f * u, 15.5f * u); lineTo(9.5f * u, 19f * u); close() }
                    val fin2 = Path().apply { moveTo(18f * u, 21f * u); lineTo(16.5f * u, 26f * u); lineTo(13f * u, 22.5f * u); close() }
                    drawPath(fin1, Color(0xFFEF4444))
                    drawPath(fin2, Color(0xFFEF4444))
                    drawCircle(Color(0xFF38BDF8), 2.5f * u, p(18.5f, 13.5f))
                    drawCircle(Color(0xFFF59E0B), 2.6f * u, p(8f, 24f))
                    drawCircle(Color(0xFFFDE047), 1.4f * u, p(8.6f, 23.4f))
                }
                "target" -> {
                    drawCircle(Color(0xFFEF4444), 11.5f * u, p(16f, 16f))
                    drawCircle(Color(0xFFF8FAFC), 8f * u, p(16f, 16f))
                    drawCircle(Color(0xFFEF4444), 4.6f * u, p(16f, 16f))
                    drawCircle(Color(0xFFFDE047), 1.8f * u, p(16f, 16f))
                }
                "shield-check" -> {
                    val shield = Path().apply {
                        moveTo(16f * u, 4f * u)
                        lineTo(26f * u, 8f * u)
                        lineTo(26f * u, 16f * u)
                        cubicTo(26f * u, 22.5f * u, 21.5f * u, 26.5f * u, 16f * u, 28.5f * u)
                        cubicTo(10.5f * u, 26.5f * u, 6f * u, 22.5f * u, 6f * u, 16f * u)
                        lineTo(6f * u, 8f * u)
                        close()
                    }
                    drawPath(shield, Brush.verticalGradient(listOf(Color(0xFF34D399), Color(0xFF059669))))
                    val chk = Path().apply {
                        moveTo(11.5f * u, 16.5f * u); lineTo(14.8f * u, 19.8f * u); lineTo(21f * u, 13f * u)
                    }
                    drawPath(chk, Color.White, style = Stroke(2.5f * u, cap = StrokeCap.Round, join = StrokeJoin.Round))
                }

                // ---------- 3. Finance & Data (8) ----------
                "coins" -> {
                    drawCircle(Color(0xFFD97706), 7.5f * u, p(19.5f, 18.5f))
                    drawCircle(Color(0xFFFBBF24), 5.5f * u, p(19.5f, 18.5f))
                    drawCircle(Color(0xFFF59E0B), 7.5f * u, p(12.5f, 13.5f))
                    drawCircle(Color(0xFFFDE047), 5.3f * u, p(12.5f, 13.5f))
                }
                "wallet" -> {
                    drawRoundRect(Color(0xFF92400E), p(4f, 8f), Size(22f * u, 17f * u), CornerRadius(3.5f * u))
                    drawRoundRect(Color(0xFFD97706), p(4f, 10f), Size(22f * u, 15f * u), CornerRadius(3f * u))
                    drawRoundRect(Color(0xFFFEF3C7), p(19f, 14.5f), Size(9f * u, 6f * u), CornerRadius(2f * u))
                    drawCircle(Color(0xFF92400E), 1.4f * u, p(22.5f, 17.5f))
                }
                "banknote" -> {
                    drawRoundRect(Color(0xFF10B981), p(3.5f, 8.5f), Size(25f * u, 15f * u), CornerRadius(3f * u))
                    drawRoundRect(Color(0xFF34D399), p(5.5f, 10.5f), Size(21f * u, 11f * u), CornerRadius(2f * u))
                    drawCircle(Color(0xFF047857), 3.6f * u, p(16f, 16f))
                    drawCircle(Color(0xFFA7F3D0), 1.6f * u, p(16f, 16f))
                }
                "trending-up" -> {
                    val line = Path().apply {
                        moveTo(5f * u, 22f * u); lineTo(12.5f * u, 14.5f * u); lineTo(17.5f * u, 19f * u); lineTo(26.5f * u, 9.5f * u)
                    }
                    drawPath(line, Color(0xFF10B981), style = Stroke(3f * u, cap = StrokeCap.Round, join = StrokeJoin.Round))
                    val head = Path().apply {
                        moveTo(20.5f * u, 9.5f * u); lineTo(26.5f * u, 9.5f * u); lineTo(26.5f * u, 15.5f * u)
                    }
                    drawPath(head, Color(0xFF34D399), style = Stroke(3f * u, cap = StrokeCap.Round, join = StrokeJoin.Round))
                }
                "trending-down" -> {
                    val line = Path().apply {
                        moveTo(5f * u, 10f * u); lineTo(12.5f * u, 17.5f * u); lineTo(17.5f * u, 13f * u); lineTo(26.5f * u, 22.5f * u)
                    }
                    drawPath(line, Color(0xFFEF4444), style = Stroke(3f * u, cap = StrokeCap.Round, join = StrokeJoin.Round))
                    val head = Path().apply {
                        moveTo(20.5f * u, 22.5f * u); lineTo(26.5f * u, 22.5f * u); lineTo(26.5f * u, 16.5f * u)
                    }
                    drawPath(head, Color(0xFFF87171), style = Stroke(3f * u, cap = StrokeCap.Round, join = StrokeJoin.Round))
                }
                "pie-chart" -> {
                    drawArc(Color(0xFF3B82F6), 0f, 210f, true, p(5f, 5f), Size(22f * u, 22f * u))
                    drawArc(Color(0xFF10B981), 210f, 70f, true, p(5f, 5f), Size(22f * u, 22f * u))
                    drawArc(Color(0xFFF59E0B), 280f, 80f, true, p(6.2f, 3.8f), Size(22f * u, 22f * u))
                }
                "bar-chart" -> {
                    drawRoundRect(Color(0xFF38BDF8), p(5f, 17f), Size(5.5f * u, 10f * u), CornerRadius(1.5f * u))
                    drawRoundRect(Color(0xFF6366F1), p(13.2f, 10f), Size(5.5f * u, 17f * u), CornerRadius(1.5f * u))
                    drawRoundRect(Color(0xFF10B981), p(21.5f, 6f), Size(5.5f * u, 21f * u), CornerRadius(1.5f * u))
                }
                "gem" -> {
                    val top = Path().apply {
                        moveTo(10f * u, 6f * u); lineTo(22f * u, 6f * u); lineTo(27f * u, 13f * u); lineTo(5f * u, 13f * u); close()
                    }
                    val bottom = Path().apply {
                        moveTo(5f * u, 13f * u); lineTo(27f * u, 13f * u); lineTo(16f * u, 27.5f * u); close()
                    }
                    val facet = Path().apply {
                        moveTo(11f * u, 13f * u); lineTo(21f * u, 13f * u); lineTo(16f * u, 27.5f * u); close()
                    }
                    drawPath(top, Color(0xFF7DD3FC))
                    drawPath(bottom, Color(0xFF0284C7))
                    drawPath(facet, Color(0xFF38BDF8))
                }

                // ---------- 4. Objects, Travel, Tech & Nature (10) ----------
                "compass" -> {
                    drawCircle(Color(0xFF334155), 12f * u, p(16f, 16f))
                    drawCircle(Color(0xFFF1F5F9), 9.6f * u, p(16f, 16f))
                    val north = Path().apply { moveTo(21.5f * u, 10.5f * u); lineTo(14f * u, 14f * u); lineTo(18f * u, 18f * u); close() }
                    val south = Path().apply { moveTo(10.5f * u, 21.5f * u); lineTo(14f * u, 14f * u); lineTo(18f * u, 18f * u); close() }
                    drawPath(north, Color(0xFFEF4444))
                    drawPath(south, Color(0xFF3B82F6))
                    drawCircle(Color(0xFF1E293B), 1.4f * u, p(16f, 16f))
                }
                "globe" -> {
                    drawCircle(Brush.radialGradient(listOf(Color(0xFF38BDF8), Color(0xFF1D4ED8))), 11.5f * u, p(16f, 16f))
                    drawOval(Color(0xFF22C55E), p(9f, 9f), Size(7f * u, 9f * u))
                    drawOval(Color(0xFF4ADE80), p(17.5f, 13f), Size(6.5f * u, 8.5f * u))
                    drawCircle(Color(0xFF93C5FD).copy(alpha = 0.55f), 11.5f * u, p(16f, 16f), style = Stroke(1.2f * u))
                }
                "map-pin" -> {
                    val pin = Path().apply {
                        moveTo(16f * u, 28.5f * u)
                        cubicTo(16f * u, 28.5f * u, 25f * u, 20f * u, 25f * u, 13.5f * u)
                        cubicTo(25f * u, 8.5f * u, 21f * u, 4.5f * u, 16f * u, 4.5f * u)
                        cubicTo(11f * u, 4.5f * u, 7f * u, 8.5f * u, 7f * u, 13.5f * u)
                        cubicTo(7f * u, 20f * u, 16f * u, 28.5f * u, 16f * u, 28.5f * u)
                        close()
                    }
                    drawPath(pin, Brush.verticalGradient(listOf(Color(0xFFF87171), Color(0xFFDC2626))))
                    drawCircle(Color.White, 3.6f * u, p(16f, 13.5f))
                }
                "watch" -> {
                    drawRoundRect(Color(0xFF475569), p(12f, 3.5f), Size(8f * u, 25f * u), CornerRadius(2f * u))
                    drawCircle(Color(0xFF94A3B8), 8.2f * u, p(16f, 16f))
                    drawCircle(Color(0xFFF8FAFC), 6.5f * u, p(16f, 16f))
                    drawLine(Color(0xFF1E293B), p(16f, 16f), p(16f, 11.5f), 1.6f * u, StrokeCap.Round)
                    drawLine(Color(0xFF3B82F6), p(16f, 16f), p(19.5f, 17.5f), 1.5f * u, StrokeCap.Round)
                }
                "clock" -> {
                    drawCircle(Color(0xFF3B82F6), 11.8f * u, p(16f, 16f))
                    drawCircle(Color(0xFFF8FAFC), 9.6f * u, p(16f, 16f))
                    drawLine(Color(0xFF1E293B), p(16f, 16f), p(16f, 9.5f), 2f * u, StrokeCap.Round)
                    drawLine(Color(0xFFEF4444), p(16f, 16f), p(21f, 18f), 1.8f * u, StrokeCap.Round)
                    drawCircle(Color(0xFF1E293B), 1.5f * u, p(16f, 16f))
                }
                "calendar" -> {
                    drawRoundRect(Color(0xFFF1F5F9), p(5f, 7f), Size(22f * u, 20f * u), CornerRadius(3f * u))
                    drawRoundRect(Color(0xFFEF4444), p(5f, 7f), Size(22f * u, 6.5f * u), CornerRadius(3f * u))
                    drawRect(Color(0xFFEF4444), p(5f, 10.5f), Size(22f * u, 3f * u))
                    drawLine(Color(0xFF64748B), p(11f, 4.5f), p(11f, 9f), 2.2f * u, StrokeCap.Round)
                    drawLine(Color(0xFF64748B), p(21f, 4.5f), p(21f, 9f), 2.2f * u, StrokeCap.Round)
                    for (r in 0..1) for (c in 0..2) {
                        val color = if (r == 0 && c == 1) Color(0xFF3B82F6) else Color(0xFF94A3B8)
                        drawRoundRect(color, p(9f + c * 5.2f, 16.5f + r * 4.5f), Size(3.2f * u, 2.8f * u), CornerRadius(0.7f * u))
                    }
                }
                "cpu" -> {
                    for (t in listOf(11f, 16f, 21f)) {
                        drawLine(Color(0xFFF59E0B), p(t, 4f), p(t, 8f), 1.8f * u, StrokeCap.Round)
                        drawLine(Color(0xFFF59E0B), p(t, 24f), p(t, 28f), 1.8f * u, StrokeCap.Round)
                        drawLine(Color(0xFFF59E0B), p(4f, t), p(8f, t), 1.8f * u, StrokeCap.Round)
                        drawLine(Color(0xFFF59E0B), p(24f, t), p(28f, t), 1.8f * u, StrokeCap.Round)
                    }
                    drawRoundRect(Color(0xFF334155), p(8f, 8f), Size(16f * u, 16f * u), CornerRadius(2.8f * u))
                    drawRoundRect(Color(0xFF38BDF8), p(12f, 12f), Size(8f * u, 8f * u), CornerRadius(1.5f * u))
                }
                "battery-charging" -> {
                    drawRoundRect(Color(0xFF475569), p(3.5f, 9.5f), Size(22.5f * u, 13f * u), CornerRadius(2.8f * u))
                    drawRoundRect(Color(0xFF94A3B8), p(26.5f, 13f), Size(2.2f * u, 6f * u), CornerRadius(1f * u))
                    drawRoundRect(Color(0xFF22C55E), p(5.5f, 11.5f), Size(18.5f * u, 9f * u), CornerRadius(1.6f * u))
                    val b = Path().apply {
                        moveTo(16f * u, 11.5f * u); lineTo(12f * u, 16.5f * u); lineTo(15.2f * u, 16.5f * u)
                        lineTo(14f * u, 20.5f * u); lineTo(18.5f * u, 15.2f * u); lineTo(15.4f * u, 15.2f * u); close()
                    }
                    drawPath(b, Color(0xFFFEF08A))
                }
                "leaf" -> {
                    val leaf = Path().apply {
                        moveTo(26f * u, 6f * u)
                        cubicTo(15f * u, 6f * u, 7f * u, 12f * u, 7f * u, 23f * u)
                        cubicTo(18f * u, 23f * u, 26f * u, 17f * u, 26f * u, 6f * u)
                        close()
                    }
                    drawPath(leaf, Brush.linearGradient(listOf(Color(0xFF4ADE80), Color(0xFF15803D))))
                    drawLine(Color(0xFFDCFCE7), p(6f, 26f), p(20f, 12f), 1.8f * u, StrokeCap.Round)
                }
                "droplets" -> {
                    drawDrop(u, 12f, 15f, 6.2f, Color(0xFF38BDF8), Color(0xFF0284C7))
                    drawDrop(u, 21.5f, 20.5f, 4.4f, Color(0xFF7DD3FC), Color(0xFF0EA5E9))
                }

                // ---------- 5. Alerts, Knowledge & Docs (8) ----------
                "circle-check" -> {
                    drawCircle(Brush.verticalGradient(listOf(Color(0xFF34D399), Color(0xFF059669))), 11.5f * u, p(16f, 16f))
                    val chk = Path().apply {
                        moveTo(10.8f * u, 16.3f * u); lineTo(14.5f * u, 20f * u); lineTo(21.5f * u, 12.2f * u)
                    }
                    drawPath(chk, Color.White, style = Stroke(2.6f * u, cap = StrokeCap.Round, join = StrokeJoin.Round))
                }
                "triangle-alert" -> {
                    val tri = Path().apply {
                        moveTo(16f * u, 5f * u); lineTo(28f * u, 26f * u); lineTo(4f * u, 26f * u); close()
                    }
                    drawPath(tri, Brush.verticalGradient(listOf(Color(0xFFFBBF24), Color(0xFFD97706))))
                    drawLine(Color(0xFF1E1B18), p(16f, 12f), p(16f, 19f), 2.4f * u, StrokeCap.Round)
                    drawCircle(Color(0xFF1E1B18), 1.5f * u, p(16f, 22.8f))
                }
                "circle-x" -> {
                    drawCircle(Brush.verticalGradient(listOf(Color(0xFFF87171), Color(0xFFDC2626))), 11.5f * u, p(16f, 16f))
                    drawLine(Color.White, p(11.5f, 11.5f), p(20.5f, 20.5f), 2.6f * u, StrokeCap.Round)
                    drawLine(Color.White, p(20.5f, 11.5f), p(11.5f, 20.5f), 2.6f * u, StrokeCap.Round)
                }
                "info" -> {
                    drawCircle(Brush.verticalGradient(listOf(Color(0xFF60A5FA), Color(0xFF2563EB))), 11.5f * u, p(16f, 16f))
                    drawCircle(Color.White, 1.5f * u, p(16f, 11f))
                    drawLine(Color.White, p(16f, 14.8f), p(16f, 21.8f), 2.5f * u, StrokeCap.Round)
                }
                "lightbulb" -> {
                    drawCircle(Brush.radialGradient(listOf(Color(0xFFFEF08A), Color(0xFFF59E0B))), 7.8f * u, p(16f, 13f))
                    drawRoundRect(Color(0xFF94A3B8), p(12.2f, 21.5f), Size(7.6f * u, 3.2f * u), CornerRadius(1.2f * u))
                    drawRoundRect(Color(0xFF64748B), p(13.2f, 25f), Size(5.6f * u, 2.4f * u), CornerRadius(1.2f * u))
                }
                "book-open" -> {
                    val left = Path().apply {
                        moveTo(4.5f * u, 8f * u); lineTo(15.5f * u, 10f * u); lineTo(15.5f * u, 24.5f * u); lineTo(4.5f * u, 22.5f * u); close()
                    }
                    val right = Path().apply {
                        moveTo(27.5f * u, 8f * u); lineTo(16.5f * u, 10f * u); lineTo(16.5f * u, 24.5f * u); lineTo(27.5f * u, 22.5f * u); close()
                    }
                    drawPath(left, Color(0xFF3B82F6))
                    drawPath(right, Color(0xFF60A5FA))
                    drawLine(Color(0xFFE0F2FE), p(7f, 13f), p(13f, 14f), 1.4f * u, StrokeCap.Round)
                    drawLine(Color(0xFFE0F2FE), p(19f, 14f), p(25f, 13f), 1.4f * u, StrokeCap.Round)
                }
                "file-text" -> {
                    val doc = Path().apply {
                        moveTo(7f * u, 4.5f * u); lineTo(19f * u, 4.5f * u); lineTo(25f * u, 10.5f * u)
                        lineTo(25f * u, 27.5f * u); lineTo(7f * u, 27.5f * u); close()
                    }
                    drawPath(doc, Color(0xFFE2E8F0))
                    val fold = Path().apply { moveTo(19f * u, 4.5f * u); lineTo(25f * u, 10.5f * u); lineTo(19f * u, 10.5f * u); close() }
                    drawPath(fold, Color(0xFF94A3B8))
                    drawLine(Color(0xFF3B82F6), p(10.5f, 15f), p(21.5f, 15f), 2f * u, StrokeCap.Round)
                    drawLine(Color(0xFF64748B), p(10.5f, 19.5f), p(21.5f, 19.5f), 2f * u, StrokeCap.Round)
                    drawLine(Color(0xFF94A3B8), p(10.5f, 23.5f), p(17.5f, 23.5f), 2f * u, StrokeCap.Round)
                }
                "heart" -> {
                    val heart = Path().apply {
                        moveTo(16f * u, 26.5f * u)
                        cubicTo(7f * u, 20.5f * u, 4.5f * u, 15.5f * u, 4.5f * u, 11.5f * u)
                        cubicTo(4.5f * u, 7.8f * u, 7.5f * u, 5.5f * u, 10.8f * u, 5.5f * u)
                        cubicTo(13.2f * u, 5.5f * u, 15f * u, 6.8f * u, 16f * u, 8.6f * u)
                        cubicTo(17f * u, 6.8f * u, 18.8f * u, 5.5f * u, 21.2f * u, 5.5f * u)
                        cubicTo(24.5f * u, 5.5f * u, 27.5f * u, 7.8f * u, 27.5f * u, 11.5f * u)
                        cubicTo(27.5f * u, 15.5f * u, 25f * u, 20.5f * u, 16f * u, 26.5f * u)
                        close()
                    }
                    drawPath(heart, Brush.verticalGradient(listOf(Color(0xFFFB7185), Color(0xFFE11D48))))
                }
            }
        }
    }

    private fun DrawScope.drawCloud(u: Float, dx: Float, dy: Float, fill: Color, highlight: Color, stroke: Color) {
        val base = Path().apply {
            addRoundRect(
                androidx.compose.ui.geometry.RoundRect(
                    left = (6.5f + dx) * u,
                    top = (14f + dy) * u,
                    right = (25.5f + dx) * u,
                    bottom = (21.5f + dy) * u,
                    cornerRadius = CornerRadius(4f * u),
                )
            )
            addOval(Rect(Offset((8.5f + dx) * u, (9.5f + dy) * u), Size(9.5f * u, 9.5f * u)))
            addOval(Rect(Offset((15f + dx) * u, (11f + dy) * u), Size(8.5f * u, 8.5f * u)))
        }
        drawPath(base, fill)
        drawCircle(highlight, 3.6f * u, Offset((13.2f + dx) * u, (14f + dy) * u))
        drawRoundRect(
            highlight,
            Offset((8.5f + dx) * u, (15.5f + dy) * u),
            Size(15f * u, 4.5f * u),
            CornerRadius(2.4f * u),
        )
        drawPath(base, stroke.copy(alpha = 0.45f), style = Stroke(0.9f * u))
    }

    private fun DrawScope.drawFourPointStar(u: Float, cx: Float, cy: Float, r: Float, color: Color) {
        val k = r * 0.28f
        val path = Path().apply {
            moveTo(cx * u, (cy - r) * u)
            quadraticTo((cx + k) * u, (cy - k) * u, (cx + r) * u, cy * u)
            quadraticTo((cx + k) * u, (cy + k) * u, cx * u, (cy + r) * u)
            quadraticTo((cx - k) * u, (cy + k) * u, (cx - r) * u, cy * u)
            quadraticTo((cx - k) * u, (cy - k) * u, cx * u, (cy - r) * u)
            close()
        }
        drawPath(path, color)
    }

    private fun DrawScope.drawFivePointStar(u: Float, cx: Float, cy: Float, outerR: Float, innerR: Float, color: Color) {
        val path = Path()
        for (i in 0 until 10) {
            val angle = (-90.0 + i * 36.0) * PI / 180.0
            val rad = if (i % 2 == 0) outerR else innerR
            val x = (cx + rad * cos(angle).toFloat()) * u
            val y = (cy + rad * sin(angle).toFloat()) * u
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        path.close()
        drawPath(path, color)
    }

    private fun DrawScope.drawDrop(u: Float, cx: Float, cy: Float, r: Float, light: Color, dark: Color) {
        val path = Path().apply {
            moveTo(cx * u, (cy - r * 1.45f) * u)
            cubicTo((cx + r) * u, (cy - r * 0.1f) * u, (cx + r) * u, (cy + r * 0.9f) * u, cx * u, (cy + r) * u)
            cubicTo((cx - r) * u, (cy + r * 0.9f) * u, (cx - r) * u, (cy - r * 0.1f) * u, cx * u, (cy - r * 1.45f) * u)
            close()
        }
        drawPath(path, Brush.verticalGradient(listOf(light, dark)))
    }
}
