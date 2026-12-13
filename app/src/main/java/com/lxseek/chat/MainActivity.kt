package com.lxseek.chat

import com.lxseek.chat.BuildConfig
import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.StrictMode
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.runtime.key
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import com.lxseek.chat.ui.theme.LxDesign
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.AccessibilityManager
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.lxseek.chat.ui.settings.RatingForm
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.lxseek.chat.data.SettingsManager
import com.lxseek.chat.membership.ActivationManager
import com.lxseek.chat.membership.ActivationResult
import com.lxseek.chat.membership.LocalMembershipProvider
import com.lxseek.chat.membership.MembershipTier
import com.lxseek.chat.membership.PendingOrderStore
import com.lxseek.chat.membership.RemoteCloudApi
import com.lxseek.chat.membership.SecurityIntegrity
import com.lxseek.chat.membership.YipayCallbackResult
import com.lxseek.chat.membership.YipayConfig
import com.lxseek.chat.membership.YipayPaymentManager
import com.lxseek.chat.service.LxChatForegroundService
import com.lxseek.chat.service.AppForegroundTracker
import com.lxseek.chat.data.local.ChatDatabase
import com.lxseek.chat.ui.chat.ChatApp
import com.lxseek.chat.ui.chat.FullScreenMediaViewer
import com.lxseek.chat.ui.chat.AskUserQuestionPanel
import com.lxseek.chat.ui.chat.McpElicitationPanel
import com.lxseek.chat.ui.chat.message.ChatMarkdownCodeBlock
import com.lxseek.chat.ui.onboarding.WelcomeScreen
import com.lxseek.chat.ui.motion.LocalLxChatMotionPolicy
import com.lxseek.chat.ui.motion.ProvideLxChatMotionPolicy
import com.lxseek.chat.ui.settings.SettingsScreen
import com.lxseek.chat.ui.tasks.TaskHistoryPreviewPhase
import com.lxseek.chat.ui.tasks.TaskHistoryPreviewState
import com.lxseek.chat.ui.tasks.TaskHistoryPreviewStateSaver
import com.lxseek.chat.ui.theme.LxChatTheme
import com.lxseek.chat.util.CrashReporter
import com.lxseek.chat.util.UpdateGate
import com.lxseek.chat.util.UpdateInfo
import com.lxseek.chat.util.UpdateInstaller
import com.lxseek.chat.viewmodel.ChatViewModel
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import com.lxseek.chat.util.DebugLog
import com.lxseek.chat.share.InboundImageBridge

class MainActivity : ComponentActivity() {

