package com.unitrading.app

import io.ktor.client.engine.darwin.DarwinHttpRequestException
import platform.Foundation.*

internal actual fun Throwable.failedBeforeAlertPost(): Boolean {
    val error = (this as? DarwinHttpRequestException)?.origin ?: return false
    if (error.domain != NSURLErrorDomain) return false
    return when (error.code) {
        NSURLErrorCannotFindHost, NSURLErrorDNSLookupFailed, NSURLErrorCannotConnectToHost,
        NSURLErrorNotConnectedToInternet -> true
        else -> false
    }
}
