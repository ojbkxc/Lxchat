package com.lxseek.chat.membership

import org.json.JSONObject

/**
 * 云端签名的会员凭证。激活成功后保存在本地，离线验证。
 *
 * 防破解原理（v2，design.md §12.2）：
 * - 凭证内容（deviceId + tier + expiry + source + issuedAt）由服务端
 *   **Ed25519 私钥**签名；App 只内置公钥，**无法伪造**。
 * - 篡改本地数据 → 验签失败 → 视为未激活。
 *
 * v1（HMAC-SHA256，共享密钥）仅用于存量凭证兼容：新客户端在
 * [LxchatV2Config.LEGACY_V1_ACCEPT_UNTIL_MS] 之后不再接受 v1，且 release
 * 构建不再提供任何本地 HMAC 签发能力。
 *
 * 二元制会员体系：[tier] 只有两态 —— `Free`（免费账户）与 `Premium`（付费账户）。
 * 历史上曾存在 `Pro`/`Enterprise` 多档，读取旧凭证时由 [MembershipTier.parse]
 * 统一归一化为 `Premium`（付费）。**注意**：归一化只发生在语义使用处，本类
 * 的序列化/验签始终使用原始字符串（签名基于原始 tier 值，改写会破坏验签）。
 *
 * 序列化使用 Android 自带的 `org.json.JSONObject`，不引入新依赖。
 */
data class SignedCredential(
    /** 绑定的设备身份证（[DeviceIdCard.getDeviceId]）。 */
    val deviceId: String,
    /** 会员等级：Free（免费）/ Premium（付费）。旧凭证可能仍是 Pro/Enterprise，使用前归一化。 */
    val tier: String,
    /** 过期时间（epoch millis）。 */
    val expiryTimestamp: Long,
    /** 来源：`activation_code` / `yipay` / `trial` / `restore`。 */
    val source: String,
    /** 签名：v1 = HMAC-SHA256 hex；v2 = Ed25519 base64（64 字节）。 */
    val signature: String,
    /**
     * 凭证版本：1 = HMAC-SHA256（存量兼容，仅到 [LxchatV2Config.LEGACY_V1_ACCEPT_UNTIL_MS]）；
     * 2 = Ed25519（新信任根，客户端只持公钥，无法伪造）。
     */
    val v: Int = 1,
    /** v2 签发时间（epoch millis）；v1 恒为 0。用于网络响应新鲜度/防重放校验。 */
    val issuedAt: Long = 0,
) {
    /** 序列化为 JSON 字符串，便于保存到 SharedPreferences。 */
    fun toJson(): String {
        val json = JSONObject()
        json.put(KEY_DEVICE_ID, deviceId)
        json.put(KEY_TIER, tier)
        json.put(KEY_EXPIRY, expiryTimestamp)
        json.put(KEY_SOURCE, source)
        json.put(KEY_SIGNATURE, signature)
        json.put(KEY_V, v)
        json.put(KEY_ISSUED_AT, issuedAt)
        return json.toString()
    }

    /**
     * v1 原始五字段 JSON（用于 `/api/verify` 请求，保持旧契约逐字节不变）。
     * 存储请用 [toJson]（额外携带 v/issuedAt）。
     */
    fun toV1Json(): String {
        val json = JSONObject()
        json.put(KEY_DEVICE_ID, deviceId)
        json.put(KEY_TIER, tier)
        json.put(KEY_EXPIRY, expiryTimestamp)
        json.put(KEY_SOURCE, source)
        json.put(KEY_SIGNATURE, signature)
        return json.toString()
    }

    /**
     * v2 wire 格式（与服端 `credential_v2` 一致），用于 `/api/verify` 请求。
     * 仅 v2 凭证可调用。
     */
    fun toV2Json(): String {
        require(v == LxchatV2.VERSION) { "toV2Json() requires a v2 credential" }
        val json = JSONObject()
        json.put("v", LxchatV2.VERSION)
        json.put("deviceId", deviceId)
        json.put("tier", tier)
        json.put("expiry", expiryTimestamp)
        json.put("source", source)
        json.put("issuedAt", issuedAt)
        json.put("sig", signature)
        return json.toString()
    }

    companion object {
        private const val KEY_DEVICE_ID = "deviceId"
        private const val KEY_TIER = "tier"
        private const val KEY_EXPIRY = "expiryTimestamp"
        private const val KEY_SOURCE = "source"
        private const val KEY_SIGNATURE = "signature"
        private const val KEY_V = "v"
        private const val KEY_ISSUED_AT = "issuedAt"

        /** 反序列化。任何字段缺失/类型不符返回 null，调用方按未激活处理。 */
        fun fromJson(json: String): SignedCredential? = try {
            val obj = JSONObject(json)
            SignedCredential(
                deviceId = obj.getString(KEY_DEVICE_ID),
                tier = obj.getString(KEY_TIER),
                expiryTimestamp = obj.getLong(KEY_EXPIRY),
                source = obj.getString(KEY_SOURCE),
                signature = obj.getString(KEY_SIGNATURE),
                // 旧版本存储没有 v/issuedAt 字段：默认 v1。
                v = obj.optInt(KEY_V, 1),
                issuedAt = obj.optLong(KEY_ISSUED_AT, 0L),
            )
        } catch (_: Exception) {
            null
        }

        /**
         * 对 v1 凭证内容做 HMAC-SHA256 签名，返回 hex 字符串。
         *
         * v2 凭证由服务端 Ed25519 私钥签名，客户端**禁止**本地签发（防破解）：
         * 传入 v==2 会抛 [IllegalArgumentException]。
         */
        fun sign(credential: SignedCredential, secretKey: String): String {
            require(credential.v != LxchatV2.VERSION) {
                "v2 credentials are Ed25519-signed by the server and must not be signed locally"
            }
            val payload = signedPayload(
                deviceId = credential.deviceId,
                tier = credential.tier,
                expiryTimestamp = credential.expiryTimestamp,
                source = credential.source,
            )
            return CryptoUtils.hmacSha256Hex(payload.toByteArray(Charsets.UTF_8), secretKey)
        }

        /**
         * 验证凭证签名（只验签名，不检查 deviceId 匹配或是否过期）。
         * - v1：HMAC-SHA256 常量时间比较（仅存量兼容）。
         * - v2：Ed25519 验签（客户端只持公钥）。
         */
        fun verify(
            credential: SignedCredential,
            secretKey: String,
            v2PublicKeyB64: String = LxchatV2Config.publicKeyB64,
        ): Boolean = when (credential.v) {
            LxchatV2.VERSION -> LxchatV2.verifySignature(credential, v2PublicKeyB64)
            else -> {
                val expected = sign(credential, secretKey)
                CryptoUtils.constantTimeEquals(expected, credential.signature)
            }
        }

        /** 拼接签名载荷。固定顺序，避免字段边界歧义。 */
        private fun signedPayload(
            deviceId: String,
            tier: String,
            expiryTimestamp: Long,
            source: String,
        ): String = "$deviceId|$tier|$expiryTimestamp|$source"
    }
}
