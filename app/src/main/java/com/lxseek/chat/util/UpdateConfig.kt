package com.lxseek.chat.util

import com.lxseek.chat.BuildConfig

/**
 * 强制更新（§12.11）客户端常量。
 *
 * - 更新清单 `update.json` 由激活服务端 `update_manifest.go` 生成：签名内嵌在
 *   清单 `sig` 字段，客户端**先 Ed25519 验签规范化载荷、再信任任何字段**。
 * - 更新公钥与凭证 v2 公钥分离（不同的 Ed25519 密钥对）：更新私钥只放发版机，
 *   泄露可轮换（发新版并更新本常量），不影响凭证体系。
 * - release 构建要求 [PRODUCTION_UPDATE_PUBKEY_B64] 非空（`app/build.gradle.kts`
 *   发布门禁会提前失败）；debug 可用 `BuildConfig.LXCHAT_UPDATE_PUBKEY_B64`
 *   （gradle 属性注入）覆盖，便于本地联调测试清单。
 */
object UpdateConfig {

    /**
     * 生产更新签名公钥（raw 32 字节 Ed25519 public key 的 base64）。
     *
     * 对应服务端 `/etc/lxchat-activate/update-ed25519.json`；architect 已用
     * 私钥文件做密码学验证（sign/verify 闭环），与 `update.expected_public_key_b64`
     * 必须逐字节一致。公钥公开，可安全入库；私钥只存在于服务端。
     */
    const val PRODUCTION_UPDATE_PUBKEY_B64 = "lRk0W+2zMWpNYXyT5Yl2P0d2SIO1aXFVeiw4g1QrIYs="

    /** 更新清单地址（Go：`GET /lxchat/update.json`，`Cache-Control: no-store`）。 */
    const val MANIFEST_URL = "https://activate.lxseek.com/lxchat/update.json"

    /** 更新下载/说明页（清单 URL 不可信时的安全回退）。 */
    const val DEFAULT_UPDATE_PAGE = "https://activate.lxseek.com/lxchat/download"

    /** 清单 `product` 字段必须匹配的值（防跨产品清单混用）。 */
    const val PRODUCT = "lxchat"

    /**
     * 实际使用的更新公钥：BuildConfig 覆盖（gradle 属性 / local.properties 注入，
     * 用于 CI 发布与本地联调）优先；未注入时使用源码常量。
     */
    val publicKeyB64: String
        get() = BuildConfig.LXCHAT_UPDATE_PUBKEY_B64.trim().ifBlank {
            PRODUCTION_UPDATE_PUBKEY_B64.trim()
        }

    /**
     * 是否可信的更新 URL：必须 HTTPS 且 host 为 activate.lxseek.com
     * （更新清单/安装包与激活服务同域，走同一套证书 pin）。
     */
    fun isTrustedUrl(url: String): Boolean {
        if (url.isBlank()) return false
        val parsed = try {
            java.net.URI(url.trim())
        } catch (_: Exception) {
            return false
        }
        if (!parsed.scheme.equals("https", ignoreCase = true)) return false
        val host = parsed.host?.lowercase() ?: return false
        return host == TRUSTED_HOST
    }

    private const val TRUSTED_HOST = "activate.lxseek.com"
}
