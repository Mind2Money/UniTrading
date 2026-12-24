package com.unitrading.chart.pine

import kotlinx.coroutines.flow.MutableStateFlow

// Only this immutable reference may reach a chart, template, editor or shared layout.
internal const val LICENSED_PINE = "utpine://v1/"
internal fun licensedId(source: String): Long? {
    if (!source.startsWith(LICENSED_PINE)) return null
    val id = source.removePrefix(LICENSED_PINE).toLongOrNull()
    if (id == null || id <= 0 || source != LICENSED_PINE + id) throw PineException("社区指标引用无效", 1)
    return id
}

internal interface PineLicenses {
    fun encode(script: PineScript): String
    suspend fun resolve(id: Long): PineScript
    fun valid(id: Long, script: PineScript): Boolean
    fun invalidate(id: Long)
}

internal val activePineLicenses = MutableStateFlow<PineLicenses?>(null)
internal fun unavailablePine(): Nothing = throw PineException("社区指标授权不可用，请登录社区并检查使用权限", 1)
