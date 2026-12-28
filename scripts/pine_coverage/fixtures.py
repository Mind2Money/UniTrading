"""Deterministic setup expressions for the official API probes."""

SCRIPT = '//@version=6\nindicator("Local API probe")\n'

SYNTAX = {
    "and": "value = true and false", "or": "value = false or true", "not": "value = not false",
    "if": "value = if close > open\n    1\nelse\n    0", "else": "value = if false\n    1\nelse\n    2",
    "switch": "value = switch\n    close > open => 1\n    => 0",
    "for": "for i = 0 to 2\n    x = i + 1", "to": "for i = 0 to 2\n    x = i + 1",
    "by": "for i = 0 to 4 by 2\n    x = i + 1", "while": "int i = 0\nwhile i < 2\n    i += 1",
    "for...in": "for x in array.from(1, 2)\n    y = x + 1", "in": "for x in array.from(1, 2)\n    y = x + 1",
    "once": "int n = 0\nonce bar_index > 1\n    n := 1",
    "break": "for i = 0 to 2\n    break", "continue": "for i = 0 to 2\n    continue",
    "var": "var int x = 0\nx += 1", "varip": "varip int x = 0\nx += 1",
    "enum": "enum Mode\n    first\nvalue = Mode.first",
    "type": "type Sample\n    int value = 1\na = Sample.new()",
    "method": "method twice(int self) => self * 2\nint sample = 2\nx = sample.twice()",
}
FIXTURES = {
    "array": "a = array.from(1.0, 2.0, 3.0)",
    "map": 'a = map.new<string, float>()\na.put("key", 1.0)',
    "matrix": "a = matrix.new<float>(2, 2, 0.0)\na.set(0, 0, 1.0)\na.set(1, 1, 2.0)",
    "line": "a = line.new(0, 500, 10, 501)",
    "label": 'a = label.new(0, close, "sample")',
    "box": "a = box.new(0, 555, 10, 545)",
    "table": 'var a = table.new(position.top_left, 2, 2)\ntable.cell(a, 0, 0, "Sample")',
    "linefill": "l1 = line.new(0, 549, 10, 550)\nl2 = line.new(0, 551, 10, 552)\na = linefill.new(l1, l2, color.red)",
    "chart.point": "a = chart.point.from_index(bar_index, close)",
    "polyline": "points = array.from(chart.point.from_index(0, 550), chart.point.from_index(1, 552))\na = polyline.new(points)",
    "footprint": "a = request.footprint(1)",
    "volume_row": "fp = request.footprint(1)\na = fp.poc()",
}
VALUES = {
    "symbol": "syminfo.tickerid", "tickerid": "syminfo.tickerid", "ticker": '"MESZ6"', "prefix": '"CME_MINI"',
    "from_tickerid": "syminfo.tickerid", "timeframe": '"15"', "timeframes": '""', "session": '"0930-1600"',
    "title": '"Sample"', "shorttitle": '"S"', "group": '"G"', "inline": '"A"', "tooltip": '"Sample"',
    "text": '"Sample"', "char": '"A"', "source": "close", "source1": "close", "source2": "open",
    "string": '"Alpha:Beta:"', "separator": '":"', "regex": '"[A-Z]+"', "target": '"A"', "replacement": '"x"',
    "message": '"Sample"', "formatString": '"Sample {0}"', "format": "format.price", "timezone": '"UTC"',
    "order": "order.ascending", "location": "location.abovebar", "xloc": "xloc.bar_index", "yloc": "yloc.price",
    "display": "display.all", "position": "position.top_left", "extend": "extend.none", "text_wrap": "text.wrap_auto",
    "top_left": "chart.point.from_index(0, 553)", "bottom_right": "chart.point.from_index(2, 549)",
    "text_halign": "text.align_center", "text_valign": "text.align_center",
    "text_font_family": "font.family_default", "text_formatting": "text.format_none", "text_size": "size.small",
    "textalign": "text.align_center", "line_style": "line.style_solid", "border_style": "line.style_solid",
    "high": "high", "low": "low", "open": "open", "close": "close", "time": "time",
    "expression": "close", "precision": "2", "offset": "0", "show_last": "10", "length": "3", "width": "1",
    "column": "0", "row": "0", "index": "0", "start": "0", "end": "1",
    "index_from": "0", "index_to": "2", "id": "a", "table_id": "a", "id1": "a",
    "gaps": "barmerge.gaps_off", "lookahead": "barmerge.lookahead_off", "currency": '"USD"',
    "backadjustment": "backadjustment.inherit", "settlement_as_close": "settlement_as_close.inherit",
}
SPECIAL = {
    "str.match": {"source": '"ABC:123"'},
    "str.split": {"source": '"A:B"', "string": '"A:B"'},
    "str.format_time": {"format": '"HH:mm"'},
    "str.substring": {"begin_pos": "1", "end_pos": "3"},
    "str.tostring": {"format": 'format.mintick'},
    "str.tonumber": {"string": '"42.5"'},
    "timestamp": {"dateString": '"1 Dec 2026 09:00 -0600"', "year": "2026", "month": "12", "day": "1"},
    "input.time": {"defval": 'timestamp("2026-12-01T15:00:00Z")'},
    "input.price": {"defval": "5500.25"},
    "input.session": {"defval": '"0930-1600"'},
    "input.timeframe": {"defval": '"5"', "options": '["5", "15"]'},
    "input.color": {"defval": "color.red"},
    "input.source": {"defval": "close"},
    "ticker.new": {"session": "session.regular", "adjustment": "adjustment.none"},
    "ticker.modify": {"session": "session.extended", "adjustment": "adjustment.none"},
    # Chart constructors take sizing modes and price source names, unlike plot/line style arguments.
    "ticker.kagi": {"style": '"ATR"', "param": "14"},
    "ticker.pointfigure": {"source": '"hl"', "style": '"ATR"', "param": "14", "reversal": "3"},
    "ticker.renko": {"style": '"ATR"', "param": "10", "source": '"OHLC"'},
    "fill": {"plot1": "a", "plot2": "b", "hline1": "a", "hline2": "b"},
    "request.security": {"currency": '"NONE"'},
    "request.security_lower_tf": {"timeframe": '"1"', "currency": '"NONE"'},
    # Corporate actions and fundamentals require an exchange-qualified stock ticker.
    "request.splits": {"ticker": '"NASDAQ:AAPL"', "field": "splits.numerator"},
    "request.earnings": {"ticker": '"NASDAQ:AAPL"', "field": "earnings.actual"},
    "request.dividends": {"ticker": '"NASDAQ:AAPL"', "field": "dividends.gross"},
    "request.financial": {"symbol": '"NASDAQ:AAPL"', "financial_id": '"TOTAL_REVENUE"', "period": '"FY"'},
    "request.currency_rate": {"from": '"USD"', "to": '"EUR"'},
    "request.economic": {"country_code": '"US"', "field": '"GDPQQ"'},
    "request.quandl": {"ticker": '"CFTC/SB_FO_ALL"'},
    "request.seed": {"source": '"seed_crypto_santiment"', "symbol": '"BTC_SENTIMENT_POSITIVE_TOTAL"'},
    "ta.pivot_point_levels": {"type": '"Traditional"', "anchor": "barstate.isfirst"},
    "plotarrow": {"series": "close - open", "minheight": "5", "maxheight": "40"},
    "plotshape": {"style": "shape.triangleup"},
    "plot": {"style": "plot.style_line", "linestyle": "plot.linestyle_solid"},
    "indicator": {"scale": "scale.none", "overlay": "true"},
    "ta.vwap": {"anchor": "barstate.isfirst"},
    "hline": {"linestyle": "hline.style_solid"},
    "matrix.reshape": {"rows": "4", "columns": "1"},
    "request.footprint": {"ticks_per_row": "4", "va_percent": "70", "imbalance_percent": "300"},
    "footprint.get_row_by_price": {"price": "close"},
}

