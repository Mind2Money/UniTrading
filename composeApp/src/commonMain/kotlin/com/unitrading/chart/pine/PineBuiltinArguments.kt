package com.unitrading.chart.pine

internal data class PineArgumentContract(val kinds: Set<String>, val limit: Qualifier = Qualifier.SERIES)

private fun contract(vararg kinds: String, limit: Qualifier = Qualifier.SERIES) =
    PineArgumentContract(kinds.toSet(), limit)

private fun MutableMap<String, PineArgumentContract>.parameters(contract: PineArgumentContract, names: String) {
    for (name in names.split(' ')) put(name, contract)
}

// These names are the canonical names used by the runtime after overload binding.
private val drawingArguments = buildMap {
    parameters(contract("int"), "x x1 x2 left right width border_width line_width")
    parameters(contract("float"), "y y1 y2 top bottom")
    parameters(contract("color"), "color border_color bgcolor textcolor text_color line_color fill_color")
    parameters(contract("string"), "text tooltip text_font_family textalign text_halign text_valign text_wrap")
    parameters(contract("string", "enum"), "style border_style line_style extend xloc yloc")
    parameters(contract("string", "int"), "size text_size")
    parameters(contract("chart.point"), "point first_point second_point top_left bottom_right")
    parameters(contract("line"), "line1 line2")
    parameters(contract("array<chart.point>"), "points")
    parameters(contract("text_format"), "text_formatting")
    parameters(contract("bool"), "curved closed")
    parameters(contract("bool", limit = Qualifier.CONST), "force_overlay")
}

private val colorArguments = buildMap {
    parameters(contract("color"), "color")
    parameters(contract("int", limit = Qualifier.SIMPLE), "offset")
    parameters(contract("int", limit = Qualifier.INPUT), "show_last")
    parameters(contract("bool", limit = Qualifier.INPUT), "editable")
    parameters(contract("bool", limit = Qualifier.CONST), "force_overlay")
    parameters(contract("string", limit = Qualifier.CONST), "title")
    parameters(contract("display", limit = Qualifier.INPUT), "display")
}

private val horizontalLineArguments = buildMap {
    parameters(contract("float", limit = Qualifier.INPUT), "price")
    parameters(contract("color", limit = Qualifier.INPUT), "color")
    parameters(contract("int", limit = Qualifier.INPUT), "linewidth")
    parameters(contract("bool", limit = Qualifier.INPUT), "editable")
    parameters(contract("string", "enum", limit = Qualifier.INPUT), "linestyle")
    parameters(contract("display", limit = Qualifier.INPUT), "display")
    parameters(contract("string", limit = Qualifier.CONST), "title")
}

private val financialArguments = buildMap {
    parameters(contract("string"), "ticker symbol field currency financial_id period country_code from to")
    parameters(contract("int"), "index")
    parameters(contract("bool"), "ignore_invalid_currency")
    parameters(contract("enum", limit = Qualifier.SIMPLE), "gaps lookahead")
    parameters(contract("bool", limit = Qualifier.INPUT), "ignore_invalid_symbol")
}

private val fillArguments = buildMap {
    parameters(contract("plot"), "plot1 plot2")
    parameters(contract("hline"), "hline1 hline2")
    parameters(contract("float"), "top_value bottom_value")
    parameters(contract("color"), "color top_color bottom_color")
    parameters(contract("string", limit = Qualifier.CONST), "title")
    parameters(contract("bool", limit = Qualifier.CONST), "fillgaps")
    parameters(contract("bool", limit = Qualifier.INPUT), "editable")
    parameters(contract("int", limit = Qualifier.INPUT), "show_last")
    parameters(contract("display", limit = Qualifier.INPUT), "display")
}

private val plotFormattingArguments = buildMap {
    parameters(contract("bool", limit = Qualifier.INPUT), "trackprice join")
    parameters(contract("string", "enum", limit = Qualifier.INPUT), "format")
    parameters(contract("int", limit = Qualifier.INPUT), "precision")
}

private val requestCurrency = contract("string")
private val collectionReceivers = mapOf("array" to contract("array<>"), "matrix" to contract("matrix<>"),
    "map" to contract("map<>"))
private val drawingReceivers = listOf("line", "label", "box", "linefill", "polyline").associateWith { contract(it) }
private val stringFormatArgument = contract("string", "enum")

internal fun pineBuiltinArgumentContract(call: String, parameter: String): PineArgumentContract? = when {
    call in pineObjectSignatures && parameter == "id" -> drawingReceivers[call.substringBefore('.')]
    call in pineObjectSignatures && '.' in call -> drawingArguments[parameter]
    call in pineCollectionSignatures && parameter == "id" -> collectionReceivers[call.substringBefore('.')]
    call == "barcolor" || call == "bgcolor" -> colorArguments[parameter]
    call == "hline" -> horizontalLineArguments[parameter]
    call == "fill" -> fillArguments[parameter]
    call in setOf("plot", "plotcandle", "plotbar", "plotshape", "plotchar", "plotarrow") -> plotFormattingArguments[parameter]
    call in pineRequestSignatures && parameter == "currency" -> requestCurrency
    call == "str.tostring" && parameter == "format" -> stringFormatArgument
    call in pineFinancialRequests -> financialArguments[parameter]
    else -> null
}

internal val pineFinancialRequests = buildMap {
    for (name in listOf("request.earnings", "request.dividends"))
        put(name, pineSignature(1, "ticker", "field", "gaps", "lookahead", "ignore_invalid_symbol", "currency"))
    put("request.splits", pineSignature(2, "ticker", "field", "gaps", "lookahead", "ignore_invalid_symbol"))
    put("request.currency_rate", pineSignature(2, "from", "to", "ignore_invalid_currency"))
    put("request.economic", pineSignature(2, "country_code", "field", "gaps", "ignore_invalid_symbol"))
    put("request.financial", pineSignature(3, "symbol", "financial_id", "period", "gaps", "ignore_invalid_symbol", "currency"))
    put("request.quandl", pineSignature(1, "ticker", "gaps", "index", "ignore_invalid_symbol"))
}
