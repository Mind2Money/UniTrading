package com.unitrading.ui

import androidx.compose.runtime.*
import com.unitrading.app.*

/** A display projection of the existing local snapshot. No broker queries and no order hooks. */
internal fun CopyView.roleFor(key: CopyAccount, english: Boolean): String? {
    val group = groups.firstOrNull { g -> g.master == key || g.followers.any { it.account == key } } ?: return null
    if (group.master != key) return if (english) "Follower · Manual entry locked" else "跟随账户 · 手动开仓受限"
    if (group.id in preparing) return if (english) "Leader · Preparing" else "跟单主账户 · 准备中"
    if (group.id !in active) return if (english) "Leader · Inactive" else "跟单主账户 · 未运行"
    val running = runningFollowers[group.id].orEmpty()
    val faults = copyFaults()
    if (group.members().any { it in faults })
        return if (english) "Leader · Check Copy" else "跟单主账户 · 待核对"
    return if (english) "Leader · ${running.size} following" else "跟单主账户 · ${running.size} 个跟随"
}

@Composable
internal fun ticketRole(copy: CopyController, broker: String, account: String): String? {
    val snapshot = copy.state.collectAsState()
    val english = LocalLanguage.current == UiLanguage.ENGLISH
    return remember(snapshot, broker, account, english) {
        val key = CopyAccount(broker, account)
        derivedStateOf { snapshot.value.roleFor(key, english) }
    }.value
}
