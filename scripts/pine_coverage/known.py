"""Existing intentional limits and external data requirements."""

PARTIAL = {
    "str.match": "Engine regex dialect and work bounds are local. TradingView regex edge cases remain unverified.",
    "indicator": "Explicit right and left scales work in a separate pane. scale.none uses independent overlay scaling. Extra visible axes on an existing pane are unavailable.",
    "plotchar": "Explicit formatting and display feed the chart's value readout. TradingView Data Window and inherited marker readout are incomplete.",
    "plotshape": "Explicit formatting and display feed the chart's value readout. TradingView Data Window and inherited marker readout are incomplete.",
    "plotcandle": "Supports explicit formatting in the chart readout. TradingView Data Window and inherited OHLC readout are incomplete.",
    "plotbar": "OHLC rendering and drawing visibility work. Full TradingView style editor and Data Window parity are unverified.",
    "plotarrow": "Relative scaling uses the available bar series. Pixel-level TradingView normalization and style editing are unverified.",
    "input.time": "Chart picking and editable timestamps work. Complex active expressions and TradingView-specific point management are limited.",
    "input.price": "Chart picking and floating-point overrides work. Complex active expressions and TradingView-specific point management are limited.",
    "ticker.new": "Supported broker sessions for known futures. Corporate actions, daily settlement toggles and continuous adjustments depend on data.",
    "ticker.standard": "Strips UniTrading ticker modifiers. Non-standard TradingView chart data is outside this engine.",
    "ticker.inherit": "Preserves supported session and pricing modifiers. No non-standard chart feed or cross-currency conversion.",
    "ticker.modify": "Selects real supported broker sessions. Unavailable adjustment and daily settlement series are rejected.",
    "request.security": "Supported timeframes, instruments and broker histories only. Currency conversion and unsupported target data are rejected.",
    "request.security_lower_tf": "Requires lower-period data and supported instrument contexts. Currency conversion is unavailable.",
    "request.footprint": "Real live trades when coverage permits, lower-period reconstruction otherwise. Historical TradingView footprint parity is unverified.",
    "session.ispremarket": "CME futures model. This flag returns false, without equity premarket session data.",
    "session.ispostmarket": "CME futures model. This flag returns false, without equity postmarket session data.",
    "session.islastbar": "Requires a bar that reaches the known session end. Calendar and missing-last-bar behavior depend on the feed.",
    "session.islastbar_regular": "Requires a bar that reaches the known regular session end. Holidays and shortened sessions depend on the feed.",
    "syminfo.basecurrency": "Known non-currency CME contracts and equities return the documented empty value. Base currencies for other derivatives and pairs require provider metadata.",
    "syminfo.country": "Mapped US CME Group venues only. Unknown venue country is missing.",
    "syminfo.current_contract": "Uses the broker-confirmed dated trade symbol. An unconfirmed quote substitute is excluded.",
    "syminfo.expiration_date": "Dated contracts use the broker-reported day and a known exchange timezone. Continuous or unmapped contracts return na.",
    "syminfo.volumetype": "Uses the documented n/a fallback because the broker interface does not declare TradingView volume units.",
    "syminfo.mincontract": "Uses broker futures specifications when available. Unknown product metadata returns na.",
    "syminfo.pointvalue": "Uses broker futures specifications when available. Unknown product metadata returns na.",
    "syminfo.prefix": "Uses the broker exchange and configured futures catalog.",
    "syminfo.tickerid": "Uses the active UniTrading broker symbol, without all TradingView feed modifiers.",
    "syminfo.main_tickerid": "Uses the original UniTrading chart symbol, without all TradingView feed modifiers.",
    "syminfo.timezone": "Exchange zone is available for recognized contracts. Other products depend on mapped metadata.",
    "syminfo.session": "CME regular and us_regular mapped. Other exchange-specific sessions depend on the feed.",
    "ask": "Requires a TradingView 1T chart, which is unavailable here.",
    "bid": "Requires a TradingView 1T chart, which is unavailable here.",
    "alert": "The local runtime validates the call and has no alert dispatcher.",
}
UNAVAILABLE = {
    "request.earnings": "Registered signature. Runtime rejects it because brokers do not supply the data.",
    "request.dividends": "Registered signature. Runtime rejects it because brokers do not supply the data.",
    "request.splits": "Registered signature. Runtime rejects it because brokers do not supply the data.",
    "request.currency_rate": "No foreign-exchange conversion feed.",
    "request.economic": "No economic data feed.",
    "request.financial": "No financial statements feed.",
    "request.quandl": "No Nasdaq Data Link feed.",
    "request.seed": "No Pine Seeds data feed.",
}


def _pin_test(suite, name, package="chart.pine"):
    return f"com.unitrading.{package}.{suite}#{name}"


