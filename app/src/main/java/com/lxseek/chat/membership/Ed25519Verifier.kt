package com.lxseek.chat.membership

import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import org.bouncycastle.util.encoders.Base64

/**
 * 单一 Ed25519 验签实现（BouncyCastle lightweight API）。
 *
 * 用于：
 * - lxchat 凭证 v2（[LxchatV2]）
 * - 强制更新清单 `update.json` 的 `sig`（[com.lxseek.chat.util.UpdateChecker]）
 *
 * 公钥为 raw 32 字节 Ed25519 public key 的 base64；签名为 64 字节 detached
 * signature 的 base64。任何解析/验签异常一律返回 false（fail-closed）。
 */
object Ed25519Verifier {

    private const val KEY_BYTES = 32
    private const val SIG_BYTES = 64

    fun verify(publicKeyB64: String, message: ByteArray, signatureB64: String): Boolean {
        if (publicKeyB64.isBlank() || signatureB64.isBlank()) return false
        return try {
            val key = Base64.decode(publicKeyB64)
            if (key.size != KEY_BYTES) return false
            val signature = Base64.decode(signatureB64)
            if (signature.size != SIG_BYTES) return false

            val verifier = Ed25519Signer()
            verifier.init(false, Ed25519PublicKeyParameters(key, 0))
            verifier.update(message, 0, message.size)
            verifier.verifySignature(signature)
        } catch (_: Exception) {
            false
        }
    }
}
