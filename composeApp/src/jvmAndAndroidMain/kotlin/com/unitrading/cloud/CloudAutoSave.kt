package com.unitrading.cloud

import com.unitrading.app.TradingRuntime
import kotlinx.coroutines.*

internal class CloudAutoSave(private val store: MobileLayoutStore, private val client: CommunityClient) {
    var report: ((String,String,Long,String) -> Unit)? = null
    private val links = LocalLayoutLinks(store)
    private val sent = mutableMapOf<String,Pair<LocalLink,ByteArray>>()
    private var previous: Long? = null
    suspend fun run(runtime: TradingRuntime, phone: Boolean, idle: () -> Boolean) {
        while (currentCoroutineContext().isActive) {
            delay(30 * 60_000L)
            if (!idle()) continue
            val save = runtime.desktopWorkspaceSaver ?: continue
            try {
                tick(phone,{ idle() && save === runtime.desktopWorkspaceSaver },save)
            } catch(e: CancellationException) { throw e }
            catch (_: Exception) { /* A failed flush never authorizes an upload. */ }
        }
    }
    suspend fun tick(phone: Boolean, idle: () -> Boolean, flush: suspend () -> Boolean) {
        val epoch = client.sessionId() ?: return
        val owner = client.user
        if (epoch != previous) { sent.clear(); previous = epoch }
        fun live() = idle() && client.sessionId() == epoch && client.user == owner
        if (owner.isBlank() || !live()) return
        val enabled = links.load(owner).filterValues { it.automatic }
        if (enabled.isEmpty() || !flush() || !live()) return
        for ((id,b) in enabled) {
            if (!live()) return
            fun valid() = live() && links.load(owner)[id] == b
            if (!valid()) continue
            try {
                val (archive, hash) = withContext(Dispatchers.Default) {
                    val files = CloudArchive(b.flags,store.capture(b.flags)).transplant(id,"main",emptyMap(),phone)
                    val data = CloudArchive(b.flags,files)
                    data to java.security.MessageDigest.getInstance("SHA-256").digest(data.encode())
                }
                if (sent[id]?.let { it.first==b && it.second.contentEquals(hash) } == true || !valid()) continue
                report?.invoke(id,b.title,epoch,"saving")
                val revision = withContext(Dispatchers.IO) { client.save(b.title,b.revision,archive,epoch) { valid() } }
                val next = b.copy(revision=revision)
                withContext(Dispatchers.IO) { store.marks.saved(revision,archive) }
                if (client.sessionId()==epoch && links.replace(owner,id,b,next)) sent[id]=next to hash
                report?.invoke(id,b.title,epoch,"")
            } catch (e: CancellationException) { report?.invoke(id,b.title,epoch,""); throw e }
            catch (_: Exception) {
                report?.invoke(id,b.title,epoch,"failed")
                if (valid()) links.replace(owner,id,b,b.copy(automatic=false))
            }
        }
    }
}
