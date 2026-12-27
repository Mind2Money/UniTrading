package com.unitrading.app

import kotlinx.serialization.Serializable
import java.util.UUID

// Reserved selectors are never submitted to a broker. Existing dated symbols stay fixed.
internal const val COPY_AUTO = "*"
internal const val COPY_MICRO = "*micro"
internal const val COPY_STANDARD = "*standard"

@Serializable internal data class CopyAccount(val broker: String, val account: String)
@Serializable internal enum class CopyMode { FILL, ORDER }
@Serializable internal enum class CopySize { SAME, FIXED, RATIO, CONTRACT, RISK }
@Serializable internal enum class CopyProtection { DISTANCE, PRICE, INDEPENDENT }

@Serializable
internal data class CopyFollower(
    val account: CopyAccount,
    val symbol: String = COPY_AUTO,
    val size: CopySize = CopySize.SAME,
    val value: Double = 1.0, // contracts, multiple, or USD
    val maxContracts: Int = 10,
    val protection: CopyProtection = CopyProtection.DISTANCE,
    val stopTicks: Int = 0,
    val targetTicks: Int = 0,
)

@Serializable
internal data class CopyGroup(
    val id: String = UUID.randomUUID().toString(),
    val name: String = "",
    val master: CopyAccount,
    val symbol: String = COPY_AUTO,
    val followers: List<CopyFollower>,
    val mode: CopyMode = CopyMode.FILL,
)

internal data class CopyChoice(
    val account: CopyAccount, val label: String, val live: Boolean, val ready: Boolean,
    val symbols: List<String>,
    val alias: String = "",
    val balanceMicros: Long? = null,
    val risk: String = "未开启",
    val conflict: Boolean = false,
    val login: String = "",
)
internal data class CopyView(
    val groups: List<CopyGroup> = emptyList(),
    val accounts: List<CopyChoice> = emptyList(),
    val active: Set<String> = emptySet(),
    val status: Map<CopyAccount, String> = emptyMap(),
    val logs: List<String> = emptyList(), // newest first
    val message: String = "",
    val bound: Map<CopyAccount, Set<String>> = emptyMap(),
)
