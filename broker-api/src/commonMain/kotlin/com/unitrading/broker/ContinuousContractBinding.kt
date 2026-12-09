package com.unitrading.broker

data class ContinuousContractOption(val symbol: String, val expiresAtMs: Long)

/** An explicit dated-contract selection for a broker's continuous chart. */
interface ContinuousContractBinding {
    suspend fun continuousContractOptions(symbol: String): List<ContinuousContractOption>
    suspend fun bindContinuousContract(symbol: String, contract: String)
}
