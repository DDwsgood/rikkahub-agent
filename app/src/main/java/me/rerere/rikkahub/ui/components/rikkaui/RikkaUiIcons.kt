package me.rerere.rikkahub.ui.components.rikkaui

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.composables.icons.lucide.*
import java.util.concurrent.ConcurrentHashMap

/**
 * Icon registry combining:
 * 1. 50 handcrafted offline multi-color Compose vector icons ([RikkaUiColorIcons]).
 * 2. 180 R8-safe static `Lucide.*` monochrome icons.
 * 3. Cached reflective lookup over all 1,521 `com.composables.icons.lucide.*` icons.
 * 4. Alias normalization (`lucide:sun`, `SunIcon`, `partly-cloudy`) and keyword-root fallback.
 */
internal object RikkaUiIcons {
    private val ICON_ALIASES: Map<String, String> = mapOf(
        "sunny" to "sun",
        "clear" to "sun",
        "clear-day" to "sun",
        "clear-night" to "moon",
        "partly-cloudy" to "cloud-sun",
        "partly-sunny" to "cloud-sun",
        "mostly-sunny" to "cloud-sun",
        "mostly-cloudy" to "cloudy",
        "overcast" to "cloudy",
        "fog" to "cloud-fog",
        "foggy" to "cloud-fog",
        "mist" to "cloud-fog",
        "haze" to "cloud-fog",
        "drizzle" to "cloud-drizzle",
        "light-rain" to "cloud-drizzle",
        "rain" to "cloud-rain",
        "rainy" to "cloud-rain",
        "showers" to "cloud-rain",
        "heavy-rain" to "cloud-rain-wind",
        "storm" to "cloud-lightning",
        "thunderstorm" to "cloud-lightning",
        "lightning" to "cloud-lightning",
        "snow" to "cloud-snow",
        "snowy" to "cloud-snow",
        "windy" to "wind",
        "temperature" to "thermometer",
        "temp" to "thermometer",
        "humidity" to "droplets",
        "check-circle" to "circle-check",
        "check-circle-2" to "circle-check",
        "alert-triangle" to "triangle-alert",
        "warning" to "triangle-alert",
        "alert-circle" to "circle-alert",
        "x-circle" to "circle-x",
        "info-circle" to "info",
        "wristwatch" to "watch",
        "home" to "house",
        "unlock" to "lock-open",
        "check-square" to "square-check",
        "bar-chart-2" to "bar-chart",
        "bar-chart-3" to "bar-chart",
        "chart-bar" to "bar-chart",
        "chart-column" to "bar-chart",
        "chart-pie" to "pie-chart",
        "medal" to "award",
    )

    private val KEYWORD_FALLBACK: Map<String, String> = mapOf(
        "rain" to "cloud-rain",
        "shower" to "cloud-rain",
        "drizzle" to "cloud-drizzle",
        "snow" to "cloud-snow",
        "storm" to "cloud-lightning",
        "thunder" to "cloud-lightning",
        "fog" to "cloud-fog",
        "mist" to "cloud-fog",
        "haze" to "cloud-fog",
        "sunny" to "sun",
        "sun" to "sun",
        "cloud" to "cloud",
        "wind" to "wind",
        "temp" to "thermometer",
        "chart" to "chart-line",
        "graph" to "chart-line",
        "warn" to "triangle-alert",
        "alert" to "triangle-alert",
        "error" to "circle-alert",
        "success" to "circle-check",
        "check" to "circle-check",
    )

    private val MISS_SENTINEL = Any()
    private val reflectionCache = ConcurrentHashMap<String, Any>()

    /** Normalizes `lucide:sun`, `SunIcon`, `arrowUp`, `partly_cloudy` to canonical kebab-case. */
    fun normalizeName(raw: String?): String? {
        val input = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val stripped = input
            .replace(Regex("""^[a-z0-9_-]+:""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""Icon$"""), "")
            .replace(Regex("""([a-z0-9])([A-Z])"""), "$1-$2")
            .replace(Regex("""[_\s]+"""), "-")
            .lowercase()
        return ICON_ALIASES[stripped] ?: stripped
    }

