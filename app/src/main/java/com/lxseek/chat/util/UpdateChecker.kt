package com.lxseek.chat.util

import com.lxseek.chat.api.HttpClient
import com.lxseek.chat.membership.Ed25519Verifier
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONObject
import java.nio.charset.StandardCharsets

/**
 * 更新信息（已通过签名清单校验）。
 *
 * @property version 清单 `version`（最新版本）。
 * @property url 安装包下载地址（可信域校验后；不可信时回退更新页）。
 * @property body 发版说明（服务端清单当前不含 notes，保持空串）。
 * @property minSupportedVersion 清单 `min_supported_version`。
 * @property isForced `currentVersion < minSupportedVersion` → 强制更新，UI 不可跳过。
 * @property sha256 安装包 SHA-256（64 hex，小写）；为空表示清单未提供（不可直接安装）。
 * @property size 安装包字节数；0 = 未知（服务端清单未提供，下载时以 Content-Length 为准）。
 */
data class UpdateInfo(
    val version: String,
    val url: String,
    val body: String,
    val minSupportedVersion: String = "",
    val isForced: Boolean = false,
    val sha256: String = "",
    val size: Long = 0L,
)

/**
 * 强制更新检查（§12.11.3/§12.11.5）。
 *
 * **契约以服务端 `update_manifest.go` 为准**（单一 `/lxchat/update.json`，签名内嵌）：
 * ```json
 * {"product":"lxchat","version":"1.1.2","min_supported_version":"1.1.0",
 *  "url":"https://activate.lxseek.com/lxchat/update/files/lxchat-1.1.2-arm64.apk",
 *  "sha256":"<hex>","sig":"<base64 Ed25519>"}
 * ```
 * 签名载荷逐字节：`update|{product}|{version}|{min_supported_version}|{url}|{sha256}`
 * （UTF-8，`|` 分隔）。客户端**先用内置更新公钥验签该载荷，再信任任何字段**；
 * 验签失败一律拒绝更新（防伪造更新源推送破解版）。
 *
 * 其它写死约束：
 * - 清单 `product` 必须是 "lxchat"（防跨产品清单混用）。
 * - 拒绝低于当前版本或历史最高版本的清单（防回滚/降级攻击）。
 * - 安装包 URL 必须 HTTPS + activate.lxseek.com，否则回退官方更新页；下载后
 *   还必须校验清单 `sha256`（见 [UpdateInstaller]）。
 * - 公钥未配置（空串）时 fail-closed：视为无更新（release 构建由发布门禁保证非空）。
 */
object UpdateChecker {

    private const val TAG = "UpdateChecker"

    /** 进程内见过的最高版本（防降级；进程重启后重置）。 */
    @Volatile
    private var highestSeenVersion: String? = null

    /**
     * 拉取签名清单并评估是否有更新；网络/验签/解析失败一律返回 null（不打扰用户）。
     * 强制更新（`current < min`）即使版本号等于当前版本也会返回。
     */
    suspend fun check(currentVersion: String): UpdateInfo? = withContext(Dispatchers.IO) {
        try {
            val body = httpGet(UpdateConfig.MANIFEST_URL) ?: return@withContext null
            val info = evaluateManifest(body, currentVersion)
            if (info == null) {
                DebugLog.w(TAG, "update check rejected (signature/manifest/version)")
            }
            info
        } catch (e: Exception) {
            DebugLog.w(TAG, "update check failed", e)
            null
        }
    }

