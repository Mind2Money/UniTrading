package com.unitrading.rithmic

/** R | Protocol range-bar fields. The specifier is kept as supplied until the server's units are verified. */
internal object RangeBarFields {
    const val SUBTYPE = 119208
    const val SPECIFIER = 148162
    const val RANGE = 2
    const val REGULAR = 1
}

internal fun ProtoWriter.rangeBarIdentity(symbol: String, exchange: String, specifier: String) {
    require(symbol.isNotBlank() && exchange.isNotBlank() && specifier.isNotBlank())
    string(Rf.SYMBOL, symbol)
    string(Rf.EXCHANGE, exchange)
    int32(Rf.BAR_TYPE, RangeBarFields.RANGE)
    int32(RangeBarFields.SUBTYPE, RangeBarFields.REGULAR)
    string(RangeBarFields.SPECIFIER, specifier)
}

internal fun ProtoWriter.rangeBarSubscription(symbol: String, exchange: String, specifier: String, subscribe: Boolean) {
    rangeBarIdentity(symbol, exchange, specifier)
    int32(Rf.REQUEST, if (subscribe) RithmicEnums.REQUEST_SUBSCRIBE else RithmicEnums.REQUEST_UNSUBSCRIBE)
}
