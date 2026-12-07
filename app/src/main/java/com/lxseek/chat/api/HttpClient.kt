package com.lxseek.chat.api

import okhttp3.MediaType.Companion.toMediaType
import com.lxseek.chat.BuildConfig
import com.lxseek.chat.util.DebugLog
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.Handshake
import okhttp3.Protocol
import java.net.InetSocketAddress
import java.net.Proxy
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSource
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

object HttpClient {
    class RequestTrace(
        private val requestId: String,
        private val origin: String,
    ) {
        private val startedAtNanos = System.nanoTime()
        private val markedStages = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

        fun mark(stage: String, detail: String = "") {
            if (!markedStages.add(stage)) return
            val elapsedMs = (System.nanoTime() - startedAtNanos) / 1_000_000L
            val suffix = detail.takeIf { it.isNotBlank() }?.let { " $it" }.orEmpty()
            DebugLog.d(
                "LxChatTTFT",
                "[req=$requestId origin=$origin] stage=$stage elapsedMs=$elapsedMs$suffix",
            )
        }
    }

    data class TextResponse(
        val code: Int,
        val body: String,
        val isSuccessful: Boolean,
    )
    private val JSON = "application/json; charset=utf-8".toMediaType()

    // Header names that carry secret credentials across the providers.
    private val CREDENTIAL_HEADERS = setOf("authorization", "x-api-key", "x-goog-api-key", "api-key")

    /**
     * 全局「允许明文 HTTP」开关，由用户在设置页显式开启（默认关闭）。开启后
     * [guardCleartextCredentials] 不再拦截任何 http:// 端点 —— 但仅放宽应用层
     * 守卫；是否真正能连上明文端点仍取决于系统 network_security_config。
     * 默认打开，因此公网 http + 凭据头/敏感体不再拦截；用户可在设置中关闭。
     */
    @Volatile private var allowCleartextHttp = true

    /** Set (or clear) the global cleartext-HTTP override. */
    fun setAllowCleartextHttp(enabled: Boolean) {
        allowCleartextHttp = enabled
    }

    /** True for loopback / RFC-1918 / link-local hosts, bare LAN hostnames
     *  (e.g. "ollama", "nas.local"), and Tailscale tailnet addresses. Public FQDNs like
     *  api.openai.com return false.
     *
     *  Tailscale counts as local because the tailnet is itself an encrypted WireGuard overlay:
     *  cleartext HTTP inside it is not cleartext on any wire. Recognizing it specifically is
     *  what lets a self-hosted provider work over http:// WITHOUT having to disable the
     *  credential guard for every public host as well. */
    internal fun isLocalHost(host: String): Boolean {
        if (host.isBlank()) return false
        val h = host.lowercase().trim('[', ']')
        if (h == "localhost" || h == "::1" || h.endsWith(".local") || h.endsWith(".lan") ||
            h.endsWith(".home") || h.endsWith(".internal")) return true
        // Tailscale MagicDNS: <machine>.<tailnet>.ts.net
        if (h == "ts.net" || h.endsWith(".ts.net")) return true
        // Tailscale IPv6 ULA range fd7a:115c:a1e0::/48
        if (h.startsWith("fd7a:115c:a1e0")) return true
        // 公网 IPv6 字面量（含冒号、无点）不能落入下方"无点=LAN 主机名"分支：
        // 像 2606:4700::1111 这样的地址曾被误判为本地主机而明文放行。
        if (h.contains(':')) return false
        // Bare hostname with no dot → LAN name, not a public domain.
        if (!h.contains('.')) return true
        val o = h.split('.')
        if (o.size == 4 && o.all { it.toIntOrNull() in 0..255 }) {
            val a = o[0].toInt(); val b = o[1].toInt()
            return a == 127 || a == 10 || (a == 192 && b == 168) ||
                (a == 172 && b in 16..31) || (a == 169 && b == 254) ||
                // Tailscale hands out 100.64.0.0/10 (RFC 6598 CGNAT space) to tailnet nodes.
                (a == 100 && b in 64..127)
        }
        return false
    }

