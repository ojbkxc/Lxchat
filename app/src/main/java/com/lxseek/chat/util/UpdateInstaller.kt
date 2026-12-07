package com.lxseek.chat.util

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.lxseek.chat.api.HttpClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale

/**
 * 强制/可选更新的安装引导（§12.11.5）。
 *
 * 渠道策略：
 * - **Play 安装来源**（installerPackageName == com.android.vending）→ 打开 Play 商店详情页。
 *   Play 版应使用 In-App Updates Immediate；本项目当前只构建 F-Droid/直装 flavor，
 *   引入 Play Core 会破坏 F-Droid 构建，故以商店引导替代（见修复文档遗留项）。
 * - **F-Droid / 直装** → 从签名清单给出的可信 URL 下载 APK：
 *   1. URL 必须 HTTPS + activate.lxseek.com（[UpdateConfig.isTrustedUrl]）；
 *   2. 清单必须提供合法 sha256（64 hex），下载后流式校验，不一致删除并拒绝安装；
 *   3. API 26+ 需要"允许安装未知应用"权限，未授权时跳系统设置页；
 *   4. 通过 FileProvider 交给系统安装器（系统还会校验 APK 签名证书与已装应用一致，
 *      低 versionCode 覆盖安装会被系统拒绝 = 降级防护）。
 * - 无法安全安装时（URL/sha 缺失、下载失败）回退打开官方更新页。
 *
 * 任何校验失败一律**拒绝安装**（fail-closed）。
 */
object UpdateInstaller {

    sealed class Outcome {
        /** 已拉起安装器或商店。 */
        data class LauncherStarted(val viaStore: Boolean) : Outcome()

        /** 需要用户在系统设置中允许"安装未知应用"；已尝试打开设置页。 */
        object InstallPermissionRequired : Outcome()

        /** 已打开官方更新页（无法安全直装时的回退）。 */
        data class OpenedUpdatePage(val url: String) : Outcome()

        /** 下载/校验/拉起失败。 */
        data class Failed(val reason: String) : Outcome()
    }

