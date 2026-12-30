package com.unitrading.chart.drawing

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.unit.dp

/**
 * Line diagrams of the drawing tools on a 28-unit grid. Material Icons has no glyphs for pitchforks, Fibonacci fans or Elliott
 * waves, so these are the one exception to the icons-from-AppIcons rule; each one is a sketch of what the tool draws.
 */
internal object DrawingIcons {
    private fun dot(x: Float, y: Float, r: Float = 1.7f) = "M${x - r} ${y}a$r $r 0 1 0 ${2 * r} 0a$r $r 0 1 0 ${-2 * r} 0"
    private fun ring(x: Float, y: Float, r: Float) = dot(x, y, r)
    private fun zig(vararg xy: Int) = "M" + xy.toList().chunked(2).joinToString("L") { (x, y) -> "$x $y" }
    private fun dots(vararg xy: Int) = xy.toList().chunked(2).joinToString("") { (x, y) -> dot(x.toFloat(), y.toFloat()) }

    private fun icon(name: String, vararg paths: String): ImageVector = ImageVector.Builder(name, 28.dp, 28.dp, 28f, 28f).apply {
        paths.forEach { path ->
            addPath(addPathNodes(path), stroke = SolidColor(Color.Black), strokeLineWidth = 1.65f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round)
        }
    }.build()

    private val cache = HashMap<String, ImageVector>()
    private fun cached(name: String, vararg paths: String) = cache.getOrPut(name) { icon(name, *paths) }

    val Cross get() = cached("cross", "M14 3V9M14 19V25M3 14H9M19 14H25", ring(14f, 14f, 2.5f))
    val Dot get() = cached("dot", ring(14f, 14f, 3f))
    val ArrowCursor get() = cached("arrowCursor", "M6 4L23 14L16 15.5L13 23Z")
    val Demonstration get() = cached("demo", "M6 22L8 17L18 7L21 10L11 20ZM16 9L19 12", "M14 23C17 21 19 25 23 22")
    val Eraser get() = cached("eraser", "M8 20L16 8L23 13L15 24H9ZM12 14L19 19")
    val Smile get() = cached("smile", ring(14f, 14f, 10f), "M10.5 11.3V12M17.5 11.3V12M10 16.5Q14 21 18 16.5")
    val Measure get() = cached("measure", "M4 18L18 4Q19 3 20 4L24 8Q25 9 24 10L10 24Q9 25 8 24L4 20Q3 19 4 18ZM8 14L10 16M12 10L15 13M16 6L18 8")
    val Magnet get() = cached("magnet", "M5.5 5H11V15A3 3 0 0 0 17 15V5H22.5V15A8.5 8.5 0 0 1 5.5 15ZM6 10H11M17 10H22")
    // One stroke followed by the next. Leave the tip clear of the return arrow at small sizes.
    val KeepDrawing get() = cached("keep", "M4 19L5.2 14.2L16 3.4Q17 2.4 18 3.4L20.6 6Q21.6 7 20.6 8L9.8 18.8L5 20ZM14.4 5L19 9.6",
        "M22 13A6.3 6.3 0 1 1 13.6 22M13 25V20.6H17.4")
    val Locked get() = cached("locked", "M8 12H20Q22 12 22 14V22Q22 24 20 24H8Q6 24 6 22V14Q6 12 8 12ZM14 17V19", "M9 12V9A5 5 0 0 1 19 9V12")
    val Unlocked get() = cached("unlocked", "M8 12H20Q22 12 22 14V22Q22 24 20 24H8Q6 24 6 22V14Q6 12 8 12ZM14 17V19", "M9 12V9A5 5 0 0 1 18.8 7.5")
    val Zoom get() = cached("zoom", ring(12f, 12f, 8f), "M18 18L24 24M8.5 12H15.5M12 8.5V15.5")
    val Eye get() = cached("eye", "M3 14Q14 -1 25 14Q14 29 3 14Z", ring(14f, 14f, 3.5f))
    val EyeOff get() = cached("eyeOff", "M5 4L23 24M11 7Q19 5 25 14L22 17M7 10L3 14Q10 24 18 21M11 14Q11 17 14 17")
    val Remove get() = cached("remove", "M4 8H24M10 8V6Q10 4 12 4H16Q18 4 18 6V8M7 8L8 22Q8 24 10 24H18Q20 24 20 22L21 8M12 12V20M16 12V20")
    val Undo get() = cached("undo", "M10 5L4 11L10 17M4 11H15Q23 11 23 21")
    val Redo get() = cached("redo", "M18 5L24 11L18 17M24 11H13Q5 11 5 21")
    val MultiSelect get() = cached("multi-select", "M4 8V4H8M12 4H15M19 4H23V8M23 12V14M4 12V15M4 19V23H8M12 23H14",
        "M13 12L24 17L19.3 18.8L17.5 24Z")
    val LayerFront get() = cached("layerFront", "M5 5H23M14 23V9M9 14L14 9L19 14")
    val LayerBack get() = cached("layerBack", "M5 23H23M14 5V19M9 14L14 19L19 14")
    val LayerForward get() = cached("layerForward", "M14 22V7M9 12L14 7L19 12")
    val LayerBackward get() = cached("layerBackward", "M14 6V21M9 16L14 21L19 16")
    val TimeAbove get() = cached("timeAbove", "M5 7H23V23H5ZM5 11H23M9 4V9M19 4V9M14 20V14M11 17L14 14L17 17")
    val TimeBelow get() = cached("timeBelow", "M5 7H23V23H5ZM5 11H23M9 4V9M19 4V9M14 14V20M11 17L14 20L17 17")
    val TimeCurrent get() = cached("timeCurrent", "M5 7H23V23H5ZM5 11H23M9 4V9M19 4V9", ring(14f, 17f, 2.5f))
    val TimeAll get() = cached("timeAll", "M5 7H23V23H5ZM5 11H23M9 4V9M19 4V9M9 15H11M13 15H15M17 15H19M9 19H11M13 19H15M17 19H19")