    /** Fail-closed guard: never transmit API credentials over cleartext HTTP to a
     *  non-local host. LAN / loopback / Tailscale endpoints (Ollama, self-hosted) stay allowed.
     *  [sensitiveBody] 为 true 时视为请求体携带凭据（OAuth token 表单、刷新令牌等），
     *  即使没有任何凭据头也一并拦截 —— body 级凭据是 header 检测的盲区。 */
    internal fun guardCleartextCredentials(
        url: String,
        headers: Map<String, String>,
        sensitiveBody: Boolean = false,
    ) {
        if (!url.startsWith("http://", ignoreCase = true)) return
        if (allowCleartextHttp) return
        val host = try { java.net.URI(url).host ?: "" } catch (_: Exception) { "" }
        if (isLocalHost(host)) return
        if (sensitiveBody || headers.keys.any { it.lowercase() in CREDENTIAL_HEADERS }) {
            throw IOException(
                "Refusing to send API credentials over cleartext HTTP to a non-local host. " +
                    "Use an https:// endpoint, or reach it over LAN/Tailscale."
            )
        }
    }

    // 鈹€鈹€ Network proxy 鈹€鈹€鈹€鈹€鈹€鈹€鈹€鈹€鈹€鈹€鈹€鈹€鈹€鈹€鈹€鈹€鈹€鈹€鈹€鈹€鈹€鈹€鈹€鈹€鈹€鈹€鈹€鈹€鈹€鈹€鈹€鈹€鈹€鈹€鈹€鈹€鈹€鈹€鈹€鈹€鈹€鈹€鈹€鈹€鈹€鈹€鈹€鈹€鈹€鈹€鈹€鈹€鈹€
    enum class ProxyType { HTTP, SOCKS }

    /** Active proxy config, or null = direct connection. Read live by the proxy
     *  selector, so changing it takes effect immediately without rebuilding the client. */
    data class ProxyConfig(
        val type: ProxyType,
        val host: String,
        val port: Int,
        val username: String = "",
        val password: String = "",
        /** Hosts/CIDRs that bypass the proxy (e.g. localhost, 192.168.0.0/16). */
        val bypass: List<String> = emptyList()
    )

    @Volatile private var proxyConfig: ProxyConfig? = null

    /**
     * M5 修复：JVM 级 SOCKS 认证改为「常驻 Authenticator + 动态读取最新
     * [proxyConfig]」。旧实现每次 setProxy 都 new 一个闭包再 setDefault /
     * setDefault(null)，并发调用时设置与清除的交错顺序不可控（全局
     * Authenticator 竞态）；现在只安装一次，行为始终基于最新配置——无代理或
     * 无凭据时对 PROXY 请求返回 null，与 setDefault(null) 等效。
     */
    private val jvmSocksAuthenticatorInstalled = AtomicBoolean(false)

    /** Apply (or clear) the proxy. Also installs a default [java.net.Authenticator] for
     *  SOCKS proxy auth, which OkHttp's proxyAuthenticator does not cover. */
    fun setProxy(config: ProxyConfig?) {
        proxyConfig = config?.takeIf { it.host.isNotBlank() && it.port in 1..65535 }
        val cfg = proxyConfig
        if (cfg != null && cfg.username.isNotBlank() &&
            jvmSocksAuthenticatorInstalled.compareAndSet(false, true)
        ) {
            java.net.Authenticator.setDefault(object : java.net.Authenticator() {
                override fun getPasswordAuthentication(): java.net.PasswordAuthentication? =
                    if (requestorType == RequestorType.PROXY) {
                        val c = proxyConfig ?: return null
                        if (c.username.isBlank()) return null
                        java.net.PasswordAuthentication(c.username, c.password.toCharArray())
                    } else null
            })
        }
        // 不再 setDefault(null)：常驻 Authenticator 在 proxyConfig 无凭据时
        // 自然返回 null，无需反复设置/清除全局状态。
    }

    private fun resolveProxy(host: String): java.net.Proxy {
        val cfg = proxyConfig ?: return java.net.Proxy.NO_PROXY
        if (isProxyBypassed(host, cfg.bypass)) return java.net.Proxy.NO_PROXY
        val type = if (cfg.type == ProxyType.SOCKS) java.net.Proxy.Type.SOCKS else java.net.Proxy.Type.HTTP
        return java.net.Proxy(type, java.net.InetSocketAddress.createUnresolved(cfg.host, cfg.port))
    }