def syntax_probe(entry):
    kind, name = entry["kind"], entry["name"]
    if kind in {"constant", "variable"}:
        return f"sample = {name}" if name != "na" else "float sample = na"
    if kind == "field":
        return "point = chart.point.from_index(bar_index, close)\nsample = point." + name.rsplit(".", 1)[-1]
    if kind == "type":
        if name in {"const", "simple", "series"}:
            return f"{name} int sample = 1"
        type_name = {"array": "array<float>", "matrix": "matrix<float>", "map": "map<string,float>"}.get(name, name)
        value = {"int": "1", "float": "1.0", "bool": "false", "string": '""', "color": "color.red"}.get(name, "na")
        return f"{type_name} sample = {value}"
    if kind == "keyword":
        return SYNTAX.get(name)
    if kind == "operator":
        if name in ("+", "-", "*", "/", "%", "==", "!=", "<", "<=", ">", ">="):
            return f"value = 3 {name} 2"
        if name in (":=", "+=", "-=", "*=", "/=", "%="):
            return f"float value = 3\nvalue {name} 2"
        return {"[]": "sample = close[1]", "=": "sample = 1", "=>": "f() => 1\nsample = f()", "?:": "value = close > open ? 1 : 2"}.get(name)
    if name == "@version=":
        return "sample = 1"
    return None
