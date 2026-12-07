package com.lxseek.chat.membership

import com.lxseek.chat.BuildConfig

/**
 * lxchat 凭证 v2（Ed25519）的客户端配置（design.md §12.2/§12.3）。
 *
 * 安全模型：
 * - 生产环境**只内置公钥**（raw 32-byte Ed25519 public key 的 base64），
 *   私钥仅存在于服务端 `/etc/lxchat-activate/lxchat-ed25519.json`。
 * - 客户端无法伪造 v2 凭证；反编译 APK 只能拿到公钥。
 * - 旧的 v1 HMAC 凭证仅作存量兼容，且有编译期淘汰时间点。
 */
object LxchatV2Config {

    /**
     * 生产 Ed25519 公钥（base64，raw 32 字节）。
     *
     * 由服务端任务 #4 生成密钥对后填入；**release 构建门禁会拒绝空值**
     * （见 app/build.gradle.kts）。禁止在客户端放置任何私钥。
     */
    const val PRODUCTION_PUBLIC_KEY_B64 = ""

    /**
     * 实际使用的公钥：BuildConfig 覆盖（gradle 属性 / local.properties 注入，
     * 用于 CI 发布与本地联调）优先；未注入时使用源码常量。
     * 公钥非机密，注入仅便于在不提交常量时也能产出可验签的 release 包。
     */
    val publicKeyB64: String
        get() = BuildConfig.LXCHAT_V2_PUBKEY_B64.trim().ifBlank {
            PRODUCTION_PUBLIC_KEY_B64.trim()
        }

    /** 生产公钥是否已内置（源码常量；注入的 BuildConfig 覆盖见 [publicKeyB64]）。 */
    val isProductionKeyConfigured: Boolean
        get() = publicKeyB64.isNotBlank()

    /**
     * 响应新鲜度窗口（§12.8 T4）：网络响应里的 `issuedAt` 与本地可信时间
     * 偏差超过 ±5 分钟视为过期/重放响应，拒绝采用。
     */
    const val RESPONSE_FRESHNESS_WINDOW_MS = 5L * 60L * 1000L

    /**
     * v1 HMAC 凭证的本地离线接受截止时间（§12.3 策略 3）。
     * 2027-06-01T00:00:00Z（发版后约 180 天）；到期后 v1 一律判无效，
     * 必须联网获取 v2 凭证。
     */
    const val LEGACY_V1_ACCEPT_UNTIL_MS = 1_811_808_000_000L
}