_CORE = {
    "str.split": "splitAcceptsReferenceNamesAndPreservesEmptyFieldsOnTicks",
    "str.match": "matchReturnsFirstMatchOrEmptyAndRejectsInvalidPatterns",
    "map.put_all": "putAllOverwritesExistingKeysAndRollsBackTheMapOnTicks",
    **dict.fromkeys(("log.info", "log.warning", "log.error"), "logsKeepSeverityFormattingAndSpeculativeUpdates"),
    **dict.fromkeys(("plotbar", "plotarrow"), "visualBarsAndArrowsHandleClippingDisplayAndRealtimeRollback"),
}
_ANCHORS = (
    _pin_test("PinePhaseTwoMarketTest", "timeAndPriceInputsPairAndReloadAcrossAnAnchorEdit"),
    _pin_test("PineIndicatorSettingsUiTest", "selectingFromTheChartPersistsBothAnchorsAndUpdatesTheChart", "ui"),
    _pin_test("PineIndicatorSettingsUiTest", "importingAnIndicatorPromptsForItsConfirmedAnchorsInOrder", "ui"),
)
_TICKER_ROUTE = _pin_test("PinePhaseTwoMarketTest", "tickerRoutesMatchTheSessionAndKeepReplayCutoffs")
_TICKER_PRICE = _pin_test("PinePhaseTwoMarketTest", "unavailablePriceModifiersDoNotReadUnmodifiedDailyBars")
_MARKET_METADATA = _pin_test("PineMarketContextTest", "futuresMetadataAndQualifiers")
_FOOTPRINT_HISTORY = _pin_test("PineRoundFourFixtureTest", "originalFootprintHistogramAndRowsUseOnlyClosedIntrabarVolume")
_FOOTPRINT_LIVE = _pin_test("PineRoundFourFixtureTest", "realtimeFootprintUpdatesFromTradesWithoutAChangedCandle")

# Test cases are attributed only to the invocation forms actually exercised.
LOCAL_TESTS = {
    **{("function", name): (_pin_test("PinePhaseTwoCoreTest", test),) for name, test in _CORE.items()},
    ("method", "map.put_all"): (_pin_test("PinePhaseTwoCoreTest", _CORE["map.put_all"]),),
    **{("function", name): (
        _pin_test("PineIndicatorSettingsUiTest", "confirmsSourceAndEnumBeforeAddingTheIndicator", "ui"),
    ) for name in ("input.enum", "input.source")},
    ("function", "input.time"): _ANCHORS,
    ("function", "input.price"): _ANCHORS,
    ("function", "ticker.new"): (_TICKER_ROUTE, _TICKER_PRICE),
    ("function", "ticker.modify"): (_TICKER_ROUTE, _TICKER_PRICE),
    ("function", "ticker.standard"): (_TICKER_ROUTE,),
    ("function", "ticker.inherit"): (_TICKER_ROUTE,),
    ("function", "request.security"): (_pin_test("PineSecurityTest", "confirmedHistoryAndGapsAlignAtHigherBarClose"),),
    ("function", "request.security_lower_tf"): (_pin_test("PineSecurityTest", "sameFrameIntrabarsUseTheAppendedChartSourceAfterImplicitClose"),),
    ("function", "request.footprint"): (_FOOTPRINT_HISTORY, _FOOTPRINT_LIVE),
    ("method", "footprint.delta"): (_FOOTPRINT_LIVE,),
    **{("variable", "syminfo." + name): (_pin_test("PineMarketContextTest", "expirationAndResolvedUnderlyingComeFromTheBrokerContext"),)
       for name in ("description", "volumetype", "basecurrency", "country", "current_contract", "expiration_date")},
    **{("function", name): (_pin_test("PineMarketContextTest", "currencyConstantsStringTableAndSymbolOverloadsRetainTheirType"),)
       for name in ("string", "table", "syminfo.prefix", "syminfo.ticker")},
    ("variable", "syminfo.session"): (_pin_test("PineMarketContextTest", "prefixedRthContractKeepsTheSubsessionAndItsShortFinalHour"),),
    ("variable", "syminfo.main_tickerid"): (_pin_test("PineMarketContextTest", "mainContextRemainsStableInCrossSymbolRequests"),),
    **{("variable", "syminfo." + name): (_MARKET_METADATA,) for name in (
        "ticker", "tickerid", "prefix", "root", "type", "mintick", "minmove", "pricescale", "mincontract", "pointvalue",
    )},
    **{("constant", "session." + name): (_MARKET_METADATA,) for name in ("regular", "extended")},
    **{("method", name): (_FOOTPRINT_HISTORY,) for name in (
        "footprint.buy_volume", "footprint.sell_volume", "footprint.total_volume", "footprint.poc", "footprint.vah",
        "footprint.val", "footprint.get_row_by_price", "footprint.rows", "volume_row.up_price",
        "volume_row.down_price", "volume_row.total_volume", "volume_row.has_buy_imbalance",
    )},
}