    fun of(tool: DrawingTool): ImageVector = when (tool) {
        DrawingTool.TREND_LINE -> cached("trend", "M7.7 20.3L20.3 7.7", ring(6f, 22f, 2.4f), ring(22f, 6f, 2.4f))
        DrawingTool.RAY -> cached("ray", "M7.4 20.6L13.6 14.4M16.4 11.6L24 4", dots(6, 22, 15, 13))
        DrawingTool.INFO_LINE -> cached("info", "M7.4 20.6L20.6 7.4", dots(6, 22, 22, 6), ring(19.5f, 19.5f, 5f), "M19.5 19V22M19.5 17H19.6")
        DrawingTool.EXTENDED_LINE -> cached("extended", "M3 25L8.6 19.4M11.4 16.6L16.6 11.4M19.4 8.6L25 3", dots(10, 18, 18, 10))
        DrawingTool.TREND_ANGLE -> cached("angle", "M6 22L22 8M6 22H25M14 22A8 8 0 0 0 12 16.8", dots(6, 22, 22, 8))
        DrawingTool.HORIZONTAL_LINE -> cached("hline", "M3 14H11.5M16.5 14H25", ring(14f, 14f, 2.5f))
        DrawingTool.HORIZONTAL_RAY -> cached("hray", "M8.5 14H25", ring(6f, 14f, 2.5f))
        DrawingTool.VERTICAL_LINE -> cached("vline", "M14 3V11.5M14 16.5V25", ring(14f, 14f, 2.5f))
        DrawingTool.CROSS_LINE -> cached("cline", "M3 14H11.5M16.5 14H25M14 3V11.5M14 16.5V25", ring(14f, 14f, 2.5f))
        DrawingTool.PARALLEL_CHANNEL -> cached("channel", "M4 17L19 5M9 24L24 12", dots(4, 17, 19, 5, 24, 12))
        DrawingTool.REGRESSION_TREND -> cached("regression", "M4 13L24 3M4 19L24 9M4 25L24 15", dots(4, 19, 24, 9))
        DrawingTool.FLAT_TOP_BOTTOM -> cached("flat", "M4 8H24M4 22L24 13", dots(4, 22, 24, 13, 14, 8))
        DrawingTool.DISJOINT_CHANNEL -> cached("disjoint", "M4 10L24 4M4 18L24 25", dots(4, 10, 24, 4, 4, 18))
        DrawingTool.PITCHFORK -> cached("fork", "M4 14H12M12 7V21M12 7H25M12 14H25M12 21H25", dots(4, 14, 12, 7, 12, 21))
        DrawingTool.SCHIFF_PITCHFORK -> cached("schiff", "M4 19L12 14M12 7V21M12 7H25M12 14H25M12 21H25", dots(4, 19, 12, 7, 12, 21))
        DrawingTool.MODIFIED_SCHIFF_PITCHFORK -> cached("modschiff", "M7 17L12 14M12 7V21M12 7H25M12 14H25M12 21H25", dots(7, 17, 12, 7, 12, 21))
        DrawingTool.INSIDE_PITCHFORK -> cached("insidefork", "M4 14H25M12 10H25M12 18H25M12 10V18", dots(4, 14, 12, 10, 12, 18))
        DrawingTool.FIB_RETRACEMENT -> cached("fib", "M4 6H20M4 11H24M4 16H24M8 22H24", ring(6f, 22f, 2f), ring(22f, 6f, 2f))
        DrawingTool.FIB_EXTENSION -> cached("fibext", "M3 5H25M3 10H25M3 15H25", zig(4, 23, 11, 15, 16, 22), dots(4, 23, 11, 15, 16, 22))
        DrawingTool.FIB_CHANNEL -> cached("fibch", "M3 12L17 3M3 18L25 6M6 25L25 12", dots(3, 12, 17, 3))
        DrawingTool.FIB_TIME_ZONE -> cached("fibtz", "M5 3V25M8 3V25M12 3V25M18 3V25M26 3V25")
        DrawingTool.FIB_SPEED_FAN -> cached("fibfan", "M4 24L25 5M4 24L25 12M4 24L25 19M4 24L11 3M4 24L18 3", dots(4, 24))
        DrawingTool.FIB_TREND_TIME -> cached("fibtime", "M14 3V25M18 3V25M24 3V25", zig(3, 22, 8, 10, 12, 18), dots(3, 22, 8, 10, 12, 18))
        DrawingTool.FIB_CIRCLES -> cached("fibcircles", ring(14f, 14f, 3f), ring(14f, 14f, 7f), ring(14f, 14f, 11f))
        DrawingTool.FIB_SPIRAL -> cached("spiral", "M14 14C14 12 17 12 17 15C17 18 12 19 10 16C8 12 12 7 17 8C23 9 25 16 22 21C18 26 9 26 5 21")
        DrawingTool.FIB_SPEED_ARCS -> cached("fibarcs", "M4 24A8 8 0 0 1 12 16M4 24A14 14 0 0 1 18 10M4 24A20 20 0 0 1 24 4", dots(4, 24))
        DrawingTool.FIB_WEDGE -> cached("wedge", "M4 24L25 12M4 24L14 3M13 19A10 10 0 0 0 9 14M20 15A18 18 0 0 0 12 8", dots(4, 24))
        DrawingTool.PITCHFAN -> cached("pitchfan", "M4 14L25 4M4 14H25M4 14L25 24M25 4V24", dots(4, 14))
        DrawingTool.GANN_BOX -> cached("gannbox", "M5 6H23V22H5ZM5 11H23M5 16H23M11 6V22M17 6V22")
        DrawingTool.GANN_SQUARE_FIXED -> cached("gannfixed", "M5 5H23V23H5ZM5 23L23 5M5 23A18 18 0 0 1 23 5")
        DrawingTool.GANN_SQUARE -> cached("ganns", "M5 5H23V23H5ZM5 23L23 5M5 23L23 14M5 23L14 5")
        DrawingTool.GANN_FAN -> cached("gannfan", "M4 24L24 4M4 24L25 14M4 24L14 3M4 24L26 20M4 24L8 3", dots(4, 24))
        DrawingTool.XABCD -> cached("xabcd", "M4.7 19L8.3 8M9.7 8L13.3 15M14.7 15L18.3 10M19.7 10L23.3 20", dots(4, 21, 9, 6, 14, 17, 19, 8, 24, 22))
        DrawingTool.CYPHER -> cached("cypher", zig(4, 22, 9, 8, 13, 15, 19, 5, 24, 18), dots(4, 22, 9, 8, 13, 15, 19, 5, 24, 18))
        DrawingTool.HEAD_SHOULDERS -> cached("hs", zig(3, 21, 8, 13, 11, 18, 14, 6, 17, 18, 20, 13, 25, 21), "M3 18H25")
        DrawingTool.ABCD -> cached("abcd", zig(5, 22, 11, 8, 17, 16, 23, 5), dots(5, 22, 11, 8, 17, 16, 23, 5))
        DrawingTool.TRIANGLE_PATTERN -> cached("tripat", zig(4, 6, 9, 21, 15, 10, 21, 18, 24, 14), "M4 6L24 14M9 21L24 14")
        DrawingTool.THREE_DRIVES -> cached("drives", zig(3, 24, 8, 16, 11, 20, 16, 11, 19, 15, 25, 5), dots(8, 16, 16, 11, 25, 5))
        DrawingTool.ELLIOTT_IMPULSE -> cached("eimpulse", zig(3, 24, 7, 15, 10, 19, 17, 6, 20, 11, 25, 3), dots(7, 15, 17, 6, 25, 3))
        DrawingTool.ELLIOTT_CORRECTION -> cached("ecorr", zig(4, 5, 11, 18, 16, 11, 24, 23), dots(11, 18, 16, 11, 24, 23))
        DrawingTool.ELLIOTT_TRIANGLE -> cached("etri", zig(3, 21, 8, 6, 12, 19, 17, 9, 21, 16, 25, 12), dots(8, 6, 12, 19, 17, 9, 21, 16))
        DrawingTool.ELLIOTT_DOUBLE -> cached("edouble", zig(3, 6, 10, 19, 15, 11, 25, 23), dots(10, 19, 15, 11, 25, 23))
        DrawingTool.ELLIOTT_TRIPLE -> cached("etriple", zig(3, 5, 8, 15, 11, 10, 17, 20, 20, 14, 25, 24), dots(8, 15, 11, 10, 17, 20, 20, 14, 25, 24))
        DrawingTool.CYCLIC_LINES -> cached("cyclic", "M4 3V25M11 3V25M18 3V25M25 3V25")
        DrawingTool.TIME_CYCLES -> cached("timecycles", "M3 20A5 5 0 0 1 13 20A5 5 0 0 1 23 20M3 20H26")
        DrawingTool.SINE_LINE -> cached("sine", "M2 14C6 2 10 2 14 14C18 26 22 26 26 14")
        DrawingTool.LONG_POSITION -> cached("long", "M4 5H24V23H4ZM4 16H24M14 13V8M11 11L14 8L17 11")
        DrawingTool.SHORT_POSITION -> cached("short", "M4 5H24V23H4ZM4 12H24M14 15V20M11 17L14 20L17 17")
        DrawingTool.FORECAST -> cached("forecast", "M5 21C10 21 14 12 22 7M22 7H16M22 7V13", dots(5, 21))
        DrawingTool.BARS_PATTERN -> cached("bars", "M7 4V24M5 9H9V19H5ZM14 2V20M12 6H16V15H12ZM21 8V26M19 12H23V22H19Z")
        DrawingTool.GHOST_FEED -> cached("ghost", "M6 7H10V19H6ZM8 4V7M8 19V24M13 11H17V21H13ZM15 8V11M15 21V25M20 5H24V14H20ZM22 3V5M22 14V19")
        DrawingTool.PROJECTION -> cached("projection", "M5 22L24 8M5 22H24M5 22L13 3M24 22A19 19 0 0 0 13 3", dots(5, 22))
        DrawingTool.ANCHORED_VWAP -> cached("vwap", "M5 22C10 15 12 18 16 13S22 8 25 7", dots(5, 22))
        DrawingTool.FIXED_RANGE_VOLUME_PROFILE -> cached("frvp", "M4 3V25M24 3V25M4 7H11M4 11H17M4 15H20M4 19H12")
        DrawingTool.ANCHORED_VOLUME_PROFILE -> cached("avp", "M24 3V25M24 7H17M24 11H11M24 15H8M24 19H16", dots(5, 23))
        DrawingTool.PRICE_RANGE -> cached("pricerange", "M5 5H23M5 23H23M14 7V21M10 10L14 6L18 10M10 18L14 22L18 18")
        DrawingTool.DATE_RANGE -> cached("daterange", "M5 5V23M23 5V23M7 14H21M10 10L6 14L10 18M18 10L22 14L18 18")
        DrawingTool.DATE_PRICE_RANGE -> cached("dprange", "M5 5H23V23H5ZM14 8V20M8 14H20M11 11L14 8L17 11M17 11M11 17L8 14M17 17L20 14")
        DrawingTool.BRUSH -> cached("brush", "M12 15L20 5Q22 3 24 5Q25 6 23 9L14 18ZM12 15C5 13 8 20 3 22C9 24 15 22 14 18")
        DrawingTool.HIGHLIGHTER -> cached("highlighter", "M6 22L9 15L18 6L23 11L14 20L7 23ZM16 8L21 13", "M4 25H17")
        DrawingTool.ARROW_MARKER -> cached("amarker", "M5 22L14 13L11 10H22V21L19 18L10 27Z")
        DrawingTool.ARROW -> cached("arrow", "M5 23L23 5M15 5H23V13")
        DrawingTool.ARROW_UP -> cached("aup", "M14 4L22 13H17V24H11V13H6Z")
        DrawingTool.ARROW_DOWN -> cached("adown", "M14 24L22 15H17V4H11V15H6Z")
        DrawingTool.RECTANGLE -> cached("rect", "M5 8H23V20H5Z", dots(5, 8, 23, 20))
        DrawingTool.ROTATED_RECTANGLE -> cached("rotrect", "M4 15L14 5L24 13L14 23Z")
        DrawingTool.PATH -> cached("path", "M4 21L10 9L17 18L24 6M19 6H24V11", dots(10, 9, 17, 18))
        DrawingTool.CIRCLE -> cached("circle", ring(14f, 14f, 9.5f), dots(14, 14))
        DrawingTool.ELLIPSE -> cached("ellipse", "M3 14A11 7 0 1 0 25 14A11 7 0 1 0 3 14")
        DrawingTool.POLYLINE -> cached("polyline", "M5 20L9 8L18 12L24 5L22 22Z", dots(5, 20, 9, 8, 18, 12, 24, 5, 22, 22))
        DrawingTool.TRIANGLE -> cached("triangle", "M14 5L24 23H4Z", dots(14, 5, 24, 23, 4, 23))
        DrawingTool.ARC -> cached("arc", "M4 21A11 11 0 0 1 24 21", dots(4, 21, 24, 21, 14, 11))
        DrawingTool.CURVE -> cached("curve", "M4 22C8 6 18 6 24 22", dots(4, 22, 24, 22))
        DrawingTool.DOUBLE_CURVE -> cached("dcurve", "M3 20C8 6 12 6 14 14S20 22 25 8", dots(3, 20, 25, 8))
        DrawingTool.TEXT -> cached("text", "M6 10V6H22V10M14 6V22M10 22H18")
        DrawingTool.TEXT_BOX -> cached("textbox", "M3 5H24V11M24 17V23H3ZM8 12V9H18V12M13 9V19M10 19H16M22 12H26V16H22Z")
        DrawingTool.ANCHORED_TEXT -> cached("anchoredtext", "M3 10V6H17V10M10 6V21M7 21H13M17 13H24M19 13V18L17 20H24L22 18V13M20.5 20V24")
        DrawingTool.NOTE -> cached("note", "M6 5H22V18L17 23H6ZM22 18H17V23M9 10H19M9 14H16")
        DrawingTool.PRICE_NOTE -> cached("pricenote", "M4 24L12 16M12 8H24V16H12ZM15 11H21M15 13H19", dots(4, 24))
        DrawingTool.PIN -> cached("pin", "M14 25V17M8 17H20M10 17L11 7H17L18 17M9 7H19")
        DrawingTool.TABLE -> cached("table", "M4 6H24V22H4ZM4 11H24M4 16.5H24M11 6V22M17.5 6V22")
        DrawingTool.CALLOUT -> cached("callout", "M4 5H24V17H13L7 24V17H4Z")
        DrawingTool.COMMENT -> cached("comment", "M14 4C20 4 25 8 25 13S20 22 14 22C12 22 11 22 9 21L4 24L6 19C4 17 3 15 3 13C3 8 8 4 14 4Z")
        DrawingTool.PRICE_LABEL -> cached("pricelabel", "M4 14L10 7H24V21H10ZM13 14H21", dots(9, 14))
        DrawingTool.SIGNPOST -> cached("signpost", "M14 3V25M9 25H19M7 6H22L25 9.5L22 13H7Z")
        DrawingTool.FLAG -> cached("flag", "M7 3V25M7 4L22 9L7 15")
        DrawingTool.IMAGE -> cached("image", "M4 6H24V22H4ZM4 19L10 13L15 18L19 14L24 19", dots(18, 10))
        DrawingTool.POST -> cached("post", "M5 6H23V19H12L7 24V19H5ZM9 10H19M9 14H16")
        DrawingTool.IDEA -> cached("idea", "M11 20H17V17C20 15 21 12 21 10A7 7 0 0 0 7 10C7 12 8 15 11 17ZM12 23H16")
        DrawingTool.ICON -> Smile
        DrawingTool.MEASURE -> Measure
    }
}
