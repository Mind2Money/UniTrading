package com.unitrading.ui

/** Shared by the chart, replay, dialogs and navigation. The caller supplies the selected state and tint. */
internal object WorkspaceIcons {
    // Optical baseline of the x sits above the descender of the italic f, including at 16 dp.
    private const val Function = "M2 20.5C5 22 6.6 20 7.2 16.7L9 7.3C9.6 4 11.3 2 14.2 3.5M4.8 9.2H12"
    val indicators = outline("indicators", Function + "M13.6 11L20 19M21.6 11L12 19", 2f)
    val removeIndicators = outline("removeIndicators", Function + "M13.6 11L20 19M21.6 11L12 19M17 5H22")
    val objects = outline("objects", "M3 3H10V8H3ZM6.5 8V19H12M6.5 12H12M13 9.5H21V14.5H13ZM13 17H21V22H13Z")
    val orderFlow = outline("orderFlow", "M12 2.5V21.5M6 5H9M2.5 9.7H9M5 14.3H9M8 19H9M15 5H20M15 9.7H17M15 14.3H21.5M15 19H19", 2f)
    val help = outline("workspaceHelp", "M2 5Q7 3 12 6Q17 3 22 5V19Q17 17 12 20Q7 17 2 19ZM12 6V20M15.1 9.4C15.1 7 19 7 19 9.4C19 11 17 11 17 12.7M17 15V15.1")
    val resetLayout = outline("resetLayout", "M3 17V5Q3 3 5 3H19Q21 3 21 5V10M3 8H21M9 8V20H5Q3 20 3 17M13 16A4.5 4.5 0 1 1 14 20M13 12.5V16.5H17")
    val period = outline("period", "M12 2.5A9.5 9.5 0 1 0 12 21.5A9.5 9.5 0 1 0 12 2.5M12 6.5V12L16 14.5")
    val copy = outline("copy", "M8 10Q8 8 10 8H19Q21 8 21 10V19Q21 21 19 21H10Q8 21 8 19ZM4.5 16H4Q2.5 16 2.5 14.5V4Q2.5 2.5 4 2.5H14.5Q16 2.5 16 4V4.5")
    val cycle = outline("cycle", "M3 3H14V14H3ZM10 14V21H21V10H14M17 4H21V8M21 4L17 8M7 20H3V16M3 20L7 16")
    val zOrder = outline("zOrder", "M2 8L9 4L16 8L9 12ZM2 12L9 16L16 12M2 16L9 20L16 16M20 5V19M17.5 7.5L20 5L22.5 7.5M17.5 16.5L20 19L22.5 16.5")
    val feed = outline("feed", "M3 4H21V20H3ZM6.5 8H10.5V12H6.5ZM14 8H17.5M14 12H17.5M6.5 16H17.5")
    val following = outline("following", "M13 8A4 4 0 1 1 5 8A4 4 0 1 1 13 8M2 20C2 14 8 13 11 14M14 16L16.5 18.5L22 12.5")
    val messages = outline("messages", "M6 4H18Q21 4 21 7V14Q21 17 18 17H11L5 21V17Q3 16.5 3 14V7Q3 4 6 4ZM7.5 9H16.5M7.5 12.5H13")
    val source = outline("source", "M5 2.5H14L19.5 8V21.5H5ZM14 2.5V8H19.5M10 12L7.5 14.5L10 17M14.5 12L17 14.5L14.5 17")
    val trophy = outline("trophy", "M6 3H18V8C18 12.5 15 15 12 15S6 12.5 6 8ZM6 5H2V6C2 10 4 11.5 7 11.5M18 5H22V6C22 10 20 11.5 17 11.5M12 15V20M7.5 21H16.5")
    val changelog = outline("changelog", "M4.5 2.5H14L19.5 8V21.5H4.5ZM14 2.5V8H19.5M8 12H8.1M11.5 12H16M8 16.5H8.1M11.5 16.5H16")

    // A small six-tooth gear shared by the two configuration actions.
    private const val Gear = "M20.6 17.5A3.1 3.1 0 1 0 14.4 17.5A3.1 3.1 0 1 0 20.6 17.5M17.5 13V14.4M17.5 20.6V22M13.6 15.25L14.8 15.95M20.2 19.05L21.4 19.75M13.6 19.75L14.8 19.05M20.2 15.95L21.4 15.25"
    val shortcuts = outline("shortcuts", "M11 18H4Q2 18 2 16V6Q2 4 4 4H20Q22 4 22 6V11.5M6 8H6.1M10 8H10.1M14 8H14.1M18 8H18.1M6 11H6.1M10 11H10.1M14 11H14.1M6 14.5H10.5" + Gear)
    val channels = outline("channels", "M10 2V4M16.5 10.5C16.5 1.5 3.5 1.5 3.5 10.5V13L2 16H11M7.5 19Q9 22 11 20" + Gear)
}