    private val notificationConversationId = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)
    internal val pendingNotificationForSharedImage: kotlinx.coroutines.flow.StateFlow<String?> get() = notificationConversationId
    internal var sharedImageOwner = java.util.UUID.randomUUID().toString()
        private set

    /** Yipay callback result surfaced to the UI (Snackbar). Reset to Idle after consumption. */
    private val yipayCallbackResult = kotlinx.coroutines.flow.MutableStateFlow<YipayCallbackResult>(YipayCallbackResult.Idle)

    /**
     * M2/B4：Yipay 激活的按订单去重状态（DeepLink 与 onResume 共用）。
     *
     * 每个 out_trade_no 在本进程内记录尝试次数/结果，避免 DeepLink 与 onResume
     * 同时触发导致服务端重复加时长；可重试失败允许冷却后最多再试一次。
     */
    private class YipayOrderAttempt {
        var inFlight: Boolean = false
        var attempts: Int = 0
        var lastAttemptAtElapsed: Long = 0L
        var lastResult: ActivationResult? = null
    }

    private val yipayOrderAttempts = mutableMapOf<String, YipayOrderAttempt>()

    companion object {
        const val EXTRA_CONVERSATION_ID = "com.lxseek.chat.extra.CONVERSATION_ID"
        /** DeepLink host for the Yipay return_url: lxchat://yipay-callback */
        private const val YIPAY_CALLBACK_HOST = "yipay-callback"
        /** 同一订单可重试失败后的冷却时间（毫秒）。 */
        private const val ORDER_RETRY_COOLDOWN_MS = 5_000L
        /** 同一订单在本进程内的最大激活尝试次数。 */
        private const val MAX_ORDER_ATTEMPTS = 2
        private const val TAG = "MainActivity"
    }

    override fun attachBaseContext(newBase: Context) {
        // attachBaseContext runs before Application.onCreate, so CrashReporter is NOT installed
        // yet 鈥?an uncaught exception here is an invisible silent crash. DataStore's first read
        // can throw IOException (corrupted file, first-install race, scoped-storage issues).
        // Fall back to the system default locale on any failure rather than killing the process.
        val locale = try {
            val langCode = kotlinx.coroutines.runBlocking {
                SettingsManager(newBase).appLanguage.first()
            }
            when (langCode) {
                "zh" -> java.util.Locale("zh", "CN")
                "en" -> java.util.Locale("en")
                else -> null
            }
        } catch (e: Throwable) {
            // Swallow 鈥?locale customization is non-essential. Use system default.
            null
        }
        if (locale != null) {
            java.util.Locale.setDefault(locale)
            val config = android.content.res.Configuration(newBase.resources.configuration)
            config.setLocale(locale)
            super.attachBaseContext(newBase.createConfigurationContext(config))
        } else {
            super.attachBaseContext(newBase)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        if (BuildConfig.DEBUG) {
            StrictMode.setThreadPolicy(StrictMode.ThreadPolicy.Builder()
                .detectDiskReads()
                .detectDiskWrites()
                .detectNetwork()
                .penaltyLog()
                .build())
            StrictMode.setVmPolicy(StrictMode.VmPolicy.Builder()
                .detectActivityLeaks()
                .detectLeakedClosableObjects()
                .detectLeakedRegistrationObjects()
                .penaltyLog()
                .build())
        }
        val splashScreen = installSplashScreen()
        var startupReady = false
        splashScreen.setKeepOnScreenCondition { !startupReady }
        super.onCreate(savedInstanceState)
        sharedImageOwner = savedInstanceState?.getString("shared-image-owner") ?: sharedImageOwner
        // §12.9 M1/M2：release 启动时做完整性/反调试自检。失败 → 付费门按免费。
        // 必须在 MembershipProvider.refresh() 之前写入，保证首帧判定一致。
        val integrityVerdict = SecurityIntegrity.evaluate(this)
        com.lxseek.chat.membership.MembershipRuntime.setIntegrityTrusted(integrityVerdict.trusted)
        if (!integrityVerdict.trusted) {
            DebugLog.w(TAG, "integrity checks failed: ${integrityVerdict.reasons}")
        }
        handleNavigationIntent(intent)

        // Defensive: DebugLog.init and notification channel creation must not crash onCreate.
        // Both are non-essential for the app to function and can fail on exotic OEM ROMs.
        try {
            com.lxseek.chat.util.DebugLog.init(this)
        } catch (e: Throwable) {
            DebugLog.e("MainActivity", "DebugLog.init failed", e)
        }
        try {
            LxChatForegroundService.createChannel(this)
        } catch (e: Throwable) {
            DebugLog.e("MainActivity", "Notification channel creation failed", e)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 0)
            }
        }

        val settingsManager = SettingsManager(applicationContext)
        lifecycleScope.launch {
            // Hydrate membership status from DataStore on every app start.
            // Without this, LocalMembershipProvider._status stays at the Free default
            // and the UI shows "未激活" even though a valid credential is persisted.
            withContext(Dispatchers.IO) {
                (application as LxChatApplication).container.membershipProvider.refresh()
            }
            val storedVersion = withContext(Dispatchers.IO) {
                ChatDatabase.getStoredVersion(this@MainActivity)
            }
            val needsErrorDialog = storedVersion > ChatDatabase.CURRENT_VERSION
            withContext(Dispatchers.IO) {
                runCatching {
                    settingsManager.initializeFirstInstallDefaults(
                        locale = java.util.Locale.getDefault()
                    )
                }.onFailure { error ->
                    com.lxseek.chat.util.DebugLog.e(
                        "MainActivity",
                        "First-install settings initialization failed",
                        error,
                    )
                }
            }

            // 启动静默同步：无论本地是否有凭证，都查一次服务端 device_status。
            // - 本地无凭证 + 服务端已激活 → 重装恢复
            // - 本地凭证与服务端不一致（如服务端修正了到期时间/套餐）→ 以服务端为准刷新本地
            // 异步执行，不阻塞 UI 启动；离线时静默失败，本地状态不受影响。
            launch {
                try {
                    val activationManager = ActivationManager(RemoteCloudApi(applicationContext), applicationContext)
                    val deviceId = com.lxseek.chat.membership.DeviceIdCard.getDeviceId(applicationContext)
                    val credential = withContext(Dispatchers.IO) {
                        activationManager.restoreActivation(deviceId)
                    }
                    if (credential != null) {
                        val provider = (application as LxChatApplication).container.membershipProvider
                        if (provider is LocalMembershipProvider) {
                            provider.applyCredential(credential)
                        } else {
                            provider.refresh()
                        }
                        com.lxseek.chat.util.DebugLog.i("MainActivity", "Membership synced from server on startup")
                    }
                } catch (e: Exception) {
                    com.lxseek.chat.util.DebugLog.e("MainActivity", "startup membership sync failed", e)
                }
            }

            enableEdgeToEdge()
            // Remove navigation bar scrim so it blends with app content
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                window.isNavigationBarContrastEnforced = false
            }
            setContent {
            val themeMode by settingsManager.themeMode.collectAsState(initial = "FOLLOW_DEVICE")
            val colorSchemeName by settingsManager.colorScheme.collectAsState(initial = "MINIMAL")
            val schemeStyleName by settingsManager.schemeStyle.collectAsState(initial = "TONAL_SPOT")
            val dynamicColor by settingsManager.dynamicColor.collectAsState(initial = false)
            val fontPreference by settingsManager.fontPreference.collectAsState(initial = "app_default")
            val customFontPath by settingsManager.customFontPath.collectAsState(initial = "")
            val chatFontScale by settingsManager.chatFontScale.collectAsState(initial = 1.0f)
            val appReduceMotion by settingsManager.reduceMotion.collectAsState(initial = false)
            val appName by settingsManager.appName.collectAsState(initial = "LxChat")

            LaunchedEffect(appName) {
                title = appName
            }

            val themeModeEnum = try { com.lxseek.chat.ui.theme.ThemeMode.valueOf(themeMode) } catch (_: Exception) { com.lxseek.chat.ui.theme.ThemeMode.FOLLOW_DEVICE }
            val colorSchemePreset = try { com.lxseek.chat.ui.theme.ColorSchemePreset.valueOf(colorSchemeName) } catch (_: Exception) { com.lxseek.chat.ui.theme.ColorSchemePreset.MINIMAL }
            val schemeStyle = try { com.lxseek.chat.ui.theme.SchemeStyle.valueOf(schemeStyleName) } catch (_: Exception) { com.lxseek.chat.ui.theme.SchemeStyle.TONAL_SPOT }

            val systemDark = isSystemInDarkTheme()
            val isDark = when (themeModeEnum) {
                com.lxseek.chat.ui.theme.ThemeMode.LIGHT -> false
                com.lxseek.chat.ui.theme.ThemeMode.DARK -> true
                com.lxseek.chat.ui.theme.ThemeMode.AMOLED -> true
                com.lxseek.chat.ui.theme.ThemeMode.FOLLOW_DEVICE -> systemDark
            }

            SideEffect {
                val window = this@MainActivity.window
                val insetsController = androidx.core.view.WindowInsetsControllerCompat(window, window.decorView)
                insetsController.isAppearanceLightStatusBars = !isDark
                insetsController.isAppearanceLightNavigationBars = !isDark
            }

            LxChatTheme(
                themeMode = themeModeEnum,
                colorSchemePreset = colorSchemePreset,
                schemeStyle = schemeStyle,
                dynamicColor = dynamicColor,
                fontPreference = fontPreference,
                customFontPath = customFontPath,
                chatFontScale = chatFontScale
            ) {
                ProvideLxChatMotionPolicy(appReduceMotion = appReduceMotion) {
                val activity = LocalActivity.current

                if (needsErrorDialog) {
                    val databaseScope = rememberCoroutineScope()
                    var clearingDatabase by remember { mutableStateOf(false) }
                    AlertDialog(
                        onDismissRequest = { activity?.finish() },
                        title = { Text(stringResource(R.string.database_incompatible), fontWeight = FontWeight.Bold) },
                        text = { Text(stringResource(R.string.database_incompatible_desc)) },
                        dismissButton = {
                            TextButton(onClick = { activity?.finish() }) { Text(stringResource(R.string.quit)) }
                        },
                        confirmButton = {
                            TextButton(
                                onClick = {
                                    if (!clearingDatabase) {
                                        clearingDatabase = true
                                        databaseScope.launch {
                                            withContext(Dispatchers.IO) {
                                                applicationContext.deleteDatabase(ChatDatabase.DB_NAME)
                                            }
                                            activity?.recreate()
                                        }
                                    }
                                },
                                enabled = !clearingDatabase,
                            ) { Text(stringResource(R.string.clear_database)) }
                        }
                    )
                } else {
                    var showOnboarding by remember { mutableStateOf<Boolean?>(null) }
                    val onboardingScope = rememberCoroutineScope()

                    LaunchedEffect(Unit) {
                        showOnboarding = !settingsManager.onboardingCompleted.first()
                    }

                    // Create ViewModel via the process-scoped DI container (owned by LxChatApplication),
                    // so the same shared singletons back both the UI and background task execution.
                    val container = (application as LxChatApplication).container
                    val factory = remember { container.chatViewModelFactory() }
                    val viewModel: ChatViewModel = viewModel(factory = factory)

                    when (showOnboarding) {
                        null -> { /* loading 鈥?splash screen covers this */ }
                        true -> {
                            WelcomeScreen(
                                onComplete = {
                                    onboardingScope.launch {
                                        settingsManager.saveOnboardingCompleted(true)
                                    }
                                    showOnboarding = false
                                },
                                viewModel = viewModel
                            )
                        }
                        false -> {
                            MainNavigation(
                                viewModel = viewModel,
                                settingsManager = settingsManager,
                                notificationConversationId = notificationConversationId,
                                onNotificationConversationConsumed = { expectedId ->
                                    consumeNotificationTarget(notificationConversationId, expectedId)
                                },
                                yipayCallbackResult = yipayCallbackResult,
                                onYipayCallbackConsumed = {
                                    yipayCallbackResult.value = YipayCallbackResult.Idle
                                },
                            )
                        }
                    }
                }
            }
            }
            }
            startupReady = true
        }
    }

    override fun onResume() {
        super.onResume()
        AppForegroundTracker.setInForeground(true)
        // Yipay fallback: query any pending order in case the DeepLink callback was lost.
        checkPendingYipayOrder()
    }

    override fun onPause() {
        super.onPause()
        AppForegroundTracker.setInForeground(false)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("shared-image-owner", sharedImageOwner)
        super.onSaveInstanceState(outState)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (!intent.isImageShareWake()) setIntent(intent)
        handleNavigationIntent(intent)
    }

    private fun Intent.isImageShareWake(): Boolean =
        action == InboundImageBridge.WAKE_ACTION && data == null

    private fun handleNavigationIntent(intent: Intent?) {
        if (intent == null) return
        val data = intent.data

        // H4：进程级绑定会员运行时（幂等）。绑定后 LocalMembershipProvider.refresh
        // 才能以已验签凭证（而非可被 root 改写的 DataStore）作为付费门权威源。
        com.lxseek.chat.membership.MembershipRuntime.bind(this)
        // M1：启动时清理过期的待支付订单（24 小时有效期，见 PendingOrderStore）。
        PendingOrderStore(this).cleanupExpired()

        // Yipay payment callback DeepLink: lxchat://yipay-callback?...
        if (data != null && data.scheme == "lxchat" && data.host == YIPAY_CALLBACK_HOST) {
            handleYipayCallback(data)
            return
        }

        if (intent.isImageShareWake()) {
            runCatching { intent.getStringExtra(InboundImageBridge.WAKE_RECEIPT) }
                .getOrNull()?.let { InboundImageBridge.route(it, sharedImageOwner) }
            return
        }

        // Notification conversation DeepLink: lxchat://conversation/{id} or extra
        notificationConversationId.value = intent.getStringExtra(EXTRA_CONVERSATION_ID)
            ?.takeIf { it.isNotBlank() }
            ?: data?.takeIf { uri ->
                uri.scheme == "lxchat" && uri.host == "conversation"
            }?.lastPathSegment?.takeIf { it.isNotBlank() }
    }

    /**
     * Parse + verify the Yipay callback, then ask the activation server to
     * confirm the payment and issue a signed credential.
     *
     * Flow（安全修复 H3）: parse callback → 本地订单校验（存在/未过期/金额一致）
     * → trade status → MD5 签名校验（配置了 merchantKey 时必须通过，不可跳过）
     * → publish [YipayCallbackResult.Confirming]
     * → RemoteCloudApi.activateByOrder(deviceId, outTradeNo)
     * → server queries the gateway, confirms paid, returns credential
     * → publish [YipayCallbackResult.Success].
     *
     * The signature check alone is NOT enough to activate: a user can forge a
     * DeepLink URL with valid-looking params. The server must independently query
     * the payment gateway to confirm the order is actually paid. This is why we
     * never call [com.lxseek.chat.membership.LocalMembershipProvider.applyYipayPurchase]
     * directly from the callback anymore.
     */
    private fun handleYipayCallback(uri: Uri) {
        // M1：回调可能晚于 onResume 兜底成功到达；此时绝不能把 Success 覆盖成 Failed。
        if (yipayCallbackResult.value is YipayCallbackResult.Success) {
            DebugLog.i(TAG, "late yipay callback ignored: membership already activated")
            return
        }
        val config = YipayConfig.DEFAULT
        val manager = YipayPaymentManager()
        val params = manager.parseCallback(uri)
        if (params == null) {
            yipayCallbackResult.value = YipayCallbackResult.Failed
            return
        }

        val store = PendingOrderStore(this)

        // H3(b)：订单号必须存在于本地待支付订单（App 发起过下单），防止凭空回调。
        val pending = store.get()
        if (pending == null || pending.outTradeNo != params.outTradeNo) {
            DebugLog.w(TAG, "yipay callback rejected: unknown out_trade_no ${params.outTradeNo}")
            yipayCallbackResult.value = YipayCallbackResult.Failed
            return
        }
        // H3(b)：订单未过期（24 小时窗口，M1）。
        if (store.isExpired()) {
            store.clear()
            yipayCallbackResult.value = YipayCallbackResult.Failed
            return
        }
        // H3(a)：金额严格校验。回调金额必须等于下单时记录的套餐价格
        // （BigDecimal 按分比较，防止 0.01 元伪造回调占位激活）。
        if (!com.lxseek.chat.membership.PlanCatalog.amountsMatch(params.money, pending.amount)) {
            DebugLog.w(TAG, "yipay callback rejected: amount ${params.money} != ordered ${pending.amount}")
            yipayCallbackResult.value = YipayCallbackResult.Failed
            return
        }
        // 交易状态必须为成功。
        if (!com.lxseek.chat.membership.YipayCallbackVerifier(config.merchantKey).isTradeSuccess(params)) {
            yipayCallbackResult.value = YipayCallbackResult.Failed
            return
        }
        // H3(c)：配置了 merchantKey 就必须验签，不可跳过。未配置时（H2）
        // 本地不持钥，依赖服务器对账兜底，但记录 WARN。
        if (config.isMerchantKeyConfigured) {
            if (!manager.verifyCallback(config, params)) {
                DebugLog.w(TAG, "yipay callback rejected: signature mismatch")
                yipayCallbackResult.value = YipayCallbackResult.Failed
                return
            }
        } else {
            com.lxseek.chat.membership.MembershipSecrets.warnIfYipayKeyNotConfigured()
        }

        // 本地校验全部通过 → 交给统一激活入口（服务器对账后激活）。
        confirmYipayOrderAndActivate(params.outTradeNo, fromDeepLink = true)
    }

    /**
     * Fallback for lost DeepLink callbacks: when the App returns to the foreground with a
     * pending Yipay order, ask the activation server to confirm the payment and activate.
     *
     * Skipped when a callback already succeeded (DeepLink beat us to it) — the store is
     * cleared and we do nothing. Expired orders (24h window, see M1) are also cleared.
     *
     * Unlike the old path which queried the Yipay gateway directly (requiring the merchant
     * key in the App), this calls [RemoteCloudApi.activateByOrder] so the server does
     * the gateway query. The merchant key never lives in the App.
     *
     * M2：与 [handleYipayCallback] 收敛到统一激活入口（互斥 + 幂等）。
     */
    private fun checkPendingYipayOrder() {
        val store = PendingOrderStore(this)
        val pending = store.get() ?: return
        // DeepLink already activated membership — don't double-activate.
        if (yipayCallbackResult.value is YipayCallbackResult.Success) {
            store.clear()
            return
        }
        if (store.isExpired()) {
            store.clear()
            return
        }
        confirmYipayOrderAndActivate(pending.outTradeNo, fromDeepLink = false)
    }

    /**
     * 统一的 Yipay 激活入口（M2/B4：按订单去重，非幂等请求不自动重试）。
     *
     * 同一 out_trade_no 在本进程内的策略：
     * - 同一时刻只允许一个请求在跑（DeepLink 与 onResume 竞争时只执行一个）；
     * - 已成功 → 永不再触发；
     * - 永久失败（无效/已用/过期/套餐变更/服务器错误）→ 不再自动触发；
     * - 可重试失败（order_not_paid / 网络错误）→ 冷却 [ORDER_RETRY_COOLDOWN_MS]
     *   后最多再触发一次，避免"返回 App 时支付尚未确认"导致永久卡死。
     *
     * 服务端订单幂等上线后，重复调用会返回当前权威状态，本去重可进一步放宽。
     * 二元制：激活成功即付费账户（Premium），无需金额→档位映射。
     */
    private fun confirmYipayOrderAndActivate(outTradeNo: String, fromDeepLink: Boolean) {
        val store = PendingOrderStore(this)
        if (yipayCallbackResult.value is YipayCallbackResult.Success) {
            store.clear()
            return
        }
        val state = yipayOrderAttempts.getOrPut(outTradeNo) { YipayOrderAttempt() }
        if (state.inFlight) return
        if (state.lastResult is ActivationResult.Success) {
            store.clear()
            return
        }
        if (state.attempts > 0) {
            val retryable = state.lastResult is ActivationResult.OrderNotPaid ||
                state.lastResult is ActivationResult.NetworkError
            if (!retryable || state.attempts >= MAX_ORDER_ATTEMPTS) return
            val elapsed = SystemClock.elapsedRealtime() - state.lastAttemptAtElapsed
            if (elapsed < ORDER_RETRY_COOLDOWN_MS) return
        }
        state.inFlight = true
        state.attempts += 1
        state.lastAttemptAtElapsed = SystemClock.elapsedRealtime()
        if (yipayCallbackResult.value !is YipayCallbackResult.Confirming) {
            yipayCallbackResult.value = YipayCallbackResult.Confirming
        }
        DebugLog.i(
            TAG,
            "yipay activation attempt #${state.attempts} for $outTradeNo (deepLink=$fromDeepLink)",
        )
        lifecycleScope.launch {
            try {
                // 幂等：另一条路径已经成功激活过则直接收尾。
                if (yipayCallbackResult.value is YipayCallbackResult.Success) {
                    store.clear()
                    return@launch
                }
                val activationManager = ActivationManager(RemoteCloudApi(this@MainActivity), this@MainActivity)
                val result = activationManager.activateByOrder(outTradeNo)
                state.lastResult = result
                if (result is ActivationResult.Success) {
                    yipayCallbackResult.value = YipayCallbackResult.Success(MembershipTier.Premium)
                    store.clear()
                    // 把凭证信息写入 DataStore，让 MembershipProvider.refresh() 能读到新状态。
                    // activateByOrder 只把凭证存到 SharedPreferences，而 refresh() 从 DataStore 读取，
                    // 两者不同步会导致激活后 UI 仍显示免费版，这里用 applyCredential 显式同步。
                    val provider = (application as LxChatApplication).container.membershipProvider
                    if (provider is LocalMembershipProvider) {
                        provider.applyCredential(result.credential)
                    } else {
                        provider.refresh()
                    }
                } else {
                    // 失败：保留 pending order；仅对可重试原因允许冷却后再试一次。
                    DebugLog.w(TAG, "yipay activation not completed for $outTradeNo: $result")
                    if (yipayCallbackResult.value is YipayCallbackResult.Confirming) {
                        yipayCallbackResult.value = YipayCallbackResult.Idle
                    }
                }
            } finally {
                state.inFlight = false
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainNavigation(
    viewModel: ChatViewModel,
    settingsManager: SettingsManager,
    notificationConversationId: kotlinx.coroutines.flow.StateFlow<String?>,
    onNotificationConversationConsumed: (String) -> Unit,
    yipayCallbackResult: kotlinx.coroutines.flow.StateFlow<YipayCallbackResult> = kotlinx.coroutines.flow.MutableStateFlow(YipayCallbackResult.Idle),
    onYipayCallbackConsumed: () -> Unit = {},
) {
    val appContext = LocalContext.current.applicationContext
    val motionPolicy = LocalLxChatMotionPolicy.current
    var showSettings by rememberSaveable { mutableStateOf(false) }
    var showTasks by rememberSaveable { mutableStateOf(false) }
    val tasksListState = rememberLazyListState()
    var taskToOpen by rememberSaveable { mutableStateOf<String?>(null) }
    var taskHistoryPreview by rememberSaveable(
        stateSaver = TaskHistoryPreviewStateSaver,
    ) {
        mutableStateOf(TaskHistoryPreviewState.Idle)
    }
    val currentConversationId by viewModel.currentConversationId.collectAsState()
    val isNewChatMode by viewModel.isNewChatMode.collectAsState()
    val notificationTarget by notificationConversationId.collectAsState()
    LaunchedEffect(notificationTarget) {
        val id = notificationTarget ?: return@LaunchedEffect
        try {
            val exists = withContext(Dispatchers.IO) {
                (appContext as LxChatApplication).container.conversationRepository
                    .getConversation(id) != null
            }
            if (exists) {
                showSettings = false
                showTasks = false
                taskToOpen = null
                taskHistoryPreview = TaskHistoryPreviewState.Idle
                viewModel.selectConversation(id)
            }
        } finally {
            // A newer notification may have replaced [id] while this effect was suspended.
            // Only consume the event this effect actually handled.
            onNotificationConversationConsumed(id)
        }
    }
    var fullScreenMediaUrls by remember { mutableStateOf<List<String>?>(null) }
    var fullScreenMediaIndex by remember { mutableIntStateOf(0) }
    var pdfViewerSelection by remember { mutableStateOf(setOf<Int>()) }
    val onTogglePdfSelection: (Int) -> Unit = { page ->
        pdfViewerSelection = if (page in pdfViewerSelection) pdfViewerSelection - page else pdfViewerSelection + page
    }
    val onInitPdfSelection: (Set<Int>) -> Unit = { selection ->
        pdfViewerSelection = selection
    }
    var pdfPreviewFromDialog by remember { mutableStateOf(false) }
    val hapticsEnabled by viewModel.settings.hapticsEnabled.collectAsState()
    val pdfPages by viewModel.previewPdfPages.collectAsState()
    val pdfIndex by viewModel.previewPdfIndex.collectAsState()
    var savedPdfPages by remember { mutableStateOf<List<String>>(emptyList()) }
    if (pdfPages.isNotEmpty()) { savedPdfPages = pdfPages } else { savedPdfPages = emptyList() }
    val snackbarHostState = remember { SnackbarHostState() }
    var snackbarVersion by remember { mutableIntStateOf(0) }

    // Yipay payment callback 鈫?Snackbar feedback (success / failed / confirming).
    val yipayResult by yipayCallbackResult.collectAsState()
    LaunchedEffect(yipayResult) {
        when (yipayResult) {
            is YipayCallbackResult.Success -> {
                snackbarHostState.showSnackbar(appContext.getString(R.string.membership_payment_success))
                onYipayCallbackConsumed()
            }
            YipayCallbackResult.Failed -> {
                snackbarHostState.showSnackbar(appContext.getString(R.string.membership_payment_failed))
                onYipayCallbackConsumed()
            }
            YipayCallbackResult.Confirming -> {
                snackbarHostState.showSnackbar(appContext.getString(R.string.membership_payment_confirming))
            }
            YipayCallbackResult.Idle -> Unit
        }
    }
    val accessibilityManager = LocalAccessibilityManager.current
    var chatSnackbarOffset by remember { mutableStateOf(0.dp) }
    val navBarPadding = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    // Full-screen media viewer (and settings) drop the snackbar to the bottom (nav-bar inset only);
    // in chat it floats above the bottom bar. The animateDpAsState below turns the change into a
    // rise/fall animation as the viewer opens/closes.
    val targetSnackbarPadding = if (showSettings || fullScreenMediaUrls != null) navBarPadding else chatSnackbarOffset
    val snackbarBottomPadding by animateDpAsState(
        targetValue = targetSnackbarPadding,
        animationSpec = if (motionPolicy.allowSpatialTransitions) {
            spring(dampingRatio = 1.0f, stiffness = 1000f)
        } else {
            snap()
        },
        label = "snackbarPadding"
    )
    val focusManager = LocalFocusManager.current
    val ratingScope = rememberCoroutineScope()

    // Update dialog（§12.11）
    // 普通更新可"稍后"；强制更新（current < min_supported_version 或服务端 426 闸门）
    // 不可取消、不可跳过 —— onDismissRequest 置空且不渲染"稍后"按钮。
    // 局部快照便于智能转换，避免委托属性 !! 强解
    val updateDialogData by viewModel.updateDialogData.collectAsState()
    // 服务端版本闸门（HTTP 426 client_version_unsupported）：任何请求被拒都会置位。
    val gateRequirement by UpdateGate.required.collectAsState()
    LaunchedEffect(gateRequirement) {
        val req = gateRequirement ?: return@LaunchedEffect
        viewModel.showUpdateDialog(
            UpdateInfo(
                version = req.latestVersion.ifBlank { req.minVersion },
                url = req.updateUrl,
                body = "",
                minSupportedVersion = req.minVersion,
                isForced = true,
            )
        )
    }
    val info = updateDialogData
    if (info != null) {
        val ctx = LocalContext.current
        val updateScope = rememberCoroutineScope()
        var updateBusy by remember(info) { mutableStateOf(false) }
        var updateStatus by remember(info) { mutableStateOf<String?>(null) }
        // 进度回调运行在 IO 线程；用主线程 Handler 回到 UI 线程更新 Compose 状态。
        val uiHandler = remember { android.os.Handler(android.os.Looper.getMainLooper()) }
        val downloadingTemplate = stringResource(R.string.about_update_downloading)
        val permissionText = stringResource(R.string.about_update_permission_required)
        val failedText = stringResource(R.string.about_update_failed)
        val openPageText = stringResource(R.string.about_update_open_page)
        val installStartedText = stringResource(R.string.about_update_install)
        // 强制更新不渲染"稍后"按钮（dismissButton=null）；普通更新保留。
        val dismissButtonContent: (@Composable () -> Unit)? = if (info.isForced) {
            null
        } else {
            {
                TextButton(onClick = { viewModel.dismissUpdateDialog() }) {
                    Text(stringResource(R.string.about_later))
                }
            }
        }
        AlertDialog(
            containerColor = MaterialTheme.colorScheme.surfaceContainer,
            onDismissRequest = { if (!info.isForced) viewModel.dismissUpdateDialog() },
            icon = { Icon(Icons.Default.Download, null, modifier = Modifier.size(32.dp), tint = MaterialTheme.colorScheme.primary) },
            title = {
                Text(
                    text = if (info.isForced) {
                        stringResource(R.string.about_update_required, info.version)
                    } else {
                        stringResource(R.string.about_update_available, info.version)
                    },
                    fontWeight = FontWeight.Bold
                )
            },
            text = {
                Column(modifier = Modifier.heightIn(max = 300.dp).verticalScroll(rememberScrollState())) {
                    Text(
                        stringResource(
                            if (info.isForced) R.string.about_update_required_body
                            else R.string.about_available_body
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    if (info.isForced && info.minSupportedVersion.isNotBlank()) {
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            stringResource(R.string.about_update_min_version, info.minSupportedVersion),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (info.body.isNotBlank()) {
                        Spacer(modifier = Modifier.height(8.dp))
                        Column {
                            // Lightweight markdown render of the release notes, kept on the
                            // shared type scale: '## ' → bold section label, '- ' → indented
                            // bullet, blank line → vertical gap, everything else → paragraph.
                            info.body.split("\n").forEach { line ->
                                when {
                                    line.startsWith("## ") -> Text(
                                        text = line.removePrefix("## "),
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.Bold,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        modifier = Modifier.padding(top = 14.dp, bottom = 2.dp)
                                    )
                                    line.startsWith("- ") -> Text(
                                        text = "• ${line.removePrefix("- ")}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(top = 3.dp, start = 2.dp)
                                    )
                                    line.isBlank() -> Spacer(modifier = Modifier.height(4.dp))
                                    else -> Text(
                                        text = line,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(top = 3.dp)
                                    )
                                }
                            }
                        }
                    }
                    updateStatus?.let { status ->
                        Spacer(modifier = Modifier.height(10.dp))
                        Text(
                            text = status,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !updateBusy,
                    onClick = {
                        if (updateBusy) return@TextButton
                        updateBusy = true
                        updateStatus = downloadingTemplate
                        updateScope.launch {
                            val outcome = UpdateInstaller.startUpdate(ctx, info) { downloaded, total ->
                                val text = if (total > 0L) {
                                    "$downloadingTemplate ${(downloaded * 100 / total).coerceIn(0, 100)}%"
                                } else {
                                    downloadingTemplate
                                }
                                uiHandler.post { updateStatus = text }
                            }
                            updateBusy = false
                            updateStatus = when (outcome) {
                                is UpdateInstaller.Outcome.LauncherStarted -> installStartedText
                                UpdateInstaller.Outcome.InstallPermissionRequired -> permissionText
                                is UpdateInstaller.Outcome.OpenedUpdatePage -> openPageText
                                is UpdateInstaller.Outcome.Failed -> failedText
                            }
                            // 非强制更新在成功拉起安装/商店后关闭对话框；强制更新保持
                            // 对话框（用户必须完成更新，返回时仍会看到入口）。
                            if (!info.isForced && outcome is UpdateInstaller.Outcome.LauncherStarted) {
                                viewModel.dismissUpdateDialog()
                            }
                        }
                    }
                ) {
                    Text(
                        stringResource(
                            if (info.isForced) R.string.about_update_install
                            else R.string.about_view_release
                        )
                    )
                }
            },
            dismissButton = dismissButtonContent
        )
    }

    // Remote shell action confirmation gate
    val pendingShellCommand by viewModel.pendingShellCommand.collectAsState()
    pendingShellCommand?.let { pending ->
        var alwaysAllow by remember(pending) { mutableStateOf(false) }
        AlertDialog(
            containerColor = MaterialTheme.colorScheme.surfaceContainer,
            onDismissRequest = { viewModel.resolveShellConfirmation(allow = false) },
            icon = { Icon(Icons.Default.Terminal, null, modifier = Modifier.size(40.dp), tint = MaterialTheme.colorScheme.primary) },
            title = { Text(stringResource(R.string.shell_confirm_title, pending.server), fontWeight = FontWeight.Bold) },
            text = {
                Column {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 240.dp)
                            .verticalScroll(rememberScrollState()),
                    ) {
                        ChatMarkdownCodeBlock(code = pending.summary)
                    }
                    Spacer(Modifier.height(4.dp))
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(LxDesign.cornerXS))
                            .pointerInput(Unit) { detectTapGestures { alwaysAllow = !alwaysAllow } }
                    ) {
                        Checkbox(checked = alwaysAllow, onCheckedChange = { alwaysAllow = it })
                        Text(stringResource(R.string.shell_confirm_always), style = MaterialTheme.typography.bodyMedium)
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { viewModel.resolveShellConfirmation(allow = true, alwaysAllowServer = alwaysAllow) }) {
                    Text(stringResource(R.string.shell_confirm_allow))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { viewModel.resolveShellConfirmation(allow = false) },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
                ) { Text(stringResource(R.string.shell_confirm_deny)) }
            }
        )
    }

    // ask_user tool dialog 鈥?agent asks user a question
    val pendingQuestion by viewModel.pendingQuestion.collectAsState()
    pendingQuestion?.let { pending ->
        AskUserQuestionPanel(
            pending = pending,
            onConfirm = { answers -> viewModel.resolveAskUser(answers) },
            onCancel = { viewModel.cancelAskUser() },
        )
    }

    // MCP server 鈫?client elicitation dialog (form / URL confirmation)
    val pendingElicitation by viewModel.pendingElicitation.collectAsState()
    pendingElicitation?.let { pending ->
        McpElicitationPanel(
            pending = pending,
            onResolve = { result -> viewModel.resolveElicitation(result) },
            onCancel = { viewModel.cancelElicitation() },
        )
    }

    // Crash report 鈥?opt-in, shown once on the first launch after an unexpected exit
    val crashContext = LocalContext.current
    var pendingCrash by remember { mutableStateOf<Pair<String, String>?>(null) }
    val crashSubmittedMsg = stringResource(R.string.crash_submitted)
    LaunchedEffect(Unit) {
        pendingCrash = withContext(Dispatchers.IO) {
            CrashReporter.pendingReport(crashContext)?.let { report ->
                val trace = runCatching {
                    org.json.JSONObject(report).optString("trace", "")
                }.getOrDefault("")
                report to trace
            }
        }
    }
    fun dismissPendingCrash() {
        pendingCrash = null
        ratingScope.launch(Dispatchers.IO) { CrashReporter.clear(crashContext) }
    }
    pendingCrash?.let { (report, trace) ->
        AlertDialog(
            containerColor = MaterialTheme.colorScheme.surfaceContainer,
            onDismissRequest = ::dismissPendingCrash,
            icon = { Icon(Icons.Default.BugReport, null, modifier = Modifier.size(40.dp), tint = MaterialTheme.colorScheme.error) },
            title = { Text(stringResource(R.string.crash_title), fontWeight = FontWeight.Bold) },
            text = {
                val clipboard = LocalClipboardManager.current
                Column {
                    Text(
                        stringResource(R.string.crash_message),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Spacer(Modifier.height(14.dp))
                    // Privacy reassurance as a distinct fine-print block, not just smaller text.
                    Surface(
                        shape = RoundedCornerShape(LxDesign.cornerS),
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.Top
                        ) {
                            Icon(
                                Icons.Default.Lock,
                                null,
                                modifier = Modifier.size(15.dp).padding(top = 1.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                stringResource(R.string.crash_privacy_note),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    if (trace.isNotBlank()) {
                        Spacer(Modifier.height(12.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                stringResource(R.string.crash_log_label),
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            IconButton(
                                onClick = { clipboard.setText(AnnotatedString(trace)) },
                                modifier = Modifier.size(32.dp)
                            ) {
                                Icon(
                                    Icons.Default.ContentCopy,
                                    stringResource(R.string.copy),
                                    modifier = Modifier.size(16.dp),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
                                )
                            }
                        }
                        Spacer(Modifier.height(6.dp))
                        Surface(
                            shape = RoundedCornerShape(LxDesign.cornerS),
                            color = MaterialTheme.colorScheme.surfaceContainerHighest,
                            modifier = Modifier.heightIn(max = 200.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .verticalScroll(rememberScrollState())
                                    .padding(12.dp)
                            ) {
                                Text(
                                    text = trace,
                                    style = MaterialTheme.typography.bodySmall.copy(
                                        fontFamily = FontFamily.Monospace,
                                        lineHeight = 16.sp
                                    ),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val url = CrashReporter.issueUrl(report)
                    crashContext.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                    dismissPendingCrash()
                    ratingScope.launch {
                        try {
                            snackbarHostState.showSnackbar(crashSubmittedMsg)
                        } finally {
                            snackbarVersion++
                        }
                    }
                }) { Text(stringResource(R.string.crash_submit)) }
            },
            dismissButton = {
                TextButton(onClick = ::dismissPendingCrash) {
                    Text(stringResource(R.string.crash_dismiss))
                }
            }
        )
    }

    // Rating prompt 鈥?read from flow directly to avoid collectAsState initial-value race
    var showRatingPrompt by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        val now = System.currentTimeMillis()
        val firstLaunch = settingsManager.firstLaunchTime.first()
        if (firstLaunch == null) {
            settingsManager.saveFirstLaunchTime(now)
        }

        val submitted = settingsManager.ratingPromptSubmitted.first()
        val dismissed = settingsManager.ratingPromptDismissed.first()
        val msgCount = settingsManager.totalMessagesSent.first()
        if (!submitted && !dismissed && firstLaunch != null && msgCount >= 3) {
            val daysElapsed = (now - firstLaunch) / (1000 * 60 * 60 * 24)
            if (daysElapsed >= 7) {
                showRatingPrompt = true
            }
        }
    }

    if (showRatingPrompt) {
        Dialog(
            onDismissRequest = {
                showRatingPrompt = false
                ratingScope.launch {
                    settingsManager.saveRatingPromptDismissed(true)
                }
            }
        ) {
            Surface(
                shape = RoundedCornerShape(LxDesign.cornerXL),
                color = MaterialTheme.colorScheme.surfaceContainer
            ) {
                RatingForm(
                    onSubmitted = {
                        showRatingPrompt = false
                        ratingScope.launch {
                            settingsManager.saveRatingPromptSubmitted(true)
                        }
                    }
                )
            }
        }
    }

    // Sandbox events piped into the same global SnackbarHost.
    // Uses a launch+Job pattern so a new message cancels the
    // previous showSnackbar suspension immediately.
    LaunchedEffect(Unit) {
        var snackbarJob: Job? = null
        viewModel.sandboxManager?.snackbarMessage?.collect { msg ->
            if (msg != null) {
                snackbarHostState.currentSnackbarData?.dismiss()
                snackbarJob?.cancel()
                snackbarJob = launch {
                    try {
                        snackbarHostState.showSnackbar(msg)
                    } finally {
                        snackbarVersion++
                    }
                }
            }
        }
    }

    LaunchedEffect(Unit) {
        var snackbarJob: Job? = null
        viewModel.snackbarMessage.collect { event ->
            snackbarHostState.currentSnackbarData?.dismiss()
            snackbarJob?.cancel()
            snackbarJob = launch {
                try {
                    val result = snackbarHostState.showSnackbar(
                        message = event.message,
                        actionLabel = event.actionLabel,
                        duration = if (event.actionLabel != null) SnackbarDuration.Long else SnackbarDuration.Short
                    )
                    if (result == SnackbarResult.ActionPerformed) {
                        event.onAction?.invoke()
                    }
                } finally {
                    snackbarVersion++
                }
            }
        }
    }
    
    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            ChatApp(
                viewModel = viewModel,
                onNavigateBack = taskHistoryPreview.taskId
                    ?.takeIf { taskHistoryPreview.active }
                    ?.let { taskId ->
                        {
                            taskToOpen = taskId
                            taskHistoryPreview = taskHistoryPreview.requestReturn()
                            showTasks = true
                        }
                    },
                drawerEnabled = !taskHistoryPreview.active,
                onOpenSettings = {
                    showSettings = true
                },
                onOpenTasks = { taskId ->
                    taskToOpen = taskId
                    showTasks = true
                },
                onMediaClick = { urls, index ->
                    focusManager.clearFocus()
                    fullScreenMediaUrls = urls
                    fullScreenMediaIndex = index
                },
                onFileContentClick = { name, content ->
                    focusManager.clearFocus()
                    viewModel.showFilePreview(name, content)
                },
                onPdfPagesClick = { pages, idx ->
                    focusManager.clearFocus()
                    viewModel.showPdfPreview(pages, idx)
                    fullScreenMediaUrls = pages
                    fullScreenMediaIndex = idx
                    pdfPreviewFromDialog = false
                },
                onPdfPreviewSelect = { pages, idx ->
                    focusManager.clearFocus()
                    viewModel.showPdfPreview(pages, idx)
                    fullScreenMediaUrls = pages
                    fullScreenMediaIndex = idx
                    pdfPreviewFromDialog = true
                },
                pdfViewerSelection = pdfViewerSelection,
                onTogglePdfSelection = onTogglePdfSelection,
                onInitPdfSelection = onInitPdfSelection,
                fullScreenViewerUrls = fullScreenMediaUrls,
                onSnackbarOffsetChanged = { chatSnackbarOffset = it }
            )

            SettingsOverlayHost(
                visible = showSettings,
                onDismiss = { showSettings = false }
            ) {
                SettingsScreen(
                    viewModel = viewModel,
                    onBack = {
                        showSettings = false
                    }
                )
            }

            SettingsOverlayHost(
                visible = showTasks,
                onDismiss = { showTasks = false },
                onEnterFinished = {
                    val preview = taskHistoryPreview
                    if (preview.phase == TaskHistoryPreviewPhase.RETURNING) {
                        if (preview.originWasNewChat) {
                            viewModel.createNewChat()
                        } else {
                            preview.originConversationId?.let { conversationId ->
                                viewModel.selectConversation(
                                    id = conversationId,
                                    hapticOnCompletion = false,
                                )
                            }
                        }
                        taskHistoryPreview = TaskHistoryPreviewState.Idle
                    }
                },
            ) {
                com.lxseek.chat.ui.tasks.TasksScreen(
                    viewModel = viewModel,
                    taskListState = tasksListState,
                    initialTaskId = taskToOpen,
                    onInitialTaskHandled = { taskToOpen = null },
                    onBack = { showTasks = false },
                    onOpenConversation = { taskId, conversationId ->
                        taskHistoryPreview = taskHistoryPreview.open(
                            taskId = taskId,
                            currentConversationId = currentConversationId,
                            isNewChatMode = isNewChatMode,
                        )
                        showTasks = false
                        viewModel.selectConversation(conversationId)
                    }
                )
            }

            // Full screen image preview
            AnimatedVisibility(
                visible = fullScreenMediaUrls != null,
                enter = fadeIn(),
                exit = fadeOut()
            ) {
                // Keep the last values for the duration of the exit animation
                var lastUrls by remember { mutableStateOf<List<String>?>(null) }
                var lastIndex by remember { mutableIntStateOf(0) }
                var lastPdfPages by remember { mutableStateOf<List<String>>(emptyList()) }
                var lastPdfTogglePage by remember { mutableStateOf<((Int) -> Unit)?>(null) }
                LaunchedEffect(fullScreenMediaUrls) {
                    if (fullScreenMediaUrls != null) {
                        lastUrls = fullScreenMediaUrls
                        lastIndex = fullScreenMediaIndex
                        lastPdfPages = savedPdfPages
                        lastPdfTogglePage = if (pdfPreviewFromDialog) onTogglePdfSelection else null
                    }
                }

                val urls = lastUrls ?: return@AnimatedVisibility
                FullScreenMediaViewer(
                    urls = urls,
                    initialIndex = lastIndex,
                    pdfPages = lastPdfPages,
                    pdfSelectedPages = if (lastPdfPages.isNotEmpty() && pdfPreviewFromDialog) pdfViewerSelection else null,
                    onTogglePdfPage = lastPdfTogglePage,
                    onClose = { viewModel.clearPreviews(); fullScreenMediaUrls = null; pdfPreviewFromDialog = false },
                    onNavigate = { idx -> fullScreenMediaIndex = idx },
                    onMessage = { viewModel.emitSnackbar(it) },
                    hapticsEnabled = hapticsEnabled
                )
            }

            // Text file viewer
            val fileContent by viewModel.previewFileContent.collectAsState()
            val fileName by viewModel.previewFileName.collectAsState()
            var savedContent by remember { mutableStateOf(fileContent) }
            var savedName by remember { mutableStateOf(fileName) }
            if (fileContent != null) { savedContent = fileContent; savedName = fileName }
            AnimatedVisibility(
                visible = fileContent != null,
                enter = fadeIn(),
                exit = fadeOut()
            ) {
                // 局部快照便于智能转换，避免委托属性 !! 强解
                val contentSnapshot = savedContent
                val nameSnapshot = savedName
                if (contentSnapshot != null && nameSnapshot != null) {
                    com.lxseek.chat.ui.chat.TextFileViewer(content = contentSnapshot, fileName = nameSnapshot, onClose = { viewModel.clearPreviews() })
                }
            }

            val current = snackbarHostState.currentSnackbarData
            var showing by remember { mutableStateOf(false) }
            var content by remember { mutableStateOf<SnackbarData?>(null) }

            LaunchedEffect(current, snackbarVersion) {
                if (current != null) {
                    if (showing) { showing = false; delay(200) }
                    content = current
                    showing = true
                } else {
                    showing = false
                    delay(400)
                    content = null
                }
            }

            LaunchedEffect(content, accessibilityManager) {
                val data = content ?: return@LaunchedEffect
                val timeoutMillis = snackbarTimeoutMillis(data.visuals, accessibilityManager)
                if (timeoutMillis != Long.MAX_VALUE) {
                    delay(timeoutMillis)
                    if (snackbarHostState.currentSnackbarData === data) {
                        data.dismiss()
                    }
                }
            }

            AnimatedVisibility(
                visible = showing,
                enter = if (motionPolicy.allowSpatialTransitions) {
                    fadeIn(tween(400)) + scaleIn(tween(400), initialScale = 0.8f)
                } else {
                    fadeIn(tween(400))
                },
                exit = if (motionPolicy.allowSpatialTransitions) {
                    fadeOut(tween(400)) + scaleOut(tween(400), targetScale = 0.8f)
                } else {
                    fadeOut(tween(400))
                },
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = snackbarBottomPadding + 2.dp)
            ) {
                content?.let { data ->
                    Snackbar(
                        modifier = Modifier.padding(horizontal = 12.dp).padding(vertical = 10.dp).shadow(6.dp, RoundedCornerShape(LxDesign.cornerS), clip = false),
                        shape = RoundedCornerShape(LxDesign.cornerS),
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                        contentColor = MaterialTheme.colorScheme.onSurface,
                        actionContentColor = MaterialTheme.colorScheme.primary,
                        dismissActionContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        dismissAction = @Composable {
                            Box(modifier = Modifier.padding(end = 8.dp)) {
                                IconButton(onClick = { data.dismiss() }, modifier = Modifier.size(28.dp).clip(CircleShape)) {
                                    Icon(Icons.Filled.Close, contentDescription = stringResource(R.string.cancel), modifier = Modifier.size(18.dp))
                                }
                            }
                        },
                        action = data.visuals.actionLabel?.let { label ->
                            @Composable { TextButton(onClick = { data.performAction() }) { Text(label) } }
                        },
                        content = { Text(data.visuals.message) }
                    )
                }
            }
        }
    }
}

internal fun consumeNotificationTarget(
    target: kotlinx.coroutines.flow.MutableStateFlow<String?>,
    expectedId: String,
): Boolean = target.compareAndSet(expectedId, null)

private fun snackbarTimeoutMillis(
    visuals: SnackbarVisuals,
    accessibilityManager: AccessibilityManager?
): Long {
    val durationMillis = when (visuals.duration) {
        SnackbarDuration.Short -> 4000L
        SnackbarDuration.Long -> 10000L
        SnackbarDuration.Indefinite -> Long.MAX_VALUE
    }
    if (durationMillis == Long.MAX_VALUE) return durationMillis
    return accessibilityManager?.calculateRecommendedTimeoutMillis(
        originalTimeoutMillis = durationMillis,
        containsIcons = true,
        containsText = true,
        containsControls = visuals.actionLabel != null
    ) ?: durationMillis
}
