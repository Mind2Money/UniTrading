package com.unitrading.app

import com.unitrading.broker.Execution
import com.unitrading.broker.Instrument
import com.unitrading.broker.OrderRole
import com.unitrading.broker.Side
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNames
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonTransformingSerializer
import java.util.UUID

// Persist the automatic selector. Only resolved, dated contracts may reach the broker.
internal const val COPY_AUTO = "*"
internal const val COPY_QTY_CEILING = 10000

@Serializable internal data class CopyAccount(val broker: String, val account: String)
// Read the retired v1 value without accepting unknown future modes or writing ORDER again.
@OptIn(ExperimentalSerializationApi::class)
@Serializable internal enum class StoredCopyMode { @JsonNames("ORDER") FILL }
// Keep retired values readable in desktop-copy-v1 so the user can review each old group.
@Serializable internal enum class CopySize { SAME, FIXED, RATIO, CONTRACT, RISK }
internal val CopySize.supported get() = this == CopySize.SAME || this == CopySize.RATIO
// DISTANCE and INDEPENDENT are only for reading pre-price-only groups.
@Serializable internal enum class CopyProtection { PRICE, DISTANCE, INDEPENDENT }

@Serializable
internal data class CopyFollower(
    val account: CopyAccount,
    val symbol: String = COPY_AUTO,
    val size: CopySize = CopySize.SAME,
    val value: Double = 1.0, // multiplier (legacy fixed values are read-only)
    val maxContracts: Int = 10,
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault val protection: CopyProtection = CopyProtection.PRICE,
    val stopTicks: Int = 0,
    val targetTicks: Int = 0,
    val paused: Boolean = false,
)

// Old v1 files omitted the previous default (DISTANCE). Make it explicit before decoding
// so saving a log or an unrelated group can never silently switch those accounts to PRICE.
private object StoredFollower : JsonTransformingSerializer<CopyFollower>(CopyFollower.serializer()) {
    override fun transformDeserialize(element: JsonElement) =
        if (element is JsonObject && "protection" !in element)
            JsonObject(element + ("protection" to JsonPrimitive(CopyProtection.DISTANCE.name)))
        else element
}

@Serializable
internal data class CopyGroup(
    val id: String = UUID.randomUUID().toString(),
    val name: String = "",
    val master: CopyAccount,
    val symbol: String = COPY_AUTO,
    val followers: List<@Serializable(with = StoredFollower::class) CopyFollower>,
    @SerialName("mode") private val storedMode: StoredCopyMode = StoredCopyMode.FILL,
    // Old groups have no flag. Starting always requires a fresh, visible review.
    val requireStop: Boolean = false,
    val maxDelayMs: Int = 2000,
    val maxDriftTicks: Int = 4,
)

internal val CopyGroup.needsReview: Boolean
    get() = symbol != COPY_AUTO || followers.any {
        it.symbol != COPY_AUTO || !it.size.supported || (it.size == CopySize.RATIO && it.value < 1.0) ||
            it.protection != CopyProtection.PRICE
    }

internal enum class CopyExposure {
    FLAT, WORKING, POSITION, REVIEW;
    val leaderReady get() = this == FLAT || this == WORKING
}

internal data class CopyChoice(
    val account: CopyAccount, val label: String, val live: Boolean, val ready: Boolean,
    val alias: String = "",
    val balanceMicros: Long? = null,
    val risk: String = "未开启",
    val conflict: Boolean = false,
    val login: String = "",
    val exposure: CopyExposure = CopyExposure.FLAT,
    val blocked: Boolean = false,
)
@Serializable
internal data class CopyCapacity(
    val max: Int, val source: String, val checkedAt: Long, val valid: Boolean = true,
    val unit: String = "张", val productMax: Int? = null,
    val rms: CopyRms? = null,
    // Confirmed cash at the last order check. Never use floating equity as a trigger.
    val liveBalanceMicros: Long? = null,
    // Last TDV dry-run headroom, for display only. It is not a gross limit.
    val probedAdditional: Int? = null,
    // Combined limits are derived locally. Only the individual dated entries go to disk.
    @kotlinx.serialization.Transient val byContract: Map<String, CopyCapacity> = emptyMap(),
    @kotlinx.serialization.Transient val ceilings: CopyCeilings? = null,
)
internal data class CopyLimit(
    val max: Int, val held: Int, val working: Int, val pending: Int, val remaining: Int,
    val limiting: Set<CopyAccount>,
    val miniMax: Int = max, val microMax: Int = max,
    val miniRemaining: Int = remaining, val microRemaining: Int = remaining,
    val usageDetail: CopyLimitDetail? = null,
    val miniRoom: Int = miniRemaining, val microRoom: Int = microRemaining,
)

