package com.unitrading.chart.pine

import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

private val shortZoneLabel = DateTimeFormatter.ofPattern("z", Locale.US)
private val longZoneLabel = DateTimeFormatter.ofPattern("zzzz", Locale.US)

internal actual fun pineTimeZoneLabel(zoneId: String, millis: Long, offsetSeconds: Int, longName: Boolean): String {
    val zone = runCatching { ZoneId.of(zoneId) }.getOrElse { ZoneOffset.ofTotalSeconds(offsetSeconds) }
    val formatter = if (longName) longZoneLabel else shortZoneLabel
    return formatter.format(Instant.ofEpochMilli(millis).atZone(zone))
}
