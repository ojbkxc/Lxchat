package com.lxseek.chat.membership

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Debug
import com.lxseek.chat.BuildConfig
import com.lxseek.chat.util.DebugLog
import java.io.File
import java.security.MessageDigest

/**
 * 客户端完整性 / 反调试自检（design.md §12.9 M1/M2，缓解措施）。
 *
 * **不是根治**：被完全 patch 的客户端无法靠本地检测阻止。本类目标是提高
 * 重打包/注入成本，并与"服务端权威 + Ed25519 凭证 + 版本淘汰"组合使用。
 *
 * 检查项（release）：
 * 1. APK 签名证书 SHA-256 与构建注入的期望值匹配（防重签/二次打包）；
 * 2. 调试器附加（Debug.isDebuggerConnected / waitingForDebugger）；
 * 3. Frida 常见特征（/proc/self/maps、线程名）；
 * 4. Xposed 类加载检测。
 *
 * 任一失败 → [MembershipRuntime.setIntegrityTrusted] 置 false →
 * 付费门按 Free（fail-closed），直到干净环境重启。
 *
 * Play Integrity API 需要 Play Console 云项目 + 服务端校验端点，当前服务端
 * 未提供；本类保留扩展点，待服务端支持后接入（F-Droid 版按设计降级说明）。
 */
object SecurityIntegrity {

    private const val TAG = "SecurityIntegrity"

    data class Verdict(
        val trusted: Boolean,
        val reasons: List<String>,
    )

    fun evaluate(context: Context): Verdict {
        // Debug 构建允许调试器/注入，便于开发；release 严格检查。
        if (BuildConfig.DEBUG) return Verdict(true, emptyList())

        val reasons = mutableListOf<String>()
        if (!signatureMatches(context)) reasons += "apk_signature"
        if (debuggerAttached()) reasons += "debugger"
        if (fridaDetected()) reasons += "frida"
        if (xposedDetected()) reasons += "xposed"
        if (reasons.isNotEmpty()) {
            DebugLog.w(TAG, "integrity checks failed: $reasons")
        }
        return Verdict(reasons.isEmpty(), reasons)
    }

    /** 期望的签名证书 SHA-256 列表（逗号/空格/分号分隔，支持多渠道多证书）。 */
    private fun expectedFingerprints(): List<String> =
        BuildConfig.EXPECTED_SIGNATURE_SHA256
            .split(',', ' ', ';')
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }

    private fun signatureMatches(context: Context): Boolean {
        val expected = expectedFingerprints()
        // 未配置期望指纹 → fail-closed（release 构建门禁也会阻止这种包）。
        if (expected.isEmpty()) return false
        val actual = try {
            signingCertificateHashes(context)
        } catch (_: Throwable) {
            emptyList()
        }
        return actual.any { it in expected }
    }

    private fun signingCertificateHashes(context: Context): List<String> {
        val pm = context.packageManager
        val packageName = context.packageName
        val signatures: Array<android.content.pm.Signature> = if (
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
        ) {
            val info = pm.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES)
            val signingInfo = info.signingInfo ?: return emptyList()
            // 使用当前 APK 的实际签名证书（而非轮换历史），防重签/二次打包。
            signingInfo.apkContentsSigners
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(packageName, PackageManager.GET_SIGNATURES).signatures
                ?: return emptyList()
        }
        return signatures.mapNotNull { signature ->
            try {
                sha256Hex(signature.toByteArray())
            } catch (_: Throwable) {
                null
            }
        }
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val builder = StringBuilder(digest.size * 2)
        for (byte in digest) {
            val value = byte.toInt() and 0xFF
            builder.append(HEX[value ushr 4]).append(HEX[value and 0x0F])
        }
        return builder.toString()
    }

    private fun debuggerAttached(): Boolean = try {
        Debug.isDebuggerConnected() || Debug.waitingForDebugger()
    } catch (_: Throwable) {
        false
    }

    private fun fridaDetected(): Boolean = try {
        var detected = false
        val maps = File("/proc/self/maps")
        if (maps.canRead()) {
            val text = maps.readText().lowercase()
            detected = FRIDA_MAPS_MARKERS.any { text.contains(it) }
        }
        if (!detected) {
            detected = Thread.getAllStackTraces().keys.any { thread ->
                val name = thread.name.lowercase()
                FRIDA_THREAD_MARKERS.any { name.contains(it) }
            }
        }
        detected
    } catch (_: Throwable) {
        false
    }

    private fun xposedDetected(): Boolean =
        XPOSED_CLASSES.any { className ->
            try {
                Class.forName(className, false, null)
                true
            } catch (_: Throwable) {
                try {
                    Class.forName(className)
                    true
                } catch (_: Throwable) {
                    false
                }
            }
        }

    private val HEX = "0123456789abcdef".toCharArray()

    private val FRIDA_MAPS_MARKERS = listOf("frida", "linjector", "gadget")
    private val FRIDA_THREAD_MARKERS = listOf("gum-js-loop", "frida")
    private val XPOSED_CLASSES = listOf(
        "de.robv.android.xposed.XposedBridge",
        "de.robv.android.xposed.XposedHelpers",
    )
}