@OptIn(ExperimentalSerializationApi::class)
@Serializable
internal data class CopyTrialContract(
    val symbol: String,
    // Keep the reviewed four-digit year even when the broker uses a one-digit suffix.
    @EncodeDefault val contract: String = copyDelivery(symbol).orEmpty(),
    val continuousSymbol: String? = null,
) {
    val label get() = continuousSymbol?.let { "$it → $symbol" } ?: symbol
}

/** Keep the original first contract and ratios readable for existing single-contract groups. */
internal data class CopyTrialSetup(
    val symbol: String, val ratios: Map<CopyAccount, Int>,
    val contract: String = copyDelivery(symbol).orEmpty(),
    // The alias records the user's choice. All routes, quotas and orders use the dated symbol.
    val continuousSymbol: String? = null,
    val additional: List<CopyTrialContract> = emptyList(),
) {
    val selections = listOf(CopyTrialContract(symbol, contract, continuousSymbol)) + additional
    val displaySymbol get() = selections.joinToString("、") { it.label }
    val scope = selections.flatMap { listOfNotNull(it.symbol, copyTrialPeer(it.symbol)) }.distinctBy { copyDelivery(it) }
    val deliveries = selections.flatMap { listOfNotNull(it.contract, copyTrialPeer(it.contract)) }.toSet()
    fun trials(): List<CopyTrialSetup> = if (additional.isEmpty()) listOf(this) else selections.map {
        CopyTrialSetup(it.symbol, ratios, it.contract, it.continuousSymbol)
    }
}

internal data class CopyRouteKey(val account: CopyAccount, val symbol: String)
internal enum class CopyRouteMode { READY, MANAGE, STOPPED }
internal data class CopyRouteState(val mode: CopyRouteMode, val note: String = "")
internal data class CopyExposureRow(
    val symbol: String, val net: Long, val entries: Int, val protections: Int, val covered: Boolean,
    val inScope: Boolean, val unresolved: Boolean,
    val positionId: String? = null, val positionVersion: Long? = null,
    val orderVersions: Map<String, Long> = emptyMap(),
    val noStop: Boolean = false,
    val stopLots: Long? = null, val targetLots: Long? = null,
)
internal data class CopyBook(val rows: List<CopyExposureRow> = emptyList(), val complete: Boolean = false)

/** Display values from the same snapshot as the book, excluded from the order review identity. */
internal data class CopyPositionPrices(
    val entry: String, val stop: String?, val target: String?, val last: String? = null, val floating: Long? = null,
)

internal data class CopyWorkingOrder(
    val id: String, val symbol: String, val price: String?, val remaining: Long,
    val role: OrderRole, val side: Side, val at: Long,
)

internal data class CopyPnl(
    val total: Long?, val realized: Long?, val floating: Long?, val tradingDay: String? = null, val updatedAtMs: Long? = null,
)

internal data class CopyView(
    val groups: List<CopyGroup> = emptyList(),
    val accounts: List<CopyChoice> = emptyList(),
    val active: Set<String> = emptySet(),
    val status: Map<CopyAccount, String> = emptyMap(),
    val logs: List<String> = emptyList(), // fast, newest-first preview
    val events: List<CopyEvent> = emptyList(),
    val closed: Map<CopyAccount, List<com.unitrading.broker.ClosedTrade>> = emptyMap(),
    val preferences: CopyPreferences = CopyPreferences(),
    val busyRoutes: Set<CopyRouteKey> = emptySet(),
    val waitingRoutes: Set<CopyRouteKey> = emptySet(),
    val disconnects: Map<CopyAccount, CopyDisconnect> = emptyMap(),
    val alerts: Set<CopyAlert> = emptySet(),
    val archiveError: Boolean = false,
    val message: String = "",
    val bound: Map<CopyAccount, Set<String>> = emptyMap(),
    // An enabled follower may have stopped on a disconnect or a safety check.
    val runningFollowers: Map<String, Set<CopyAccount>> = emptyMap(),
    val capacities: Map<CopyAccount, CopyCapacity> = emptyMap(),
    val limits: Map<String, CopyLimit> = emptyMap(),
    val trialContracts: Map<String, List<Instrument>> = emptyMap(),
    val trialSetups: Map<String, CopyTrialSetup> = emptyMap(),
    val books: Map<CopyAccount, CopyBook> = emptyMap(),
    val routes: Map<CopyRouteKey, CopyRouteState> = emptyMap(),
    val preparing: Set<String> = emptySet(),
    val positionPrices: Map<CopyRouteKey, CopyPositionPrices> = emptyMap(),
    val pnl: Map<CopyAccount, CopyPnl> = emptyMap(),
    val workingOrders: Map<CopyAccount, List<CopyWorkingOrder>> = emptyMap(),
    val executions: Map<CopyAccount, List<Execution>> = emptyMap(),
    val specs: Map<CopyRouteKey, Instrument> = emptyMap(),
    val startedGroups: Set<String> = emptySet(), // session only, never auto-resume
    val previewLimits: List<StoredCopyLimit> = emptyList(),
    val archiveLoading: Boolean = false, // preview only until full history is available for export
)