    fun resolveSizeDp(sizeProp: Any?): Dp = when (sizeProp?.toString()?.trim()?.lowercase()) {
        "xs" -> 12.dp
        "sm" -> 14.dp
        "md", null, "" -> 16.dp
        "lg" -> 22.dp
        "xl" -> 26.dp
        "2xl" -> 34.dp
        "3xl" -> 42.dp
        else -> parseFiniteStyleFloat(sizeProp)?.coerceIn(10f, 64f)?.dp ?: 16.dp
    }

    /** Direct R8-safe static lookup for ~180 high-frequency Lucide icons. */
    private fun staticLucide(name: String): ImageVector? = when (name) {
        "sun" -> Lucide.Sun
        "moon" -> Lucide.Moon
        "cloud-sun" -> Lucide.CloudSun
        "cloud-moon" -> Lucide.CloudMoon
        "cloud" -> Lucide.Cloud
        "cloudy" -> Lucide.Cloudy
        "cloud-fog" -> Lucide.CloudFog
        "cloud-drizzle" -> Lucide.CloudDrizzle
        "cloud-rain" -> Lucide.CloudRain
        "cloud-rain-wind" -> Lucide.CloudRainWind
        "cloud-lightning" -> Lucide.CloudLightning
        "cloud-snow" -> Lucide.CloudSnow
        "sunrise" -> Lucide.Sunrise
        "sunset" -> Lucide.Sunset
        "wind" -> Lucide.Wind
        "droplets" -> Lucide.Droplets
        "thermometer" -> Lucide.Thermometer
        "umbrella" -> Lucide.Umbrella
        "compass" -> Lucide.Compass
        "ruler" -> Lucide.Ruler
        "watch" -> Lucide.Watch
        "clock" -> Lucide.Clock
        "gauge" -> Lucide.Gauge
        "globe" -> Lucide.Globe
        "scale" -> Lucide.Scale
        "sparkles" -> Lucide.Sparkles
        "trophy" -> Lucide.Trophy
        "award" -> Lucide.Award
        "crown" -> Lucide.Crown
        "star" -> Lucide.Star
        "flame" -> Lucide.Flame
        "zap" -> Lucide.Zap
        "rocket" -> Lucide.Rocket
        "target" -> Lucide.Target
        "shield" -> Lucide.Shield
        "shield-check" -> Lucide.ShieldCheck
        "circle-check" -> Lucide.CircleCheck
        "triangle-alert" -> Lucide.TriangleAlert
        "circle-x" -> Lucide.CircleX
        "circle-alert" -> Lucide.CircleAlert
        "info" -> Lucide.Info
        "lightbulb" -> Lucide.Lightbulb
        "book-open" -> Lucide.BookOpen
        "file-text" -> Lucide.FileText
        "file-code" -> Lucide.FileCode
        "file-diff" -> Lucide.FileDiff
        "heart" -> Lucide.Heart
        "map-pin" -> Lucide.MapPin
        "calendar" -> Lucide.Calendar
        "timer" -> Lucide.Timer
        "hourglass" -> Lucide.Hourglass
        "arrow-right" -> Lucide.ArrowRight
        "arrow-left" -> Lucide.ArrowLeft
        "arrow-up" -> Lucide.ArrowUp
        "arrow-down" -> Lucide.ArrowDown
        "arrow-up-right" -> Lucide.ArrowUpRight
        "chevron-right" -> Lucide.ChevronRight
        "chevron-left" -> Lucide.ChevronLeft
        "chevron-down" -> Lucide.ChevronDown
        "chevron-up" -> Lucide.ChevronUp
        "chevrons-up-down" -> Lucide.ChevronsUpDown
        "check" -> Lucide.Check
        "x" -> Lucide.X
        "plus" -> Lucide.Plus
        "minus" -> Lucide.Minus
        "rotate-ccw" -> Lucide.RotateCcw
        "rotate-cw" -> Lucide.RotateCw
        "refresh-cw" -> Lucide.RefreshCw
        "play" -> Lucide.Play
        "pause" -> Lucide.Pause
        "fast-forward" -> Lucide.FastForward
        "layers" -> Lucide.Layers
        "cpu" -> Lucide.Cpu
        "activity" -> Lucide.Activity
        "trending-up" -> Lucide.TrendingUp
        "trending-down" -> Lucide.TrendingDown
        "bar-chart", "chart-bar" -> Lucide.ChartBar
        "chart-column" -> Lucide.ChartColumn
        "chart-line" -> Lucide.ChartLine
        "pie-chart", "chart-pie" -> Lucide.ChartPie
        "coins" -> Lucide.Coins
        "wallet" -> Lucide.Wallet
        "banknote" -> Lucide.Banknote
        "gem" -> Lucide.Gem
        "dollar-sign" -> Lucide.DollarSign
        "search" -> Lucide.Search
        "settings" -> Lucide.Settings
        "sliders-horizontal" -> Lucide.SlidersHorizontal
        "filter" -> Lucide.Filter
        "tag" -> Lucide.Tag
        "hash" -> Lucide.Hash
        "key" -> Lucide.Key
        "lock" -> Lucide.Lock
        "lock-open" -> Lucide.LockOpen
        "link" -> Lucide.Link
        "external-link" -> Lucide.ExternalLink
        "copy" -> Lucide.Copy
        "download" -> Lucide.Download
        "upload" -> Lucide.Upload
        "share-2" -> Lucide.Share2
        "eye" -> Lucide.Eye
        "eye-off" -> Lucide.EyeOff
        "bell" -> Lucide.Bell
        "mail" -> Lucide.Mail
        "send" -> Lucide.Send
        "user" -> Lucide.User
        "users" -> Lucide.Users
        "house" -> Lucide.House
        "building" -> Lucide.Building
        "car" -> Lucide.Car
        "plane" -> Lucide.Plane
        "train-front" -> Lucide.TrainFront
        "ship" -> Lucide.Ship
        "bike" -> Lucide.Bike
        "footprints" -> Lucide.Footprints
        "navigation" -> Lucide.Navigation
        "flag" -> Lucide.Flag
        "bookmark" -> Lucide.Bookmark
        "pin" -> Lucide.Pin
        "leaf" -> Lucide.Leaf
        "trees" -> Lucide.Trees
        "mountain" -> Lucide.Mountain
        "waves" -> Lucide.Waves
        "snowflake" -> Lucide.Snowflake
        "music" -> Lucide.Music
        "volume-2" -> Lucide.Volume2
        "camera" -> Lucide.Camera
        "image" -> Lucide.Image
        "video" -> Lucide.Video
        "mic" -> Lucide.Mic
        "headphones" -> Lucide.Headphones
        "phone" -> Lucide.Phone
        "smartphone" -> Lucide.Smartphone
        "laptop" -> Lucide.Laptop
        "monitor" -> Lucide.Monitor
        "terminal" -> Lucide.Terminal
        "code" -> Lucide.Code
        "braces" -> Lucide.Braces
        "database" -> Lucide.Database
        "server" -> Lucide.Server
        "wifi" -> Lucide.Wifi
        "battery-charging" -> Lucide.BatteryCharging
        "bluetooth" -> Lucide.Bluetooth
        "utensils" -> Lucide.Utensils
        "coffee" -> Lucide.Coffee
        "cookie" -> Lucide.Cookie
        "wheat" -> Lucide.Wheat
        "apple" -> Lucide.Apple
        "shopping-cart" -> Lucide.ShoppingCart
        "shopping-bag" -> Lucide.ShoppingBag
        "credit-card" -> Lucide.CreditCard
        "package" -> Lucide.Package
        "gift" -> Lucide.Gift
        "briefcase" -> Lucide.Briefcase
        "graduation-cap" -> Lucide.GraduationCap
        "flask-conical" -> Lucide.FlaskConical
        "microscope" -> Lucide.Microscope
        "orbit" -> Lucide.Orbit
        "atom" -> Lucide.Atom
        "dna" -> Lucide.Dna
        "stethoscope" -> Lucide.Stethoscope
        "pill" -> Lucide.Pill
        "dumbbell" -> Lucide.Dumbbell
        "mouse-pointer-click" -> Lucide.MousePointerClick
        "hand" -> Lucide.Hand
        "crosshair" -> Lucide.Crosshair
        "git-branch" -> Lucide.GitBranch
        "network" -> Lucide.Network
        "grid-3x3" -> Lucide.Grid3x3
        "table" -> Lucide.Table
        "list" -> Lucide.List
        "square-check" -> Lucide.SquareCheck
        "toggle-left" -> Lucide.ToggleLeft
        "wrench" -> Lucide.Wrench
        "hammer" -> Lucide.Hammer
        "palette" -> Lucide.Palette
        "pen" -> Lucide.Pen
        "trash-2" -> Lucide.Trash2
        "folder" -> Lucide.Folder
        "clipboard-list" -> Lucide.ClipboardList
        "circle-dot" -> Lucide.CircleDot
        else -> null
    }

