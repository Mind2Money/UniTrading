package com.unitrading.app

import kotlinx.serialization.Serializable
import java.util.UUID

// Persist the automatic selector. Only resolved, dated contracts may reach the broker.
internal const val COPY_AUTO = "*"

@Serializable internal data class CopyAccount(val broker: String, val account: String)
@Serializable internal enum class CopyMode { FILL, ORDER }
// Keep retired values readable in desktop-copy-v1 so the user can review each old group.
@Serializable internal enum class CopySize { SAME, FIXED, RATIO, CONTRACT, RISK }
internal val CopySize.supported get() = this == CopySize.SAME || this == CopySize.FIXED || this == CopySize.RATIO
@Serializable internal enum class CopyProtection { DISTANCE, PRICE, INDEPENDENT }

@Serializable
internal data class CopyFollower(
    val account: CopyAccount,
    val symbol: String = COPY_AUTO,
    val size: CopySize = CopySize.SAME,
    val value: Double = 1.0, // contracts or multiple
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

internal val CopyGroup.needsReview: Boolean
    get() = symbol != COPY_AUTO || followers.any { it.symbol != COPY_AUTO || !it.size.supported }

internal data class CopyChoice(
    val account: CopyAccount, val label: String, val live: Boolean, val ready: Boolean,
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
