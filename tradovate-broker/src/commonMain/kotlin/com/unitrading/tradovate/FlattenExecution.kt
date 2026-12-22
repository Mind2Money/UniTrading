package com.unitrading.tradovate

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Lives only in the confirmed account's coroutine. No raw response, order, or credential is retained. */
class FlattenExecution internal constructor(
    internal val broker: TradovateBroker, internal val account: String, internal val authorized: () -> Boolean,
) : AbstractCoroutineContextElement(Key) {
    internal companion object Key : CoroutineContext.Key<FlattenExecution>
    var expectedSide: com.unitrading.broker.Side? = null
    var acknowledged = false
        internal set
    var issue: FlattenIssue? = null
        internal set
    internal var validate: (() -> Boolean)? = null
}

enum class FlattenIssue { HTTP_429, HTTP_423, PENALTY, HTTP_ERROR, REJECTED, UNKNOWN, STATE_CHANGED }

internal const val PENALTY_STATUS = -1
internal const val NOT_SENT = -2