    /**
     * 纯函数：验签 + 解析 + 版本判定（可单测）。
     *
     * @param rawManifest `/lxchat/update.json` 的原始 JSON 文本。
     * @param currentVersion 当前 `versionName`。
     * @param publicKeyB64 更新签名公钥（测试可注入；默认取 [UpdateConfig.publicKeyB64]）。
     * @return 有更新时返回 [UpdateInfo]，否则 null。
     */
    fun evaluateManifest(
        rawManifest: String,
        currentVersion: String,
        publicKeyB64: String = UpdateConfig.publicKeyB64,
    ): UpdateInfo? {
        if (publicKeyB64.isBlank() || rawManifest.isBlank()) return null

        // 1. 解析。注意：验签载荷必须使用**原始字段值**（服务端按配置原样签名，
        //    不做 trim / 去 "v" 前缀），任何规范化都会导致验签失败。
        val obj = try {
            JSONObject(rawManifest)
        } catch (_: Exception) {
            return null
        }
        val rawProduct = obj.optString("product", "")
        val rawVersion = obj.optString("version", "")
        val rawMinVersion = obj.optString("min_supported_version", "")
        val rawUrl = obj.optString("url", "")
        val rawSha = obj.optString("sha256", "")
        val sig = obj.optString("sig", "").trim()
        if (rawProduct.isBlank() || rawVersion.isBlank() || sig.isBlank()) return null
        if (!rawProduct.trim().equals(UpdateConfig.PRODUCT, ignoreCase = true)) return null

        // 2. 先验签规范化载荷（与服务端 SignManifest 逐字节一致），再信任字段。
        val payload = manifestPayload(rawProduct, rawVersion, rawMinVersion, rawUrl, rawSha)
        if (!Ed25519Verifier.verify(publicKeyB64, payload.toByteArray(StandardCharsets.UTF_8), sig)) {
            return null
        }

        // 3. 验签通过后才规范化用于版本比较/展示。
        val version = rawVersion.trim().removePrefix("v")
        val minVersion = rawMinVersion.trim().removePrefix("v")
        val sha = rawSha.trim().lowercase()

        // 4. 防降级：拒绝低于当前版本或历史最高版本的清单。
        if (compareVersions(version, currentVersion) < 0) return null
        highestSeenVersion?.let { highest ->
            if (compareVersions(version, highest) < 0) return null
        }

        // 5. 强制更新：current < min（即使 latest 与 current 相同也要拦截）。
        val forced = minVersion.isNotBlank() && compareVersions(currentVersion, minVersion) < 0
        if (!forced && compareVersions(version, currentVersion) <= 0) return null

        // 记录见过的最高版本（仅在校验通过后更新）。
        val highest = highestSeenVersion
        if (highest == null || compareVersions(version, highest) > 0) {
            highestSeenVersion = version
        }

        // 6. URL / sha256 校验：不可信域回退官方更新页；sha 非法则不可直接安装。
        val url = if (UpdateConfig.isTrustedUrl(rawUrl)) rawUrl else UpdateConfig.DEFAULT_UPDATE_PAGE
        val validSha = sha.matches(SHA256_HEX)

        return UpdateInfo(
            version = version,
            url = url,
            body = obj.optString("notes", ""),
            minSupportedVersion = minVersion,
            isForced = forced,
            sha256 = if (validSha) sha else "",
            size = 0L,
        )
    }

    /** 签名载荷（与服务端 `updateManifestPayload` 逐字节一致）。 */
    fun manifestPayload(
        product: String,
        version: String,
        minSupportedVersion: String,
        url: String,
        sha256: String,
    ): String = "update|$product|$version|$minSupportedVersion|$url|$sha256"

    /** 测试用：重置防降级记忆。 */
    fun resetHighestSeenVersion() {
        highestSeenVersion = null
    }

    private fun httpGet(url: String): String? {
        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .header("Cache-Control", "no-cache")
            .build()
        return HttpClient.updateClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return null
            response.body?.string()
        }
    }

    /**
     * 比较两个版本号（e.g. "1.0.10" vs "1.0.9"）。
     * 返回正数表示 [a] > [b]，负数表示 [a] < [b]，0 表示相等。
     * 非数字段按 0 处理；段数不同时缺省段按 0 比较。
     */
    fun compareVersions(a: String, b: String): Int {
        val partsA = a.trim().removePrefix("v").split(".")
        val partsB = b.trim().removePrefix("v").split(".")
        val maxLen = maxOf(partsA.size, partsB.size)
        for (i in 0 until maxLen) {
            val va = partsA.getOrNull(i)?.toIntOrNull() ?: 0
            val vb = partsB.getOrNull(i)?.toIntOrNull() ?: 0
            if (va != vb) return va - vb
        }
        return 0
    }

    private val SHA256_HEX = Regex("^[0-9a-f]{64}$")
}
