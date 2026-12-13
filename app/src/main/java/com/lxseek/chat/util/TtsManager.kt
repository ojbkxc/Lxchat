package com.lxseek.chat.util

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Collections
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * Connection details for provider-backed (network) TTS synthesis via the OpenAI-compatible
 * `POST {base}/audio/speech` endpoint. Null config means "use the system TTS engine".
 */
data class NetworkTtsConfig(
    val baseUrl: String,
    val apiKey: String,
    val model: String,
    val voice: String,
)

data class TtsDiagnosticInfo(
    val initialized: Boolean,
    val available: Boolean,
    val engineName: String?,
    val availableEngines: List<String>,
    val langMissingData: Boolean,
    val lastInitStatus: String,
    val lastSpeakResult: String,
    val lastLanguageResult: String,
)

object TtsManager {
    private const val TAG = "TtsManager"
    private const val MAX_LOG = 300
    private const val WATCHDOG_TIMEOUT_MS = 30_000L
    private const val SYSTEM_INIT_TIMEOUT_MS = 5_000L
    /** 单次网络 TTS 音频的播放时长上限：回调彻底丢失时兜底释放，防 isPlaying 永久卡 true。 */
    private const val NET_PLAYBACK_TIMEOUT_MS = 10 * 60_000L
    /** 引擎初始化期间缓冲的流式句子数上限：引擎持续失败时丢弃最旧条目，避免无限累积。 */
    private const val MAX_PENDING_STREAM_UTTERANCES = 200
    /** 回声兜底（H2c）保留的最近播放文本条数。 */
    private const val RECENT_SPOKEN_HISTORY = 8
    private val mainHandler = Handler(Looper.getMainLooper())
    private val logBuffer = Collections.synchronizedList(mutableListOf<String>())
    private val logTimeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    private val watchdogScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    @Volatile private var watchdogJob: Job? = null

    @Volatile private var tts: TextToSpeech? = null
    @Volatile private var initialized = false
    private val systemLock = Any()
    private val systemQueue = SystemTtsQueue(MAX_PENDING_STREAM_UTTERANCES)
    private var initGeneration = 0
    private var initializing = false
    private var initTimeout: Runnable? = null
    private var originalVoice: Voice? = null
    private var activeLanguage = "system"
    @Volatile private var enginesToTry: List<String?> = emptyList()
    @Volatile private var currentEngineIndex = 0

    private val _isAvailable = MutableStateFlow(false)
    val isAvailable: StateFlow<Boolean> = _isAvailable.asStateFlow()
    private val _isPlaying = MutableStateFlow(false)
    val isPlaying: StateFlow<Boolean> = _isPlaying.asStateFlow()
    private val _langMissingData = MutableStateFlow(false)
    val langMissingData: StateFlow<Boolean> = _langMissingData.asStateFlow()
    private val _lastInitStatus = MutableStateFlow("IDLE")
    val lastInitStatus: StateFlow<String> = _lastInitStatus.asStateFlow()
    private val _lastSpeakResult = MutableStateFlow("")
    val lastSpeakResult: StateFlow<String> = _lastSpeakResult.asStateFlow()
    private val _lastLanguageResult = MutableStateFlow("")
    val lastLanguageResult: StateFlow<String> = _lastLanguageResult.asStateFlow()

    @Volatile private var appContext: Context? = null

    /**
     * Optional resolver that returns provider-backed synthesis config when the user has chosen a
     * TTS provider model in settings. Null (or null result) routes through the system engine.
     * Injected from [com.lxseek.chat.viewmodel.ChatViewModel] after init.
     */
    @Volatile var networkTtsConfig: (() -> NetworkTtsConfig?)? = null
    @Volatile private var netPlayer: MediaPlayer? = null
    private val networkScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private const val NET_SPEECH_PATH = "/audio/speech"

    // ── Streaming read-aloud queue (sentence-by-sentence during generation) ──
    // System TTS appends natively via QUEUE_ADD; provider TTS chunks are synthesized and
    // played strictly in order by a single consumer coroutine.
    private val streamLock = Any()
    private val streamChannel = Channel<String>(Channel.UNLIMITED)
    private var streamConsumerJob: Job? = null
    @Volatile private var streamRate = 1.0f
    // ── 回声抑制（H2c）：记录最近提交播放的文本，供语音对话侧比对识别结果 ──
    private val recentSpokenLock = Any()
    private val recentSpoken = ArrayDeque<String>(RECENT_SPOKEN_HISTORY)