    /**
     * 执行更新流程。会进行网络下载（IO 线程），[onProgress] 在下载过程中回调
     * `(downloadedBytes, totalBytes)`（totalBytes <= 0 表示未知）。
     */
    suspend fun startUpdate(
        context: Context,
        info: UpdateInfo,
        onProgress: (downloaded: Long, total: Long) -> Unit = { _, _ -> },
    ): Outcome = withContext(Dispatchers.IO) {
        // 1. Play 渠道：引导到商店（In-App Updates 需 Play flavor，见类注释）。
        if (isInstalledFromPlay(context)) {
            return@withContext openStore(context)
        }

        // 2. 直装渠道：URL 不可信 → 官方更新页；URL 可信但清单未提供合法 sha256
        //    （如服务端尚未填 sha）→ 打开该可信 APK 链接由浏览器下载，仍拒绝直接安装。
        val sha256 = info.sha256.trim().lowercase(Locale.ROOT)
        if (!UpdateConfig.isTrustedUrl(info.url)) {
            DebugLog.w(TAG, "update url untrusted; opening official update page")
            return@withContext openUpdatePage(context, UpdateConfig.DEFAULT_UPDATE_PAGE)
        }
        if (!SHA256_HEX.matches(sha256)) {
            DebugLog.w(TAG, "update manifest has no valid sha256; opening trusted download url")
            return@withContext openUpdatePage(context, info.url)
        }

        // 3. 下载并校验（sha256 不一致会抛异常并删除文件）。
        val apk = try {
            downloadAndVerify(context, info, sha256, onProgress)
        } catch (e: Exception) {
            DebugLog.e(TAG, "update download/verify failed", e)
            return@withContext Outcome.Failed(e.message ?: "download_failed")
        }

        // 4. API 26+ 需要"安装未知应用"权限；未授权时引导去系统设置。
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !context.packageManager.canRequestPackageInstalls()
        ) {
            runCatching {
                context.startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:${context.packageName}"),
                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
            return@withContext Outcome.InstallPermissionRequired
        }

        // 5. 交给系统安装器（系统校验 APK 签名证书 + versionCode 降级拒绝）。
        try {
            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                apk,
            )
            val intent = Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, APK_MIME)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            Outcome.LauncherStarted(viaStore = false)
        } catch (e: Exception) {
            DebugLog.e(TAG, "failed to launch package installer", e)
            Outcome.Failed("installer_launch_failed")
        }
    }

    private fun isInstalledFromPlay(context: Context): Boolean {
        val installer = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                context.packageManager.getInstallSourceInfo(context.packageName).installingPackageName
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getInstallerPackageName(context.packageName)
            }
        } catch (_: Exception) {
            null
        }
        return installer == PLAY_STORE_INSTALLER
    }

    private fun openStore(context: Context): Outcome {
        val market = Intent(
            Intent.ACTION_VIEW,
            Uri.parse("market://details?id=${context.packageName}"),
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val web = Intent(
            Intent.ACTION_VIEW,
            Uri.parse("https://play.google.com/store/apps/details?id=${context.packageName}"),
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            context.startActivity(market)
            Outcome.LauncherStarted(viaStore = true)
        } catch (_: Exception) {
            runCatching { context.startActivity(web) }
            Outcome.LauncherStarted(viaStore = true)
        }
    }

    private fun openUpdatePage(context: Context, url: String): Outcome {
        val safeUrl = if (UpdateConfig.isTrustedUrl(url)) url else UpdateConfig.DEFAULT_UPDATE_PAGE
        return try {
            context.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(safeUrl))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            Outcome.OpenedUpdatePage(safeUrl)
        } catch (e: Exception) {
            DebugLog.e(TAG, "failed to open update page", e)
            Outcome.Failed("open_page_failed")
        }
    }

    /**
     * 下载 APK 到 `cacheDir/shared/updates/` 并校验 sha256。
     * 校验失败删除文件并抛 [IOException]；缓存命中（同名且 sha 一致）直接复用。
     */
    private fun downloadAndVerify(
        context: Context,
        info: UpdateInfo,
        expectedSha256: String,
        onProgress: (downloaded: Long, total: Long) -> Unit,
    ): File {
        val dir = File(context.cacheDir, "shared/updates").apply { mkdirs() }
        val safeVersion = info.version
            .replace(Regex("[^0-9A-Za-z._-]"), "_")
            .take(32)
            .ifBlank { "latest" }
        val dest = File(dir, "lxchat-$safeVersion.apk")
        if (dest.isFile && dest.length() > 0L && sha256Hex(dest) == expectedSha256) {
            return dest
        }

        val request = Request.Builder()
            .url(info.url)
            .header("Accept", "application/octet-stream")
            .build()
        HttpClient.updateClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            val body = response.body ?: throw IOException("empty_body")
            val total = body.contentLength().takeIf { it > 0L } ?: info.size
            val digest = MessageDigest.getInstance("SHA-256")
            body.byteStream().use { input ->
                dest.outputStream().use { output ->
                    val buffer = ByteArray(BUFFER_SIZE)
                    var downloaded = 0L
                    while (true) {
                        val read = input.read(buffer)
                        if (read == -1) break
                        digest.update(buffer, 0, read)
                        output.write(buffer, 0, read)
                        downloaded += read
                        onProgress(downloaded, total)
                    }
                }
            }
            val actual = digest.digest().toHex()
            if (actual != expectedSha256) {
                dest.delete()
                throw IOException("sha256_mismatch")
            }
        }
        return dest
    }

    private fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(BUFFER_SIZE)
            while (true) {
                val read = input.read(buffer)
                if (read == -1) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().toHex()
    }

    private fun ByteArray.toHex(): String = joinToString("") { byte ->
        (byte.toInt() and 0xFF).toString(16).padStart(2, '0')
    }

    private const val TAG = "UpdateInstaller"
    private const val PLAY_STORE_INSTALLER = "com.android.vending"
    private const val APK_MIME = "application/vnd.android.package-archive"
    private const val BUFFER_SIZE = 64 * 1024
    private val SHA256_HEX = Regex("^[0-9a-f]{64}$")
}
