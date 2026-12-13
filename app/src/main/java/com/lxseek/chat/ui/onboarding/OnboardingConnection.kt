package com.lxseek.chat.ui.onboarding

import com.lxseek.chat.api.BaseUrlResolver
import com.lxseek.chat.api.ModelFetchEmptyResultException
import com.lxseek.chat.api.ModelFetchHttpException
import com.lxseek.chat.api.ModelFetchInvalidResponseException
import com.lxseek.chat.data.CustomEndpointProtocol
import com.lxseek.chat.util.Constants
import com.lxseek.chat.viewmodel.ChatViewModel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.net.URI

internal data class OnboardingProviderDraft(
    val key: String = "",
    val url: String = "",
    val protocol: CustomEndpointProtocol = CustomEndpointProtocol.OPENAI,
)

internal enum class OnboardingConnectionIssue { AUTH, ADDRESS, EMPTY, RESPONSE, FAILED }

internal fun onboardingConnectionIssue(error: Exception): OnboardingConnectionIssue = when (error) {
    is ModelFetchHttpException -> when (error.statusCode) {
        401, 403 -> OnboardingConnectionIssue.AUTH
        404 -> OnboardingConnectionIssue.ADDRESS
        else -> OnboardingConnectionIssue.FAILED
    }
    is ModelFetchEmptyResultException -> OnboardingConnectionIssue.EMPTY
    is ModelFetchInvalidResponseException -> OnboardingConnectionIssue.RESPONSE
    is IOException -> OnboardingConnectionIssue.ADDRESS
    else -> OnboardingConnectionIssue.FAILED
}

internal fun isOnboardingAddressValid(address: String): Boolean =
    runCatching { URI(address.trim()) }.getOrNull()?.let {
        (it.scheme.equals("https", true) || it.scheme.equals("http", true)) &&
            !it.host.isNullOrBlank() && it.rawUserInfo == null && it.rawFragment == null &&
            it.rawQuery == null && (it.port == -1 || it.port in 1..65535)
    } == true

/**
 * Provider mutations are asynchronous. Wait for the same flows the registry reads
 * before fetching, rather than testing against the old key or guessing a delay.
 */
internal suspend fun connectOnboardingProvider(
    viewModel: ChatViewModel,
    provider: String,
    draft: OnboardingProviderDraft,
    isCustom: Boolean,
): List<String> {
    val settings = viewModel.settings
    settings.awaitInitialLoad()
    val url = draft.url.trim()
    val expectedUrl = if (isCustom && draft.protocol in setOf(
            CustomEndpointProtocol.OPENAI, CustomEndpointProtocol.ANTHROPIC,
        )
    ) BaseUrlResolver.withV1(url) else url
    val existingUrl = settings.providerBaseUrls.value[provider].orEmpty()
    val checkAddress = isCustom || url.isNotBlank() || existingUrl.isNotBlank()
    val current = settings.customProviders.value.firstOrNull { it.name == provider }
    if (isCustom && current == null) {
        viewModel.addCustomProvider(provider, url, draft.protocol)
    } else {
        if (isCustom && current?.protocol != draft.protocol) {
            viewModel.updateCustomProviderProtocol(provider, draft.protocol)
            check(withTimeoutOrNull(5_000) {
                settings.customProviders.first { providers ->
                    providers.any { it.name == provider && it.protocol == draft.protocol }
                }
            } != null)
        }
        if (checkAddress && existingUrl != expectedUrl) {
            settings.setProviderBaseUrl(provider, url)
        }
    }
    val key = draft.key.trim()
    if (provider != Constants.PROVIDER_OLLAMA && key.isNotBlank() && settings.resolveActiveKey(provider) != key) {
        val active = settings.apiKeys.value.firstOrNull { it.id == settings.activeApiKeyIds.value[provider] }
        if (active == null) settings.addApiKey(provider, key, provider)
        else settings.updateApiKey(active.id, active.name, key)
    }
    check(withTimeoutOrNull(5_000) {
        combine(settings.providerBaseUrls, settings.customProviders, settings.apiKeys, settings.activeApiKeyIds) {
                urls, customs, keys, activeIds ->
            val urlReady = !checkAddress || urls[provider].orEmpty() == expectedUrl
            val customReady = !isCustom || customs.any { it.name == provider && it.protocol == draft.protocol }
            val keyReady = provider == Constants.PROVIDER_OLLAMA || key.isBlank() ||
                keys.any { it.id == activeIds[provider] && it.key == key }
            urlReady && customReady && keyReady
        }.first { it }
    } == true)
    return viewModel.fetchModelsForProvider(provider).ifEmpty { throw ModelFetchEmptyResultException() }
}