    /** 最近提交给 TTS 播放的文本（最旧在前），用于识别文本与播报高度相似时的环路兜底。 */
    val recentSpokenTexts: List<String>
        get() = synchronized(recentSpokenLock) { recentSpoken.toList() }

    private fun rememberSpoken(text: String) {
        if (text.isBlank()) return
        synchronized(recentSpokenLock) {
            recentSpoken.addLast(text)
            while (recentSpoken.size > RECENT_SPOKEN_HISTORY) recentSpoken.removeFirst()
        }
    }

    // ── 音频焦点（M1）：播放前请求瞬时焦点（其他应用压低音量），丢焦即停止播放 ──
    @Volatile private var audioManager: AudioManager? = null
    @Volatile private var focusRequest: AudioFocusRequest? = null
    @Volatile private var focusListener: AudioManager.OnAudioFocusChangeListener? = null

    private fun requestPlaybackFocus(): Boolean {
        val ctx = appContext ?: return false
        val am = audioManager ?: (ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager)
            ?.also { audioManager = it }
            ?: return false
        // P2-8：listener 单例复用——此前每句朗读都 new 一个 listener 覆盖成员字段，
        // abandon 只能释放最后一个，被覆盖的旧条目永久滞留在 AudioManager 侧。
        val listener = focusListener ?: AudioManager.OnAudioFocusChangeListener { change ->
            when (change) {
                AudioManager.AUDIOFOCUS_LOSS,
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
                -> {
                    log("W", "Audio focus lost ($change) — stopping TTS playback")
                    stop()
                }
            }
        }.also { focusListener = it }
        val result = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            // P2-8：AudioFocusRequest 同样单例复用——重复 request/abandon 均针对同一条目，
            // 不再出现"每句新建请求覆盖成员、旧请求失去引用无法 abandon"的泄漏。
            val request = focusRequest ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANT)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setOnAudioFocusChangeListener(listener)
                .build()
                .also { focusRequest = it }
            am.requestAudioFocus(request)
        } else {
            @Suppress("DEPRECATION")
            am.requestAudioFocus(
                listener,
                AudioManager.STREAM_MUSIC,
                AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
            )
        }
        if (result != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            log("W", "requestAudioFocus not granted ($result) — playing anyway")
        }
        return result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }

    private fun abandonPlaybackFocus() {
        val am = audioManager ?: return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                focusRequest?.let { am.abandonAudioFocusRequest(it) }
            } else {
                focusListener?.let { am.abandonAudioFocus(it) }
            }
        } catch (e: Throwable) {
            log("W", "abandonAudioFocus failed: ${e.message}")
        }
        // P2-8：不再把 focusRequest/focusListener 置 null——二者单例复用，下次
        // request 直接重用同一条目；重复 abandon 同一请求对象系统侧幂等无害。
    }

    private fun log(level: String, msg: String) {
        val ts = synchronized(logTimeFormat) { logTimeFormat.format(Date()) }
        val entry = "$ts $level/$TAG: $msg"
        if (level == "E") DebugLog.e(TAG, msg) else DebugLog.d(TAG, msg)
        when (level) {
            "E" -> com.lxseek.chat.util.AppLog.e(TAG, msg)
            "W" -> com.lxseek.chat.util.AppLog.w(TAG, msg)
            "I" -> com.lxseek.chat.util.AppLog.i(TAG, msg)
            else -> com.lxseek.chat.util.AppLog.d(TAG, msg)
        }
        synchronized(logBuffer) {
            logBuffer.add(entry)
            if (logBuffer.size > MAX_LOG) logBuffer.removeAt(0)
        }
    }

    fun getLogText(): String {
        val sb = StringBuilder()
        sb.append("=== TTS Diagnostic Log ===\n")
        sb.append("Date: ").append(SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())).append('\n')
        sb.append("App: LxChat v${com.lxseek.chat.BuildConfig.VERSION_NAME}\n")
        val info = getDiagnosticInfo()
        sb.append("Initialized: ${info.initialized}\n")
        sb.append("Available: ${info.available}\n")
        sb.append("Engine: ${info.engineName}\n")
        sb.append("Available engines: ${info.availableEngines}\n")
        sb.append("Lang missing data: ${info.langMissingData}\n")
        sb.append("Last init status: ${info.lastInitStatus}\n")
        sb.append("Last speak result: ${info.lastSpeakResult}\n")
        sb.append("Last language result: ${info.lastLanguageResult}\n")
        sb.append("=== Log Entries ===\n")
        synchronized(logBuffer) { for (e in logBuffer) sb.append(e).append('\n') }
        return sb.toString()
    }

    fun clearLog() { synchronized(logBuffer) { logBuffer.clear() } }

    fun init(context: Context) = synchronized(systemLock) {
        if (initialized || initializing) return@synchronized
        initializing = true
        val appCtx = context.applicationContext
        this.appContext = appCtx
        _lastInitStatus.value = "PENDING"
        val pm = appCtx.packageManager
        val ttsIntent = Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE)
        val resolvedEngines = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentServices(ttsIntent, PackageManager.ResolveInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentServices(ttsIntent, 0)
            }.map { it.serviceInfo.packageName }
        } catch (e: Throwable) {
            log("W", "queryIntentServices(TTS) failed: ${e.message}")
            emptyList()
        }
        val defaultEngine = try {
            Settings.Secure.getString(appCtx.contentResolver, "tts_default_synth")
        } catch (e: Throwable) {
            log("W", "read tts_default_synth failed: ${e.message}")
            null
        }
        log("D", "PM resolved engines: $resolvedEngines")
        log("D", "System default engine: $defaultEngine")
        // System-voice-first engine ordering. The 2-arg TextToSpeech constructor is tried first
        // so the user's system-selected voice (e.g. Xiaomi 小爱同学 gentle voice) is inherited.
        // OEM explicit binding (Xiaomi -> 小米引擎, OPPO -> OPPO 引擎, Samsung -> Samsung TTS, ...)
        // is only a fallback when the 2-arg default fails to init. Unknown brand mappings are
        // skipped silently, so this can never make things worse.
        val oemEngines = resolveOemTtsEngines(Build.MANUFACTURER, pm)
        enginesToTry = mutableListOf<String?>().apply {
            // 1) The neutral 2-arg constructor — resolves the system default engine AND inherits
            //    the user's chosen voice from system TTS settings (e.g. Xiaomi 小爱同学 gentle
            //    voice). Must be tried FIRST so the system-selected voice is preserved; the
            //    3-arg explicit-engine constructor below does NOT carry that voice preference on
            //    many OEM engines and would fall back to the engine's factory default voice.
            add(null)
            // 2) The device's own bundled OEM engine(s) — fallback when the 2-arg default fails
            //    to init. Deterministic stock engine per brand.
            for (e in oemEngines) if (e !in this) add(e)
            // 3) The directly-read system default engine (tts_default_synth) — same engine as
            //    the 2-arg path but bound explicitly; kept as a fallback for robustness.
            if (!defaultEngine.isNullOrEmpty() && defaultEngine !in this) add(defaultEngine)
            // 4) System-bundled resolved engines (preinstalled by the OEM). This dynamically
            //    catches ANY brand's own engine — even ones not listed in the explicit OEM map
            //    above (魅族 / 中兴 / 传音 / ...) — because the OEM's engine is always a system
            //    app. It runs after the explicit map so listed brands keep their exact engine.
            val systemEngines = resolvedEngines
                .filter { it !in oemEngines && isSystemApp(it, pm) && isEngineInstalled(it, pm) }
            for (e in systemEngines) if (e !in this) add(e)
            // 5) Other resolved engines (deduped).
            for (e in resolvedEngines) if (e !in this) add(e)
            // 6) Last-resort curated engines (Google / Xiaomi) for devices that resolve none.
            if ("com.google.android.tts" !in this) add("com.google.android.tts")
            if ("com.xiaomi.mibrain.speech" !in this) add("com.xiaomi.mibrain.speech")
        }
        currentEngineIndex = 0
        log("D", "OEM engines: $oemEngines; default=$defaultEngine; enginesToTry (null=2-arg): $enginesToTry")
        tryNextEngine(appCtx)
    }

    // OEM -> bundled TTS engine package(s). Only entries that resolve to a real, installed
    // engine are ever tried; any unmatched hint is skipped silently and never hurts behaviour.
    // (Vendor package ids can vary across ROMs, so a wrong hint simply falls through.)
    private val OEM_TTS_ENGINES = mapOf(
        "xiaomi" to listOf("com.xiaomi.mibrain.speech"),
        "redmi" to listOf("com.xiaomi.mibrain.speech"),
        "poco" to listOf("com.xiaomi.mibrain.speech"),
        "samsung" to listOf("com.samsung.SMT"),
        "huawei" to listOf("com.huawei.tts"),
        "honor" to listOf("com.hihonor.speechkit"),
        "oppo" to listOf("com.oppo.smart.tts"),
        "realme" to listOf("com.realme.tts"),
        "oneplus" to listOf("com.oneplus.tts"),
        "vivo" to listOf("com.vivo.vivoai.tts"),
        "iqoo" to listOf("com.vivo.vivoai.tts"),
        "google" to listOf("com.google.android.tts"),
    )

    private fun resolveOemTtsEngines(manufacturer: String?, packageManager: PackageManager): List<String> {
        val brand = manufacturer?.lowercase() ?: return emptyList()
        val mapped = OEM_TTS_ENGINES.entries
            .firstOrNull { (key, _) -> brand.contains(key) }
            ?.value
            ?: emptyList()
        return mapped.filter { isEngineInstalled(it, packageManager) }
    }

    private fun isEngineInstalled(pkg: String, packageManager: PackageManager): Boolean = try {
        packageManager.getPackageInfo(pkg, 0).applicationInfo?.enabled == true
    } catch (_: Throwable) {
        false
    }

    private fun isSystemApp(pkg: String, packageManager: PackageManager): Boolean = try {
        val flags = packageManager.getPackageInfo(pkg, 0).applicationInfo?.flags ?: 0
        (flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM != 0) ||
            (flags and android.content.pm.ApplicationInfo.FLAG_UPDATED_SYSTEM_APP != 0)
    } catch (_: Throwable) {
        false
    }

    // All initialization transitions use systemLock. A constructor can call OnInitListener
    // before it returns; posting the result ensures tts is assigned before it is inspected.
    private fun tryNextEngine(ctx: Context) {
        if (currentEngineIndex >= enginesToTry.size) {
            log("E", "All engines exhausted")
            _lastInitStatus.value = "FAILED:all_exhausted"
            _lastSpeakResult.value = "ERROR:no_engine"
            initializing = false
            initialized = false
            _isAvailable.value = false
            systemQueue.clear()
            return
        }
        val engine = enginesToTry[currentEngineIndex]
        val generation = ++initGeneration
        val label = engine ?: "null(2-arg)"
        log("D", "Trying engine ${currentEngineIndex + 1}/${enginesToTry.size}: $label")
        val listener = TextToSpeech.OnInitListener { status ->
            mainHandler.post { onInitResult(generation, status, label, ctx) }
        }
        tts = try {
            if (engine == null) TextToSpeech(ctx, listener) else TextToSpeech(ctx, listener, engine)
        } catch (e: Exception) {
            log("E", "Constructor exception for $label: ${e.javaClass.simpleName}")
            null
        }
        if (tts == null) {
            skipFailedEngine(ctx)
            return
        }
        val timeout = Runnable { onInitResult(generation, TextToSpeech.ERROR, label, ctx) }
        initTimeout = timeout
        mainHandler.postDelayed(timeout, SYSTEM_INIT_TIMEOUT_MS)
    }

    private fun skipFailedEngine(ctx: Context) {
        initTimeout?.let { mainHandler.removeCallbacks(it) }
        initTimeout = null
        val generation = ++initGeneration
        tts?.let { runCatching { it.shutdown() } }
        tts = null
        currentEngineIndex++
        mainHandler.postDelayed({
            synchronized(systemLock) {
                if (initializing && generation == initGeneration) tryNextEngine(ctx)
            }
        }, 300)
    }

    fun reinit(context: Context) = synchronized(systemLock) {
        shutdown()
        init(context)
    }

    private fun onInitResult(generation: Int, status: Int, engineLabel: String, ctx: Context) =
        synchronized(systemLock) {
            val engine = tts ?: return@synchronized
            if (!initializing || generation != initGeneration) return@synchronized
            initTimeout?.let { mainHandler.removeCallbacks(it) }
            initTimeout = null
            if (status != TextToSpeech.SUCCESS) {
                log("E", "init FAILED for engine=$engineLabel status=$status")
                skipFailedEngine(ctx)
                return@synchronized
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                runCatching {
                    engine.setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ASSISTANT)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                }
            }
            val listening = runCatching { engine.setOnUtteranceProgressListener(utteranceListener(generation)) }
                .getOrDefault(TextToSpeech.ERROR)
            if (listening != TextToSpeech.SUCCESS) {
                log("E", "Unable to register progress listener for $engineLabel")
                skipFailedEngine(ctx)
                return@synchronized
            }
            originalVoice = runCatching { engine.voice }.getOrNull()
            _lastLanguageResult.value = "system:engine_default"
            activeLanguage = "system"
            initializing = false
            initialized = true
            _isAvailable.value = true
            _lastInitStatus.value = "SUCCESS:$engineLabel"
            for ((request, append) in systemQueue.drain()) {
                speakInternal(request, append)
            }
        }

    private fun utteranceListener(generation: Int) = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) {
            mainHandler.post {
                synchronized(systemLock) {
                    if (generation == initGeneration && systemQueue.start(utteranceId, SystemClock.elapsedRealtime())) {
                        restartWatchdog()
                    }
                }
            }
        }
        override fun onDone(utteranceId: String?) = finish(utteranceId)
        override fun onStop(utteranceId: String?, interrupted: Boolean) = finish(utteranceId)
        @Deprecated("Deprecated in Java")
        override fun onError(utteranceId: String?) = finish(utteranceId, TextToSpeech.ERROR)
        override fun onError(utteranceId: String?, errorCode: Int) = finish(utteranceId, errorCode)

        private fun finish(id: String?, error: Int? = null) {
            mainHandler.post {
                synchronized(systemLock) {
                    if (generation == initGeneration && systemQueue.finish(id)) {
                        if (error != null) {
                            _lastSpeakResult.value = "ERROR:playback:$error"
                            if (error == TextToSpeech.ERROR_NOT_INSTALLED_YET) _langMissingData.value = true
                            log("W", "System TTS playback failed: $error")
                        }
                        updateSystemPlayback()
                    }
                }
            }
        }
    }

    fun speak(text: String, language: String = "system", rate: Float = 1.0f): Boolean {
        if (text.isBlank()) { log("D", "speak: text is blank"); return false }
        val config = networkTtsConfig?.invoke()
        if (config != null) {
            rememberSpoken(text)
            return speakNetwork(text, rate, config)
        }

        return enqueueSystem(SystemTtsRequest(text, language, rate), append = false)
    }

    /**
     * Streaming read-aloud: queue one sentence-style chunk without interrupting what is
     * already playing. System TTS appends natively via QUEUE_ADD; provider TTS chunks are
     * synthesized and played strictly in order by a single consumer coroutine.
     */
    fun speakQueued(text: String, language: String = "system", rate: Float = 1.0f): Boolean {
        if (text.isBlank()) { log("D", "speakQueued: text is blank"); return false }
        val trimmed = text.trim()
        val config = networkTtsConfig?.invoke()
        if (config != null) {
            rememberSpoken(trimmed)
            streamRate = rate
            ensureStreamConsumer()
            streamChannel.trySend(trimmed)
            _isPlaying.value = true
            return true
        }
        return enqueueSystem(SystemTtsRequest(trimmed, language, rate), append = true)
    }

    private fun enqueueSystem(request: SystemTtsRequest, append: Boolean): Boolean = synchronized(systemLock) {
        if (initialized && tts != null) return@synchronized speakInternal(request, append)
        val context = appContext ?: run {
            _lastSpeakResult.value = "ERROR:no_engine"
            return@synchronized false
        }
        // Do not restart a failed engine scan for every automatic sentence.
        if (!initializing && append && _lastInitStatus.value.startsWith("FAILED:")) return@synchronized false
        systemQueue.buffer(request, append)
        if (!initializing) init(context)
        true
    }

    /** Single ordered consumer for provider-backed streaming chunks. */
    private fun ensureStreamConsumer() {
        synchronized(streamLock) {
            if (streamConsumerJob?.isActive == true) return
            streamConsumerJob = networkScope.launch {
                for (chunk in streamChannel) {
                    val config = networkTtsConfig?.invoke()
                    if (config == null) {
                        // Provider TTS switched off mid-stream; drop the remaining queue.
                        _isPlaying.value = false
                        abandonPlaybackFocus()
                        continue
                    }
                    _isPlaying.value = true
                    requestPlaybackFocus()
                    val audio = synthesizeNetSpeech(chunk, streamRate, config)
                    if (audio != null) {
                        // 播放兜底（M2）：MediaPlayer 回调彻底丢失时超时释放，防 isPlaying 卡 true。
                        withTimeoutOrNull(NET_PLAYBACK_TIMEOUT_MS) { playNetAudio(audio, streamRate) }
                            ?: run {
                                log("E", "Network TTS streaming playback watchdog timeout")
                                netPlayer?.let { runCatching { it.release() } }
                                netPlayer = null
                            }
                    }
                    if (streamChannel.isEmpty) { _isPlaying.value = false; abandonPlaybackFocus() }
                }
            }
        }
    }

    private fun updateSystemPlayback() {
        _isPlaying.value = systemQueue.active
        if (systemQueue.active) {
            restartWatchdog()
        } else {
            watchdogJob?.cancel()
            watchdogJob = null
            abandonPlaybackFocus()
        }
    }

    private fun restartWatchdog() {
        watchdogJob?.cancel()
        val timeout = systemQueue.nextTimeoutMs(SystemClock.elapsedRealtime(), WATCHDOG_TIMEOUT_MS)
        watchdogJob = watchdogScope.launch {
            delay(timeout)
            synchronized(systemLock) {
                if (!isActive || !systemQueue.active) return@synchronized
                val speaking = runCatching { tts?.isSpeaking == true }.getOrDefault(false)
                if (speaking && systemQueue.recoverMissingStart(SystemClock.elapsedRealtime())) {
                    restartWatchdog()
                } else {
                    log("E", "System TTS watchdog timed out")
                    _lastSpeakResult.value = "ERROR:timeout"
                    stopSystemPlayback()
                }
            }
        }
    }

    /**
     * Provider-backed TTS: synthesize the text over the network (OpenAI-compatible
     * `POST /audio/speech`) and stream the returned audio via [MediaPlayer]. Keeps [isPlaying]
     * in sync so the existing chat / voice-conversation observers behave identically to system TTS.
     */
    private fun speakNetwork(text: String, rate: Float, config: NetworkTtsConfig): Boolean {
        stop()
        _isPlaying.value = true
        requestPlaybackFocus()
        networkScope.launch {
            val audio = synthesizeNetSpeech(text, rate, config)
            if (audio == null) {
                log("E", "Network TTS synthesis failed for model=${config.model}")
                _isPlaying.value = false
                abandonPlaybackFocus()
                return@launch
            }
            // 播放兜底（M2）：MediaPlayer 既不 onCompletion 也不 onError 时超时释放。
            withTimeoutOrNull(NET_PLAYBACK_TIMEOUT_MS) { playNetAudio(audio, rate) }
                ?: run {
                    log("E", "Network TTS playback watchdog timeout")
                    netPlayer?.let { runCatching { it.release() } }
                    netPlayer = null
                }
            _isPlaying.value = false
            abandonPlaybackFocus()
        }
        return true
    }

    private suspend fun synthesizeNetSpeech(
        text: String,
        rate: Float,
        config: NetworkTtsConfig,
    ): File? = withContext(Dispatchers.IO) {
        var connection: HttpURLConnection? = null
        try {
            val url = URL(normalizeSpeechUrl(config.baseUrl))
            // 网络语音合成带 Bearer apiKey，同样受凭据明文守卫约束 —— 此前直连
            // HttpURLConnection 完全绕过了 HttpClient 的防线。
            com.lxseek.chat.api.HttpClient.guardCleartextCredentials(
                url.toString(),
                mapOf("Authorization" to "Bearer"),
            )
            connection = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 60000
                readTimeout = 60000
                doOutput = true
                setRequestProperty("Authorization", "Bearer ${config.apiKey}")
                setRequestProperty("Content-Type", "application/json")
            }
            val body = JSONObject().apply {
                put("model", config.model)
                put("input", text)
                put("voice", config.voice)
                put("speed", rate.coerceIn(0.25f, 4f))
                put("response_format", "mp3")
            }
            connection.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val code = connection.responseCode
            if (code !in 200..299) {
                val err = try {
                    connection.errorStream?.bufferedReader()?.readText() ?: "HTTP $code"
                } catch (e: Exception) { "HTTP $code" }
                log("E", "Network TTS HTTP $code: ${err.take(300)}")
                return@withContext null
            }
            val bytes = connection.inputStream.use { it.readBytes() }
            if (bytes.isEmpty()) {
                log("E", "Network TTS returned empty audio body")
                return@withContext null
            }
            val dir = File(appContext?.cacheDir ?: File(""), "net_tts")
            if (!dir.exists()) dir.mkdirs() else dir.listFiles()?.forEach { it.delete() }
            val out = File(dir, "net-tts-${System.currentTimeMillis()}.mp3")
            out.writeBytes(bytes)
            out
        } catch (e: Exception) {
            log("E", "Network TTS exception: ${e.message}")
            null
        } finally {
            connection?.disconnect()
        }
    }

    /** Play one synthesized chunk and suspend until it completes (or fails / is cancelled). */
    private suspend fun playNetAudio(file: File, rate: Float) = suspendCancellableCoroutine { cont ->
        var settled = false
        fun settle() { if (!settled) { settled = true; cont.resume(Unit) } }
        try {
            netPlayer?.let { runCatching { it.release() } }
            val mp = MediaPlayer()
            // 用 MEDIA 走扬声器正常音量。此前 fed296a8 曾用 VOICE_COMMUNICATION 想让设备 AEC
            // 把麦克风端回声抵消（避免语音对话时 VAD 把播报当用户说话），但会把普通 TTS 路由
            // 到通信流→听筒/小音量。语音对话模式的 AEC 应在该模式自身层面处理。
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            mp.setDataSource(file.absolutePath)
            mp.setOnPreparedListener {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    runCatching { it.playbackParams = PlaybackParams().setSpeed(rate.coerceIn(0.5f, 2f)) }
                }
                it.start()
            }
            mp.setOnCompletionListener {
                log("D", "Network TTS onCompletion")
                runCatching { file.delete() }
                if (netPlayer === it) netPlayer = null
                runCatching { it.release() }
                settle()
            }
            mp.setOnErrorListener { _, _, _ ->
                log("E", "Network TTS playback error")
                runCatching { file.delete() }
                if (netPlayer === mp) netPlayer = null
                runCatching { mp.release() }
                settle()
                true
            }
            netPlayer = mp
            mp.prepareAsync()
            cont.invokeOnCancellation {
                runCatching { mp.stop() }
                runCatching { mp.release() }
                runCatching { file.delete() }
                if (netPlayer === mp) netPlayer = null
            }
        } catch (e: Exception) {
            log("E", "Network TTS playback init exception: ${e.message}")
            runCatching { file.delete() }
            settle()
        }
    }

    /** Accepts either a full `/audio/speech` endpoint or an OpenAI-compatible base URL. */
    private fun normalizeSpeechUrl(raw: String): String {
        val base = raw.trim().trimEnd('/')
        if (base.isEmpty()) return base
        return if (base.endsWith(NET_SPEECH_PATH)) base else "$base$NET_SPEECH_PATH"
    }

    private fun speakInternal(request: SystemTtsRequest, append: Boolean): Boolean {
        val engine = tts ?: return false
        val wasActive = systemQueue.active
        if (!append) {
            systemQueue.clear()
            runCatching { engine.stop() }
        }
        if (!setSystemLanguage(engine, request.language)) {
            updateSystemPlayback()
            return false
        }
        val rate = request.rate.takeIf { it.isFinite() }?.coerceIn(0.5f, 2f) ?: 1f
        if (runCatching { engine.setSpeechRate(rate) }.getOrDefault(TextToSpeech.ERROR) != TextToSpeech.SUCCESS) {
            _lastSpeakResult.value = "ERROR:speech_rate"
            updateSystemPlayback()
            return false
        }
        if (!wasActive) runCatching { requestPlaybackFocus() }
        val chunks = splitSystemTtsText(request.text, TextToSpeech.getMaxSpeechInputLength())
            .filterNot(String::isBlank)
        for ((index, text) in chunks.withIndex()) {
            val add = append || index > 0
            val mode = if (add) TextToSpeech.QUEUE_ADD else TextToSpeech.QUEUE_FLUSH
            val id = UUID.randomUUID().toString()
            // The queue grace covers missing onStart. Once started, a long text at low speed
            // needs much more time than a short streaming sentence.
            val playbackTimeout = WATCHDOG_TIMEOUT_MS + (text.length * 250L / rate).toLong()
            systemQueue.enqueue(id, append = add, playbackTimeoutMs = playbackTimeout)
            val result = runCatching { engine.speak(text, mode, null, id) }.getOrDefault(TextToSpeech.ERROR)
            if (result != TextToSpeech.SUCCESS) {
                systemQueue.finish(id)
                _lastSpeakResult.value = "ERROR:enqueue:$result"
                updateSystemPlayback()
                return index > 0
            }
            rememberSpoken(text)
        }
        _lastSpeakResult.value = "SUCCESS"
        updateSystemPlayback()
        return true
    }

    private fun setSystemLanguage(engine: TextToSpeech, language: String): Boolean {
        if (language == activeLanguage) return true
        val locale = when (language) {
            "en" -> Locale.US
            "zh" -> Locale.SIMPLIFIED_CHINESE
            else -> originalVoice?.locale ?: Locale.getDefault()
        }
        val result = runCatching {
            val voice = originalVoice
            if (language == "system" && voice != null) engine.setVoice(voice) else engine.setLanguage(locale)
        }.getOrDefault(TextToSpeech.ERROR)
        _lastLanguageResult.value = "$language:${langResultToString(result)}"
        _langMissingData.value = result == TextToSpeech.LANG_MISSING_DATA
        if (result < 0) {
            _lastSpeakResult.value = "ERROR:language:${langResultToString(result)}"
            return false
        }
        activeLanguage = language
        return true
    }

    private fun langResultToString(result: Int): String = when (result) {
        TextToSpeech.LANG_AVAILABLE -> "AVAILABLE"
        TextToSpeech.LANG_COUNTRY_AVAILABLE -> "COUNTRY_AVAILABLE"
        TextToSpeech.LANG_COUNTRY_VAR_AVAILABLE -> "COUNTRY_VAR_AVAILABLE"
        TextToSpeech.LANG_NOT_SUPPORTED -> "NOT_SUPPORTED"
        TextToSpeech.LANG_MISSING_DATA -> "MISSING_DATA"
        else -> "UNKNOWN:$result"
    }

    private fun stopSystemPlayback() {
        systemQueue.clear()
        runCatching { tts?.stop() }
        updateSystemPlayback()
    }

    fun stop() = synchronized(systemLock) {
        stopSystemPlayback()
        netPlayer?.let { runCatching { it.stop() }; runCatching { it.release() } }; netPlayer = null
        while (streamChannel.tryReceive().isSuccess) { /* drain */ }
    }

    fun shutdown() = synchronized(systemLock) {
        initGeneration++
        initTimeout?.let { mainHandler.removeCallbacks(it) }
        initTimeout = null
        initializing = false
        stop()
        runCatching { tts?.shutdown() }
        tts = null
        originalVoice = null
        activeLanguage = "system"
        initialized = false
        _isAvailable.value = false
        _langMissingData.value = false
        _lastInitStatus.value = "IDLE"
        _lastSpeakResult.value = ""
        _lastLanguageResult.value = ""
    }

    fun getDiagnosticInfo(): TtsDiagnosticInfo {
        val engine = tts
        return TtsDiagnosticInfo(
            initialized = initialized, available = _isAvailable.value,
            engineName = engine?.defaultEngine,
            availableEngines = engine?.engines?.map { it.name } ?: emptyList(),
            langMissingData = _langMissingData.value,
            lastInitStatus = _lastInitStatus.value, lastSpeakResult = _lastSpeakResult.value, lastLanguageResult = _lastLanguageResult.value,
        )
    }

    /** Settings preview always exercises Android's local engine, never a provider API. */
    fun testSystemSpeak(language: String, rate: Float): Boolean = synchronized(systemLock) {
        stop()
        _lastSpeakResult.value = ""
        val phrase = when (language) {
            "en" -> "Hello, this is a text-to-speech test."
            "zh" -> "你好，这是语音测试。"
            else -> "Hello. 你好，这是语音测试。"
        }
        enqueueSystem(SystemTtsRequest(phrase, language, rate), append = false)
    }
    fun systemTtsSettingsIntent(): Intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
    fun installTtsDataIntent(): Intent = Intent(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA)
    fun installGoogleTtsIntent(): Intent = Intent(Intent.ACTION_VIEW, android.net.Uri.parse("market://details?id=com.google.android.tts"))

    fun stripMarkdown(text: String): String {
        if (text.isEmpty()) return text
        var s = text
        for ((pattern, replacement) in STRIP_MARKDOWN_RULES) s = s.replace(pattern, replacement)
        return s.trim()
    }

    /** [stripMarkdown] 的正则只编译一次；顺序即剥离顺序。 */
    private val STRIP_MARKDOWN_RULES = listOf(
        Regex("`{1,3}[^`]*`{1,3}") to "",
        Regex("!\\[[^\\]]*\\]\\([^)]*\\)") to "",
        Regex("\\[([^\\]]*)\\]\\([^)]*\\)") to "$1",
        Regex("#+\\s*", RegexOption.MULTILINE) to "",
        Regex("[*_~>|]") to "",
        Regex("^[-*+]\\s+", RegexOption.MULTILINE) to "",
        Regex("^\\d+\\.\\s+", RegexOption.MULTILINE) to "",
        Regex("\\s+") to " ",
    )
}
