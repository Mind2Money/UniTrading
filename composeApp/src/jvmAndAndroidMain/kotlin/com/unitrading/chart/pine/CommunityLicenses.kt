package com.unitrading.chart.pine

import com.unitrading.ui.CommunityPine
import com.unitrading.ui.PineHttpError
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import java.nio.ByteBuffer
import java.security.*
import java.security.spec.MGF1ParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.spec.OAEPParameterSpec
import javax.crypto.spec.PSource
import javax.crypto.spec.SecretKeySpec

internal fun CommunityPine.enableLicenses(): CommunityPine = apply {
    val player = CommunityLicenses(this)
    protection = player
    activePineLicenses.value = player
}

/** Process-local license, bound to the authenticated community epoch and a fresh RSA receiver.
 * Public verification key comes from a separate authenticated HTTPS request, never the packet.
 * Never persist a packet, decrypted program, wrapped key, or license in a layout.
 */
internal class CommunityLicenses(
    private val api: CommunityPine,
    private val wall: () -> Long = System::currentTimeMillis,
    private val elapsed: () -> Long = { System.nanoTime() / 1_000_000 }
) : PineLicenses {
    private class Lease(val epoch: Long, val code: PineScript, val start: Long, val ttl: Long,
                        val startedAt: Long, val renewAfter: Long, val digest: ByteArray)
    private val leases = ConcurrentHashMap<Long, Lease>()
    private val locks = Array(16) { Mutex() }
    private val trustLock = Mutex()
    private var trust: Pair<Long, PublicKey>? = null
    private val receiver by lazy { KeyPairGenerator.getInstance("RSA").run { initialize(2048); generateKeyPair() } }
    private val random = SecureRandom()
    private fun b64(bytes: ByteArray) = Base64.getEncoder().encodeToString(bytes)
    private fun decode(value: String) = Base64.getDecoder().decode(value)
    override fun encode(script: PineScript): String {
        val raw = PineProgramCodec.encode(script.program)
        return try { b64(raw) } finally { raw.fill(0) }
    }

    private fun live(item: Lease) = item.epoch == api.session() &&
        elapsed() - item.start in 0 until item.ttl && wall() - item.startedAt in 0 until item.ttl

    override fun valid(id: Long, script: PineScript): Boolean {
        val lease = leases[id] ?: return false
        if (!live(lease)) {
            leases.remove(id, lease)
            return false
        }
        return lease.code === script
    }
    override fun invalidate(id: Long) { leases.remove(id) }
    private suspend fun signer(epoch: Long): PublicKey = trustLock.withLock {
        trust?.takeIf { it.first == epoch }?.second ?: run {
            val key = api.call(epoch, "pine-trust", buildJsonObject {})
            KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(decode(key))).also {
                trust = epoch to it
            }
        }
    }

    override suspend fun resolve(id: Long): PineScript = withContext(Dispatchers.IO) {
        locks[(id % locks.size).toInt()].withLock {
            val epoch = api.session() ?: unavailablePine()
            val old = leases[id]?.takeIf(::live)
            if (old != null && elapsed() < old.renewAfter) return@withLock old.code
            leases.entries.forEach { if (!live(it.value)) leases.remove(it.key, it.value) }
            try {
                val fresh = request(epoch, id, old)
                if (!live(fresh)) unavailablePine()
                leases[id] = fresh
                fresh.code
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                // Only transient communication failures may use the remainder of a signed grant.
                if (old != null && live(old) && (e is java.io.IOException ||
                        e is PineHttpError && (e.status == 429 || e.status >= 500))) {
                    leases[id] = Lease(epoch,old.code,old.start,old.ttl,old.startedAt,elapsed()+30_000,old.digest)
                    return@withLock old.code
                }
                leases.remove(id)
                unavailablePine()
            }
        }
    }

    private suspend fun request(epoch: Long, id: Long, old: Lease?): Lease {
        val signer = signer(epoch)
        val nonce = ByteArray(32).also(random::nextBytes)
        val body = buildJsonObject {
            put("id",id); put("client", b64(receiver.public.encoded)); put("challenge", b64(nonce))
        }
        val start = elapsed()
        val startedAt = wall()
        val data = Json.parseToJsonElement(api.call(epoch,"pine-license",body)).jsonObject
        fun field(name: String) = data.getValue(name).jsonPrimitive.content
        val packet = decode(field("packet"))
        val encrypted = decode(field("key"))
        val issued = field("issued").toLong()
        val expires = field("expires").toLong()
        val device = field("device")
        require(issued in 1..253402300799L && expires - issued in 1..900 &&
            encrypted.size == 256 && device.matches(Regex("[0-9a-f]{24}")))
        val fingerprint = MessageDigest.getInstance("SHA-256").digest(packet)
        val proof = ByteBuffer.allocate(28).putInt(0x55544c31).putLong(id).putLong(issued).putLong(expires).array()
        require(Signature.getInstance("SHA256withECDSA").run {
            initVerify(signer)
            update(proof); update(nonce); update(fingerprint); update(encrypted); update(device.encodeToByteArray())
            verify(decode(field("proof")))
        })
        val raw = Cipher.getInstance("RSA/ECB/OAEPWithSHA-256AndMGF1Padding").run {
            init(Cipher.DECRYPT_MODE, receiver.private,
                OAEPParameterSpec("SHA-256","MGF1",MGF1ParameterSpec.SHA256,PSource.PSpecified.DEFAULT))
            doFinal(encrypted)
        }
        val code = try {
            require(raw.size == 32)
            if (old == null) ProtectedPine.open(packet,PineArtifactId(id,1),SecretKeySpec(raw,"AES"),signer)
            else { require(fingerprint.contentEquals(old.digest)); old.code }
        } finally { raw.fill(0) }
        val ttl = (expires - issued) * 1000L
        return Lease(epoch,code,start,ttl,startedAt,start + if (ttl > 120_000L) ttl - 60_000L else ttl,fingerprint)
    }
}