    private fun reflectLucide(kebabName: String): ImageVector? {
        reflectionCache[kebabName]?.let { cached ->
            return cached as? ImageVector
        }
        val pascal = kebabName.split('-').filter { it.isNotEmpty() }.joinToString("") { part ->
            part.replaceFirstChar { it.uppercaseChar() }
        }
        val vec = runCatching {
            val clazz = Class.forName("com.composables.icons.lucide.${pascal}Kt")
            val method = clazz.getDeclaredMethod("get$pascal", Lucide::class.java)
            method.invoke(null, Lucide) as? ImageVector
        }.getOrNull()
        reflectionCache[kebabName] = vec ?: MISS_SENTINEL
        return vec
    }

    fun resolveLucideVector(rawName: String?): ImageVector? {
        val canonical = normalizeName(rawName) ?: return null
        staticLucide(canonical)?.let { return it }
        reflectLucide(canonical)?.let { return it }
        // Keyword-root graceful fallback
        val parts = canonical.split('-').filter { it.length >= 3 }
        for (part in parts) {
            KEYWORD_FALLBACK[part]?.let { mapped ->
                staticLucide(mapped)?.let { return it }
            }
        }
        for (part in parts) {
            staticLucide(part)?.let { return it }
            reflectLucide(part)?.let { return it }
        }
        return null
    }

