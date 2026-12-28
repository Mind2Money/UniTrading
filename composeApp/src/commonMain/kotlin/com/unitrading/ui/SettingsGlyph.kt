package com.unitrading.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.unit.dp

/** The same 24-unit strokes are used on each platform. Icon supplies the theme tint. */
internal fun outline(name: String, path: String, width: Float = 1.7f) = ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f)
        .addPath(pathData = PathParser().parsePathString(path).toNodes(), stroke = SolidColor(Color.Black),
            strokeLineWidth = width, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round)
        .build()

internal object SettingsGlyph {
    val theme = outline("theme", "M12 2a10 10 0 1 0 0 20 10 10 0 1 0 0-20M12 2v20 M15 5v14 M18 7v10")
    val language = outline("language", "M3 4h10M8 2v2M5 7q1 5 7 8M11 4q-1 7-9 12M12 21l5-13 5 13M14 17h6")
    val font = outline("font", "M2 7V4h12v3M8 4v16M5 20h6M14 13v-2h8v2M18 11v9M16 20h4")
    val layout = outline("layout", "M10 20H4a1 1 0 0 1-1-1V5a1 1 0 0 1 1-1h15a1 1 0 0 1 1 1v5M3 9h17M9 9v11M13 17l3 3 6-7")
    val session = outline("session", "M10 20H3V5H21V10M7 2.5V7M17 2.5V7M3 9.5H21M22 17A5 5 0 1 1 12 17A5 5 0 1 1 22 17M17 14.5V17L19 18")
    val sample = outline("sample", "M3 9V4h5M16 4h5v5M3 15v5h5M16 20h5v-5M7 7h4v4H7zM14 7h3v3h-3zM7 14h3v3H7zM14 14h3v3h-3z")
    val timezone = outline("timezone", "M12 2a10 10 0 0 0 0 20M12 2a10 10 0 0 1 10 10M12 2C6 7 6 17 12 22M12 2q4 4 4 8M2 12h9M4 6h16M4 18h5M18 12a5 5 0 1 0 .01 0M18 14v3l2 1")
    val candles = outline("candles", "M6 3v4m0 9v5M3 7h6v9H3zM17 3v2M17 13v5M14 5h6v8h-6zM15 7h4M15 9h4M15 11h4")
    val template = outline("template", "M3 3H16V16H3ZM3 8H16M8 8V16M8 20.5H20.5V8")
    val label = outline("label", "M2 7h7l5 5-5 5H2zM6 12h.5M15 12h7M16 7h5M16 17h5")
    val watermark = outline("watermark", "M2 9V4h5M17 4h5v5M2 15v5h5M17 20h5v-5M7 16l3-8 3 8M8 13h4M15 10v6M15 13a2.5 2.5 0 1 1 0 .01")
    val history = outline("history", "M5 20V9M2 12l3-3 3 3M19 4v11M16 12l3 3 3-3M9 18l2-2m2-3 2-2")
    val divider = outline("divider", "M12 2v3m0 4v2m0 4v2m0 3v2M2 6h5v11H2zM17 9h5v10h-5zM4.5 4v2m0 11v3M19.5 5v4m0 10v2")
    val cache = outline("cache", "M3 6C3 2 21 2 21 6S3 10 3 6M3 6v12c0 4 18 4 18 0V6M3 12c0 4 18 4 18 0")
    val replay = outline("replay", "M4 9a9 9 0 1 1 0 6M4 4v5h5M10 8v8l6-4z")
    val pine = outline("pine", "M7 6l-5 6 5 6m10-12 5 6-5 6M14 3l-4 18")
    val shelf = outline("shelf", "M3 4h4v16H3zM10 4v16M13 5l4-1 4 15-4 1zM3 9h4")
    val group = outline("group", "M10 4a4 4 0 1 0 .01 0M2 21a8 7 0 0 1 16 0M17 5a3.5 3.5 0 0 1 0 7M19 15q3 1 3 5")
    val upload = outline("upload", "M12 16V3m-5 5 5-5 5 5M4 14v6h16v-6")
    val access = outline("access", "M5 10h14v11H5zM8 10V7a4 4 0 0 1 8 0v3M12 14v3")
    val world = outline("world", "M12 2a10 10 0 1 0 .01 0M2 12h20M12 2q-9 10 0 20 9-10 0-20")
    val key = outline("key", "M12 13a5.5 5.5 0 1 0-1.5 3L20 6l-2-2 2-2 2 2M6 17h.1")
}