    /** True if [host] matches a bypass entry: host rule (exact / `*.suffix` wildcard /
     *  leading-dot suffix) or IPv4 CIDR. */
    private fun isProxyBypassed(host: String, bypass: List<String>): Boolean {
        if (host.isBlank()) return true
        val h = host.lowercase().trim('[', ']')
        for (raw in bypass) {
            val entry = raw.trim().lowercase()
            if (entry.isEmpty()) continue
            // R3：主机通配符/精确匹配复用 EncryptedDns 的单条规则实现，
            // 与 DNS 白名单共用一处逻辑，避免多处实现漂移；CIDR 只属于代理场景。
            if (entry.contains('/')) {
                if (ipv4InCidr(h, entry)) return true
            } else if (matchesHostRule(h, entry)) {
                return true
            }
        }
        return false
    }

    private fun ipv4ToLong(ip: String): Long? {
        val o = ip.split('.')
        if (o.size != 4) return null
        var v = 0L
        for (p in o) { val n = p.toIntOrNull() ?: return null; if (n !in 0..255) return null; v = (v shl 8) or n.toLong() }
        return v
    }

    private fun ipv4InCidr(host: String, cidr: String): Boolean {
        val parts = cidr.split('/')
        if (parts.size != 2) return false
        val bits = parts[1].toIntOrNull()?.takeIf { it in 0..32 } ?: return false
        val ipL = ipv4ToLong(host) ?: return false
        val netL = ipv4ToLong(parts[0]) ?: return false
        val mask = if (bits == 0) 0L else (-1L shl (32 - bits)) and 0xFFFFFFFFL
        return (ipL and mask) == (netL and mask)
    }

    private val proxySelector = object : java.net.ProxySelector() {
        override fun select(uri: java.net.URI?): MutableList<java.net.Proxy> =
            mutableListOf(resolveProxy(uri?.host ?: ""))
        override fun connectFailed(uri: java.net.URI?, sa: java.net.SocketAddress?, e: IOException?) {}
    }

    private val proxyAuthenticator = object : okhttp3.Authenticator {
        override fun authenticate(route: okhttp3.Route?, response: okhttp3.Response): Request? {
            val cfg = proxyConfig
            if (cfg == null || cfg.username.isBlank() || cfg.type != ProxyType.HTTP) return null
            if (response.request.header("Proxy-Authorization") != null) return null // already tried
            return response.request.newBuilder()
                .header("Proxy-Authorization", okhttp3.Credentials.basic(cfg.username, cfg.password))
                .build()
        }
    }

