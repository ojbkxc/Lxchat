package com.lxseek.chat.membership

import org.json.JSONObject
import java.nio.charset.StandardCharsets
import kotlin.math.abs

/**
 * lxchat 凭证 v2：Ed25519 验签与响应防重放（design.md §12.2/§12.8 T4）。
 *
 * Wire schema（服务端 `credential_v2`，camelCase）：
 * ```json
 * {"v":2,"deviceId":"<32hex>","tier":"Premium","expiry":<ms>,
 *  "source":"trial|activation_code|yipay|restore","issuedAt":<ms>,"sig":"<base64 64B>"}
 * ```
 * 签名载荷逐字节：
 * `{deviceId}|{tier}|{expiry}|{source}|{issued_at}|v2`（UTF-8，`|` 分隔）。
 *
 * 使用 BouncyCastle lightweight API（不注册 JCA Provider），兼容 Android
 * minSdk 24（平台 Ed25519 需 API 33+）。
 */
object LxchatV2 {

    const val VERSION = 2

    /** v2 允许的 source 枚举（与 v1 一致）。 */
    val ALLOWED_SOURCES: Set<String> = setOf("trial", "activation_code", "yipay", "restore")

    private const val PAYLOAD_SUFFIX = "v2"

    /** 已见过的响应签名（防同一响应被重复采用）；有界 LRU，避免内存增长。 */
    private const val MAX_SEEN_SIGNATURES = 128
    private val seenResponseSignatures = LinkedHashSet<String>()

    /** 逐字节签名载荷（禁止任何格式化差异）。 */
    fun payload(credential: SignedCredential): ByteArray =
        ("${credential.deviceId}|${credential.tier}|${credential.expiryTimestamp}|" +
            "${credential.source}|${credential.issuedAt}|$PAYLOAD_SUFFIX")
            .toByteArray(StandardCharsets.UTF_8)

    /**
     * 解析服务端 `credential_v2` JSON。字段缺失/类型不符/v!=2 返回 null。
     */
    fun parseWire(obj: JSONObject?): SignedCredential? {
        if (obj == null) return null
        if (obj.optInt("v", -1) != VERSION) return null
        val deviceId = obj.optString("deviceId", "")
        val tier = obj.optString("tier", "")
        val expiry = obj.optLong("expiry", 0L)
        val source = obj.optString("source", "")
        val issuedAt = obj.optLong("issuedAt", 0L)
        val sig = obj.optString("sig", "")
        if (deviceId.isBlank() || tier.isBlank() || expiry <= 0L ||
            source.isBlank() || issuedAt <= 0L || sig.isBlank()
        ) {
            return null
        }
        return SignedCredential(
            deviceId = deviceId,
            tier = tier,
            expiryTimestamp = expiry,
            source = source,
            signature = sig,
            v = VERSION,
            issuedAt = issuedAt,
        )
    }

    /**
     * 仅校验 Ed25519 签名（不检查设备/过期/来源；由调用方负责）。
     * 任何解析/验签异常一律返回 false（fail-closed）。
     */
    fun verifySignature(credential: SignedCredential, publicKeyB64: String): Boolean {
        if (credential.v != VERSION) return false
        return Ed25519Verifier.verify(publicKeyB64, payload(credential), credential.signature)
    }

    /** 响应新鲜度：issuedAt 与本地可信时间偏差不超过 ±[LxchatV2Config.RESPONSE_FRESHNESS_WINDOW_MS]。 */
    fun isFresh(nowMs: Long, issuedAtMs: Long): Boolean =
        issuedAtMs > 0L && abs(nowMs - issuedAtMs) <= LxchatV2Config.RESPONSE_FRESHNESS_WINDOW_MS

    /**
     * 是否采用一条来自网络的 v2 凭证：
     * v==2、设备匹配、source 白名单、未过期、响应新鲜、Ed25519 验签通过，
     * 且（可选）该响应签名未被使用过（防重放）。
     */
    fun acceptNetworkCredential(
        credential: SignedCredential,
        expectedDeviceId: String,
        nowMs: Long,
        publicKeyB64: String = LxchatV2Config.publicKeyB64,
        enforceFreshness: Boolean = true,
        consumeReplay: Boolean = true,
    ): Boolean {
        if (credential.v != VERSION) return false
        if (credential.deviceId != expectedDeviceId) return false
        if (credential.source !in ALLOWED_SOURCES) return false
        if (credential.expiryTimestamp <= nowMs) return false
        if (enforceFreshness && !isFresh(nowMs, credential.issuedAt)) return false
        if (!verifySignature(credential, publicKeyB64)) return false
        if (consumeReplay && !markResponseSeen(credential.signature)) return false
        return true
    }

    /**
     * 记录一个响应签名；若已存在返回 false（重复响应/重放）。
     * 有界（最多 [MAX_SEEN_SIGNATURES] 条），仅用于进程内短期防重放。
     */
    @Synchronized
    fun markResponseSeen(signature: String): Boolean {
        if (signature.isBlank()) return false
        if (!seenResponseSignatures.add(signature)) return false
        if (seenResponseSignatures.size > MAX_SEEN_SIGNATURES) {
            val iterator = seenResponseSignatures.iterator()
            if (iterator.hasNext()) {
                iterator.next()
                iterator.remove()
            }
        }
        return true
    }

    /** 测试用：清空防重放集合。 */
    @Synchronized
    fun resetReplayCache() {
        seenResponseSignatures.clear()
    }
}