    @Composable
    fun RikkaIcon(
        name: String?,
        size: Dp = 16.dp,
        tint: Color? = null,
        variant: String = "auto",
        contentDescription: String? = null,
        modifier: Modifier = Modifier,
    ) {
        val canonical = normalizeName(name)
        if (canonical == null) {
            Spacer(modifier = modifier.size(size))
            return
        }
        val wantsColor = variant.equals("color", ignoreCase = true) ||
            (variant.equals("auto", ignoreCase = true) && size >= 20.dp && tint == null)
        if (wantsColor && RikkaUiColorIcons.hasColorIcon(canonical)) {
            RikkaUiColorIcons.ColorIcon(canonicalName = canonical, size = size, modifier = modifier)
            return
        }
        val vector = resolveLucideVector(canonical)
        if (vector != null) {
            Icon(
                imageVector = vector,
                contentDescription = contentDescription,
                tint = tint ?: LocalContentColor.current,
                modifier = modifier.size(size),
            )
        } else if (RikkaUiColorIcons.hasColorIcon(canonical)) {
            RikkaUiColorIcons.ColorIcon(canonicalName = canonical, size = size, modifier = modifier)
        } else {
            Icon(
                imageVector = Lucide.CirclePlus,
                contentDescription = contentDescription,
                tint = (tint ?: LocalContentColor.current).copy(alpha = 0.72f),
                modifier = modifier.size(size),
            )
        }
    }
}
