package com.unitrading.chart.pine

import java.nio.ByteBuffer
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Both values must come from trusted metadata, not from the incoming file. */
internal data class PineArtifactId(val script: Long, val revision: Long) {
    init { require(script > 0 && revision > 0) }
}

internal class PineArtifactRejected : IllegalArgumentException("指标包不可用，请核对版本与使用许可")

/**
 * Phase 1, JVM/Android only. Trusted local producer, no upload or licensing protocol.
 * The producer must provide a fresh AES key per artifact. Keep the signing key outside the player.
 * The caller must independently supply the trusted verification key and authorized artifact id.
 * The receiver never goes through the text parser, source cache or the saved-script store.
 */
internal object ProtectedPine {
    private const val MAGIC = 0x55545031 // UTP1
    private const val ENGINE = 1 // bump for incompatible compiler/runtime changes
    private const val HEADER = 4 + 4 + 8 + 8 + 12 + 4
    private const val TAG = 16
    private const val MAX_SIGNATURE = 128
    private const val SIGNATURE = "SHA256withECDSA"
    private const val CIPHER = "AES/GCM/NoPadding"

    fun pack(script: PineScript, id: PineArtifactId, key: SecretKey, signer: PrivateKey): ByteArray {
        val bytes = PineProgramCodec.encode(script.program)
        val body: ByteArray
        val header: ByteArray
        try {
            val cipher = Cipher.getInstance(CIPHER)
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val nonce = cipher.iv
            require(nonce.size == 12)
            header = ByteBuffer.allocate(HEADER).putInt(MAGIC).putInt(ENGINE)
                .putLong(id.script).putLong(id.revision).put(nonce).putInt(bytes.size + TAG).array()
            cipher.updateAAD(header)
            body = cipher.doFinal(bytes)
            check(body.size == bytes.size + TAG)
        } finally { bytes.fill(0) }
        val signature = Signature.getInstance(SIGNATURE).run {
            initSign(signer)
            update(header)
            update(body)
            sign()
        }
        require(signature.size in 1..MAX_SIGNATURE)
        return header + body + signature
    }

    fun open(packet: ByteArray, expected: PineArtifactId, key: SecretKey, trustedSigner: PublicKey): PineScript {
        try {
            require(packet.size in (HEADER + TAG + 1)..(HEADER + PineProgramCodec.MAX_BYTES + TAG + MAX_SIGNATURE))
            val bytes = packet.copyOf()
            val input = ByteBuffer.wrap(bytes)
            require(input.int == MAGIC && input.int == ENGINE)
            require(input.long == expected.script && input.long == expected.revision)
            val nonce = ByteArray(12).also { input.get(it) }
            val size = input.int
            require(size in (TAG + 1)..(PineProgramCodec.MAX_BYTES + TAG))
            val signed = HEADER + size
            val signatureSize = bytes.size - signed
            require(signatureSize in 1..MAX_SIGNATURE)
            val valid = Signature.getInstance(SIGNATURE).run {
                initVerify(trustedSigner)
                update(bytes, 0, signed)
                verify(bytes, signed, signatureSize)
            }
            require(valid)
            val cipher = Cipher.getInstance(CIPHER)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG * 8, nonce))
            cipher.updateAAD(bytes, 0, HEADER)
            val plain = cipher.doFinal(bytes, HEADER, size)
            val program = try { PineProgramCodec.decode(plain) } finally { plain.fill(0) }
            return compilePineProgram(program)
        } catch (_: Exception) {
            // Never include compiler details, literals or internal names in a load error.
            throw PineArtifactRejected()
        }
    }
}