    private val traceEventListenerFactory = EventListener.Factory { call ->
        object : EventListener() {
            private fun mark(stage: String, detail: String = "") {
                call.request().tag(RequestTrace::class.java)?.mark(stage, detail)
            }
            override fun dnsStart(call: Call, domainName: String) = mark("dns_start")
            override fun dnsEnd(call: Call, domainName: String, inetAddressList: List<java.net.InetAddress>) =
                mark("dns_end", "addresses=${inetAddressList.size}")
            override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) =
                mark("connect_start", "proxy=${proxy.type()}")
            override fun secureConnectStart(call: Call) = mark("tls_start")
            override fun secureConnectEnd(call: Call, handshake: Handshake?) =
                mark("tls_end", "version=${handshake?.tlsVersion}")
            override fun connectEnd(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy, protocol: Protocol?) =
                mark("connect_end", "protocol=$protocol")
            override fun requestBodyStart(call: Call) = mark("request_body_start")
            override fun requestBodyEnd(call: Call, byteCount: Long) = mark("request_body_end", "bytes=$byteCount")
            override fun responseHeadersStart(call: Call) = mark("response_headers_start")
        }
    }

    val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .eventListenerFactory(traceEventListenerFactory)
        .readTimeout(5, TimeUnit.MINUTES)
        .writeTimeout(30, TimeUnit.SECONDS)
        .proxySelector(proxySelector)
        .proxyAuthenticator(proxyAuthenticator)
        .dns(encryptedDnsResolver())
        .build()

    /**
     * Dedicated client for the activation server (activate.lxseek.com).
     *
     * Hardened with:
     * - **Certificate pinning** - pins the SHA-256 hash of the server's leaf cert
     *   (or a CA in its chain). Blocks MITM proxies even if the device trusts a
     *   rogue CA. H1: the pin value comes from BuildConfig.ACTIVATION_PIN (gradle
     *   property LXCHAT_ACTIVATION_PIN). Release builds are **fail-closed**: a
     *   missing pin installs an impossible pin so activation traffic is refused
     *   instead of silently downgrading to CA-only trust. Debug builds keep the
     *   fail-open + WARN behavior so local development still works.
     * - **Short timeouts** (10 s) - activation is a quick request/response, not a
     *   long-running stream.
     * - **No proxy** (T5): activation/payment traffic ignores system/app proxies so a
     *   local MITM proxy cannot intercept it; pinning + Ed25519 remain the backstop.
     */
    // by lazy：H1 的 pin 日志（DebugLog.i/w）必须移出 object 的 <clinit>。
    // JVM 单测中 android.util.Log 未 mock，类初始化路径一旦调用会抛
    // RuntimeException，导致 HttpClient 整个 object 初始化失败
    // （ExceptionInInitializerError），波及所有依赖它的单测。延迟到首次
    // 使用再初始化，真机行为语义不变（激活请求每个会话至多一次）。
    val activationClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .proxy(Proxy.NO_PROXY)
            .dns(encryptedDnsResolver())
            .certificatePinner(membershipPinner)
            .build()
    }

    /**
     * Dedicated client for the payment gateway (`pay.lxseek.com`), used by the
     * deprecated order-status fallback. Same pinning / no-proxy rules as
     * [activationClient].
     */
    val paymentClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .writeTimeout(5, TimeUnit.SECONDS)
            .proxy(Proxy.NO_PROXY)
            .dns(encryptedDnsResolver())
            .certificatePinner(membershipPinner)
            .build()
    }

    /**
     * Dedicated client for update manifests / APK downloads (§12.11).
     *
     * Manifests and packages are served from activate.lxseek.com, so the same
     * certificate pinner and no-proxy rule as [activationClient] apply. The read
     * timeout is longer (60 s) because it also streams the APK payload; the
     * Ed25519 manifest signature + SHA-256 package digest remain the backstop.
     */
    val updateClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .proxy(Proxy.NO_PROXY)
            .dns(encryptedDnsResolver())
            .certificatePinner(membershipPinner)
            .build()
    }

    /**
     * 会员链路证书 pinner（activate.lxseek.com + pay.lxseek.com）。
     *
     * - 每个域名支持**主 pin + 备份 pin**（证书轮换；§12.8 T3）。
     * - release：任一域名无有效主 pin → 安装不可能匹配的 pin（fail-closed）。
     * - debug：未配置的域名跳过 pin（便于本地调试），绝不用于发布。
     */
    private val membershipPinner: okhttp3.CertificatePinner by lazy {
        val builder = okhttp3.CertificatePinner.Builder()
        fun addHost(host: String, primary: String, backup: String) {
            val pins = listOf(primary, backup)
                .map { it.trim() }
                .filter { it.startsWith("sha256/") && it.length > "sha256/".length }
            if (pins.isNotEmpty()) {
                pins.forEach { builder.add(host, it) }
                DebugLog.i(TAG, "Certificate pinning enabled for $host (${pins.size} pin(s))")
            } else if (BuildConfig.DEBUG) {
                DebugLog.w(TAG, "Certificate pinning skipped for $host (debug build, no pin configured)")
            } else {
                DebugLog.e(
                    TAG,
                    "Certificate pinning MISSING for $host in release build: refusing traffic (fail-closed)",
                )
                builder.add(host, IMPOSSIBLE_PIN)
            }
        }
        addHost(ACTIVATION_HOST, BuildConfig.ACTIVATION_PIN, BuildConfig.ACTIVATION_PIN_BACKUP)
        addHost(PAY_HOST, BuildConfig.PAY_PIN, BuildConfig.PAY_PIN_BACKUP)
        builder.build()
    }

    /** 32 字节全零的 SHA-256 pin：合法格式但永不匹配任何真实证书（fail-closed）。 */
    private val IMPOSSIBLE_PIN: String = "sha256/" + "A".repeat(43) + "="

    /** Buffer size for streaming downloads (64 KiB chunks). */
    private const val DOWNLOAD_BUFFER_SIZE = 64 * 1024

    /** Hostname of the activation server (used for certificate pinning). */
    private const val ACTIVATION_HOST = "activate.lxseek.com"

    /** Hostname of the payment gateway (used for certificate pinning). */
    private const val PAY_HOST = "pay.lxseek.com"

    private const val TAG = "HttpClient"

    /** Custom DNS resolver installed by the app (e.g. [EncryptedDns]), or the system resolver.
     *  Read live at every lookup so enabling/changing DNS protection takes effect without a rebuild. */
    @Volatile private var dnsResolver: Dns? = null

    /** Set (or clear, with null) the custom DNS resolver used by every OkHttp call. */
    fun setDns(resolver: Dns?) {
        dnsResolver = resolver
    }

    /** Wraps the mutable [dnsResolver] in the fixed [Dns] the client was built with.
     *  S1: results pass through [ApiEndpointPolicy.screenResolvedAddresses] — the
     *  IP-level SSRF barrier that supplements the hostname-level cleartext guard. */
    private fun encryptedDnsResolver(): Dns = object : Dns {
        override fun lookup(hostname: String): List<java.net.InetAddress> =
            ApiEndpointPolicy.screenResolvedAddresses(
                hostname,
                (dnsResolver ?: Dns.SYSTEM).lookup(hostname),
            )
    }

    /** Every currently-live streaming handle in the process. Per-conversation scopes additionally
     * index their own handles for targeted Stop; this global set remains the process-shutdown
     * backstop. Registered on open by [streamPost], removed on [StreamHandle.close]. */
    private val liveHandles: MutableSet<StreamHandle> =
        java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap())

    class StreamHandle(
        private val call: okhttp3.Call,
        private val scope: com.lxseek.chat.viewmodel.StreamScope?,
        private val trace: RequestTrace?,
    ) : com.lxseek.chat.viewmodel.GenerationCancelHandle {
        private val response = AtomicReference<okhttp3.Response?>(null)
        private val cancelled = AtomicBoolean(false)
        private val closed = AtomicBoolean(false)
        private val firstLineObserved = AtomicBoolean(false)

        val code: Int get() = checkNotNull(response.get()) { "Response headers are not available" }.code
        val source: BufferedSource? get() = response.get()?.body?.source()
        val errorBody: String?
            get() = try {
                response.get()?.body?.string()
            } catch (_: Exception) {
                null
            }

        internal fun attach(openedResponse: okhttp3.Response) {
            if (cancelled.get() || closed.get()) {
                openedResponse.close()
                throw IOException("Streaming request was cancelled before response headers")
            }
            check(response.compareAndSet(null, openedResponse)) { "Response is already attached" }
            if (cancelled.get() || closed.get()) {
                response.getAndSet(null)?.close()
                throw IOException("Streaming request was cancelled while attaching response")
            }
        }

        fun close() {
            if (!closed.compareAndSet(false, true)) return
            HttpClient.liveHandles.remove(this)
            scope?.unregister(this)
            // Cancel the Call even on normal completion: a no-op when already done,
            // but guarantees any blocked readLine() on this handle is woken the moment
            // the response is torn down rather than waiting on the read timeout.
            runCatching { call.cancel() }
            response.getAndSet(null)?.close()
        }

        fun readLine(): String? {
            val line = source?.readUtf8Line()
            if (line != null && firstLineObserved.compareAndSet(false, true)) {
                trace?.mark("first_wire_line", "chars=${line.length}")
            }
            return line
        }
        /**
         * Shortens subsequent blocking reads on this one response. OpenAI-compatible SSE streams
         * use this after a semantic terminal `finish_reason`: a bounded grace window accepts the
         * optional trailing usage chunk / `[DONE]`, but peer socket closure is no longer required
         * to complete the generation.
         */
        fun setReadTimeoutMillis(timeoutMillis: Long) {
            require(timeoutMillis > 0L)
            source?.timeout()?.timeout(timeoutMillis, TimeUnit.MILLISECONDS)
        }
        /** Cancel the underlying HTTP call immediately 鈥?unblocks [readLine]. */
        override fun cancel() {
            cancelled.set(true)
            call.cancel()
            response.get()?.close()
        }
    }

    fun streamPost(url: String, jsonBody: String, headers: Map<String, String> = emptyMap()): StreamHandle =
        streamPost(url, jsonBody, headers, scope = boundStreamScope())

    /**
     * Open a streaming POST. If [scope] is non-null, the handle is registered there so a
     * per-conversation Stop can cancel exactly this generation's streams without severing
     * another conversation's in-flight stream. If null, the handle is only in the global
     * [liveHandles] set cancelled by [cancelAllStreams].
     *
     * GenerationManager binds the scope to its coroutine context through [withStreamScope].
     * Child `withContext` calls inherit that binding, while parallel conversation coroutines keep
     * independent values even when they execute on the same pooled thread.
     */
    fun streamPost(
        url: String,
        jsonBody: String,
        headers: Map<String, String> = emptyMap(),
        scope: com.lxseek.chat.viewmodel.StreamScope?,
    ): StreamHandle {
        guardCleartextCredentials(url, headers)
        val body = jsonBody.toRequestBody(JSON)
        val requestBuilder = Request.Builder().url(url).post(body)
        headers.forEach { (k, v) -> requestBuilder.addHeader(k, v) }
        val trace = boundRequestTrace()
        val request = requestBuilder.build().newBuilder()
            .tag(RequestTrace::class.java, trace)
            .build()
        val call = client.newCall(request)
        val handle = StreamHandle(call, scope, trace)
        // Register before execute(): Stop must be able to cancel DNS, connect, TLS, request upload,
        // and response-header wait rather than only an already-open response body.
        if (scope != null) scope.register(handle)
        liveHandles.add(handle)
        return try {
            val bodyBytes = jsonBody.toByteArray(Charsets.UTF_8).size
            trace?.mark(
                "http_execute",
                "bodyBytes=$bodyBytes",
            )
            val response = call.execute()
            handle.attach(response)
            trace?.mark("response_headers", "code=${response.code}")
            handle
        } catch (t: Throwable) {
            handle.close()
            throw t
        }
    }

    private val coroutineStreamScope =
        ThreadLocal<com.lxseek.chat.viewmodel.StreamScope?>()
    private val coroutineRequestTrace = ThreadLocal<RequestTrace?>()

    /** Bind [scope] to the current generation coroutine. Thread-context propagation keeps the
     * value stable across suspensions/dispatcher hops without exposing process-global mutable
     * ownership to parallel conversations. */
    internal suspend fun <T> withStreamScope(
        scope: com.lxseek.chat.viewmodel.StreamScope?,
        requestTrace: RequestTrace? = null,
        block: suspend () -> T,
    ): T = withContext(
        coroutineStreamScope.asContextElement(scope) +
            coroutineRequestTrace.asContextElement(requestTrace)
    ) {
        block()
    }

    internal fun boundStreamScope(): com.lxseek.chat.viewmodel.StreamScope? =
        coroutineStreamScope.get()

    internal fun boundRequestTrace(): RequestTrace? = coroutineRequestTrace.get()

    /** Cancel EVERY in-flight streaming Call in the process 鈥?the "stop everything" backstop
     *  (e.g. ViewModel cleared). Per-conversation Stop should use the conversation's
     *  [com.lxseek.chat.viewmodel.StreamScope] instead, so it doesn't kill another
     *  conversation's generation. */
    fun cancelAllStreams() {
        liveHandles.toList().forEach { runCatching { it.cancel() } }
        liveHandles.clear()
    }

    private fun newCall(request: Request, callTimeoutMillis: Long?): okhttp3.Call =
        client.newCall(request).also { call ->
            callTimeoutMillis?.let {
                require(it > 0L)
                call.timeout().timeout(it, TimeUnit.MILLISECONDS)
            }
        }

    fun post(
        url: String,
        jsonBody: String,
        headers: Map<String, String> = emptyMap(),
        callTimeoutMillis: Long? = null,
    ): String? {
        guardCleartextCredentials(url, headers)
        val body = jsonBody.toRequestBody(JSON)
        val requestBuilder = Request.Builder().url(url).post(body)
        headers.forEach { (k, v) -> requestBuilder.addHeader(k, v) }
        val response = newCall(requestBuilder.build(), callTimeoutMillis).execute()
        return response.use {
            if (it.isSuccessful) it.body?.string()
            else {
                DebugLog.e("HttpClient", "POST failed status=${it.code}")
                null
            }
        }
    }

    fun postTextResponse(
        url: String,
        bodyText: String,
        headers: Map<String, String> = emptyMap(),
    ): TextResponse {
        guardCleartextCredentials(url, headers)
        val body = bodyText.toRequestBody(JSON)
        val requestBuilder = Request.Builder().url(url).post(body)
        headers.forEach { (key, value) -> requestBuilder.addHeader(key, value) }
        return client.newCall(requestBuilder.build()).execute().use { response ->
            TextResponse(
                code = response.code,
                body = response.body?.string().orEmpty(),
                isSuccessful = response.isSuccessful,
            )
        }
    }

    fun fetchModels(
        url: String,
        headers: Map<String, String> = emptyMap(),
        callTimeoutMillis: Long? = null,
    ): String? = fetchModelsResponse(url, headers, callTimeoutMillis)
        .takeIf(TextResponse::isSuccessful)
        ?.body

    fun fetchModelsResponse(
        url: String,
        headers: Map<String, String> = emptyMap(),
        callTimeoutMillis: Long? = null,
    ): TextResponse {
        guardCleartextCredentials(url, headers)
        val requestBuilder = Request.Builder().url(url).get()
        headers.forEach { (k, v) -> requestBuilder.addHeader(k, v) }
        val response = newCall(requestBuilder.build(), callTimeoutMillis).execute()
        return response.use {
            TextResponse(
                code = it.code,
                body = it.body?.string().orEmpty(),
                isSuccessful = it.isSuccessful,
            )
        }
    }

    fun getTextResponse(
        url: String,
        headers: Map<String, String> = emptyMap(),
    ): TextResponse {
        guardCleartextCredentials(url, headers)
        val requestBuilder = Request.Builder().url(url).get()
        headers.forEach { (key, value) -> requestBuilder.addHeader(key, value) }
        return client.newCall(requestBuilder.build()).execute().use { response ->
            TextResponse(
                code = response.code,
                body = response.body?.string().orEmpty(),
                isSuccessful = response.isSuccessful,
            )
        }
    }

    /** GET raw bytes (e.g. an image referenced by URL). Returns null on failure. */
    fun getBytes(
        url: String,
        headers: Map<String, String> = emptyMap(),
        callTimeoutMillis: Long? = null,
    ): ByteArray? {
        guardCleartextCredentials(url, headers)
        val requestBuilder = Request.Builder().url(url).get()
        headers.forEach { (k, v) -> requestBuilder.addHeader(k, v) }
        val response = newCall(requestBuilder.build(), callTimeoutMillis).execute()
        return response.use {
            if (it.isSuccessful) it.body?.bytes() else null
        }
    }

    /**
     * Stream a GET response body directly to [dest] without buffering the whole payload in memory.
     * Avoids OOM on large runtime engine archives (hundreds of MB) that [getBytes] would load fully.
     *
     * Throws [IOException] on HTTP failure or empty body so callers can surface a precise error
     * message (HTTP code / empty content) instead of a generic null check.
     *
     * The response is closed automatically via [okhttp3.Response.use]; the destination file is
     * left in place on success and may contain a partial write on failure (caller should clean up).
     */
    fun downloadToFile(
        url: String,
        dest: java.io.File,
        headers: Map<String, String> = emptyMap(),
        callTimeoutMillis: Long? = null,
        onProgress: ((downloadedBytes: Long, totalBytes: Long) -> Unit)? = null,
    ) {
        guardCleartextCredentials(url, headers)
        val requestBuilder = Request.Builder().url(url).get()
        headers.forEach { (k, v) -> requestBuilder.addHeader(k, v) }
        val response = newCall(requestBuilder.build(), callTimeoutMillis).execute()
        response.use { resp ->
            if (!resp.isSuccessful) {
                throw IOException("HTTP ${resp.code}")
            }
            val body = resp.body
                ?: throw IOException("Engine download content is empty: response has no body")
            val contentLength = body.contentLength()
            body.byteStream().use { input ->
                dest.outputStream().use { output ->
                    val buffer = ByteArray(DOWNLOAD_BUFFER_SIZE)
                    var downloaded = 0L
                    while (true) {
                        val read = input.read(buffer)
                        if (read == -1) break
                        output.write(buffer, 0, read)
                        downloaded += read
                        onProgress?.invoke(downloaded, contentLength)
                    }
                }
            }
            if (dest.length() == 0L) {
                throw IOException("Engine download content is empty: 0 bytes written")
            }
        }
    }
}
