package com.unitrading.chart.pine

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.datetime.toNSDate
import platform.Foundation.NSDateFormatter
import platform.Foundation.NSLocale
import platform.Foundation.NSTimeZone
import kotlin.time.Instant
import platform.Foundation.timeZoneForSecondsFromGMT
import platform.Foundation.timeZoneWithName

@OptIn(ExperimentalForeignApi::class)
internal actual fun pineTimeZoneLabel(zoneId: String, millis: Long, offsetSeconds: Int, longName: Boolean): String {
    val formatter = NSDateFormatter().apply {
        locale = NSLocale(localeIdentifier = "en_US_POSIX")
        timeZone = NSTimeZone.timeZoneWithName(zoneId) ?: NSTimeZone.timeZoneForSecondsFromGMT(offsetSeconds.toLong())
        dateFormat = if (longName) "zzzz" else "z"
    }
    return formatter.stringFromDate(Instant.fromEpochMilliseconds(millis).toNSDate())
}
