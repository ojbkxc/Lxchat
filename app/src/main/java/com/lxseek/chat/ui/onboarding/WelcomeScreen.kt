package com.lxseek.chat.ui.onboarding

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.lxseek.chat.R
import com.lxseek.chat.data.LocalChatModelConfig
import com.lxseek.chat.model.ModelId
import com.lxseek.chat.model.apiModelName
import com.lxseek.chat.ui.components.CustomEndpointProtocolSelector
import com.lxseek.chat.ui.motion.MotionAwareCircularProgressIndicator
import com.lxseek.chat.util.Constants
import com.lxseek.chat.util.FileImport
import com.lxseek.chat.util.FileImportFormat
import com.lxseek.chat.util.FileValidator
import com.lxseek.chat.viewmodel.ChatViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private enum class SetupPath { CHOOSE, ONLINE, LOCAL }

private val onlineProviders = listOf(
    Constants.PROVIDER_GOOGLE, Constants.PROVIDER_OPENAI, Constants.PROVIDER_ANTHROPIC,
    Constants.PROVIDER_DEEPSEEK, Constants.PROVIDER_QWEN, Constants.PROVIDER_GROQ,
    Constants.PROVIDER_OLLAMA, Constants.PROVIDER_OPEN_ROUTER,
)

private const val CUSTOM = "Custom"

@Composable
fun WelcomeScreen(
    onComplete: () -> Unit,
    viewModel: ChatViewModel,
) {
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    val scope = rememberCoroutineScope()
    val settings = viewModel.settings
    val customProviders by settings.customProviders.collectAsState()
    val localModels by settings.localChatModels.collectAsState()
    val modelAliases by settings.modelAliases.collectAsState()
    val initialModel by settings.selectedModel.collectAsState()
    var ready by remember { mutableStateOf(false) }
    LaunchedEffect(settings) {
        settings.awaitInitialLoad()
        ready = true
    }

    var path by rememberSaveable { mutableStateOf(SetupPath.CHOOSE) }
    var provider by rememberSaveable { mutableStateOf<String?>(null) }
    // Keys stay in memory: back navigation preserves drafts without writing them to the Activity bundle.
    val drafts = remember { mutableStateMapOf<String, OnboardingProviderDraft>() }
    var showAddress by rememberSaveable { mutableStateOf(false) }
    var testedModels by remember { mutableStateOf(emptyList<String>()) }
    var chosenOnlineModel by remember { mutableStateOf<String?>(null) }
    var chosenLocalModel by rememberSaveable { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<Int?>(null) }

    val back: () -> Unit = {
        if (!busy) {
            focusManager.clearFocus()
            problem = null
            path = SetupPath.CHOOSE
        }
    }
    BackHandler(enabled = path != SetupPath.CHOOSE || busy, onBack = back)

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null && !busy) {
            busy = true
            problem = null
            scope.launch {
                try {
                    val imported = withContext(Dispatchers.IO) {
                        val file = FileImport.copyToPrivate(
                            context = context,
                            uri = uri,
                            prefix = "chat_model",
                            extension = "gguf",
                            formats = setOf(FileImportFormat.GGUF),
                        ) ?: return@withContext null
                        val alias = FileValidator.resolveFileName(context, uri)
                            ?.trim()?.takeIf { it.isNotEmpty() }?.let { name ->
                                if (name.substringAfterLast('.', "").equals("gguf", true)) {
                                    name.substringBeforeLast('.').ifBlank { file.nameWithoutExtension }
                                } else name
                            } ?: file.nameWithoutExtension
                        LocalChatModelConfig(
                            modelId = file.nameWithoutExtension, alias = alias, localFilePath = file.absolutePath,
                        )
                    }
                    if (imported == null) {
                        problem = R.string.onboarding_invalid_gguf_desc
                    } else {
                        viewModel.modelManager.addLocalChatModel(imported)
                        val saved = withTimeoutOrNull(5_000) {
                            settings.localChatModels.first { models -> models.any { it.id == imported.id } }
                        } != null
                        if (saved) chosenLocalModel = "${Constants.PROVIDER_LOCAL}:${imported.modelId}"
                        else problem = R.string.onboarding_setup_save_failed
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    problem = R.string.onboarding_setup_import_failed
                } finally {
                    busy = false
                }
            }
        }
    }

    val enterChat: (String) -> Unit = { model ->
        busy = true
        problem = null
        scope.launch {
            try {
                settings.sm.saveEnabledModels(settings.sm.enabledModels.first() + model)
                settings.sm.saveSelectedModel(model)
                onComplete()
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                problem = R.string.onboarding_setup_save_failed
            } finally {
                busy = false
            }
        }
    }

    val providerNames = (onlineProviders + customProviders.map { it.name } + CUSTOM).distinct()
    val activeProvider = provider
    val isCustom = activeProvider != null && activeProvider !in onlineProviders
    val needsAddress = isCustom || activeProvider == Constants.PROVIDER_OLLAMA
    fun storedDraft(name: String) = OnboardingProviderDraft(
        key = settings.resolveActiveKey(name).orEmpty(),
        url = settings.providerBaseUrls.value[name].orEmpty(),
        protocol = customProviders.firstOrNull { it.name == name }?.protocol
            ?: OnboardingProviderDraft().protocol,
    )
    val draft = activeProvider?.let { drafts[it] ?: if (ready) storedDraft(it) else null }
        ?: OnboardingProviderDraft()
    val updateDraft: (OnboardingProviderDraft) -> Unit = { next ->
        if (activeProvider != null) {
            drafts[activeProvider] = next
            testedModels = emptyList()
            chosenOnlineModel = null
            problem = null
        }
    }
    val localModelIds = localModels.map { "${Constants.PROVIDER_LOCAL}:${it.modelId}" }
    val selectedLocal = chosenLocalModel?.takeIf { it in localModelIds }
        ?: initialModel.takeIf { it in localModelIds } ?: localModelIds.firstOrNull()
    val displayAliases = modelAliases + localModels.associate { "${Constants.PROVIDER_LOCAL}:${it.modelId}" to it.alias }

    Surface(Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier.fillMaxSize().systemBarsPadding().imePadding()
                .verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Column(
                modifier = Modifier.widthIn(max = 480.dp).fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (path != SetupPath.CHOOSE) TextButton(onClick = back, enabled = !busy) {
                        Text(stringResource(R.string.back))
                    } else Text("LxChat", fontWeight = FontWeight.SemiBold)
                    TextButton(onClick = onComplete, enabled = !busy) {
                        Text(stringResource(R.string.onboarding_skip))
                    }
                }
                val title = when (path) {
                    SetupPath.CHOOSE -> R.string.onboarding_setup_title
                    SetupPath.ONLINE -> R.string.onboarding_setup_online
                    SetupPath.LOCAL -> R.string.onboarding_setup_local
                }
                val description = when (path) {
                    SetupPath.CHOOSE -> R.string.onboarding_setup_desc
                    SetupPath.ONLINE -> R.string.onboarding_setup_online_desc
                    SetupPath.LOCAL -> R.string.onboarding_setup_local_desc
                }
                Text(stringResource(title), style = MaterialTheme.typography.headlineMedium)
                Text(
                    stringResource(description), style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                when (path) {
                    SetupPath.CHOOSE -> {
                        Button(
                            onClick = { path = SetupPath.ONLINE },
                            modifier = Modifier.fillMaxWidth(),
                            enabled = ready,
                        ) { Text(stringResource(R.string.onboarding_setup_online)) }
                        OutlinedButton(
                            onClick = { path = SetupPath.LOCAL },
                            modifier = Modifier.fillMaxWidth(),
                            enabled = ready,
                        ) { Text(stringResource(R.string.onboarding_setup_local)) }
                    }
                    SetupPath.ONLINE -> {
                        SetupPicker(
                            label = stringResource(R.string.onboarding_setup_provider),
                            entries = providerNames,
                            current = activeProvider,
                            enabled = ready && !busy,
                            nameOf = { if (it == CUSTOM) context.getString(R.string.onboarding_custom_title) else it },
                        ) { choice ->
                            if (choice != activeProvider) {
                                if (choice !in drafts) drafts[choice] = storedDraft(choice)
                                provider = choice
                                showAddress = drafts[choice]?.url?.isNotBlank() == true
                                chosenOnlineModel = null
                                testedModels = emptyList()
                                problem = null
                            }
                        }
                        if (activeProvider != null) {
                            if (isCustom) CustomEndpointProtocolSelector(
                                selected = draft.protocol,
                                onSelected = { if (!busy) updateDraft(draft.copy(protocol = it)) },
                            )
                            if (!needsAddress && !showAddress) TextButton(
                                onClick = { showAddress = true },
                                enabled = !busy,
                            ) { Text(stringResource(R.string.onboarding_setup_show_address)) }
                            if (needsAddress || showAddress) OutlinedTextField(
                                value = draft.url,
                                onValueChange = { updateDraft(draft.copy(url = it)) },
                                label = { Text(stringResource(R.string.onboarding_server_url_title)) },
                                enabled = !busy, modifier = Modifier.fillMaxWidth(), singleLine = true,
                            )
                            if (activeProvider != Constants.PROVIDER_OLLAMA) OutlinedTextField(
                                value = draft.key,
                                onValueChange = { updateDraft(draft.copy(key = it)) },
                                label = {
                                    Text(stringResource(
                                        if (isCustom) R.string.onboarding_setup_optional_key else R.string.onboarding_api_key_title,
                                    ))
                                },
                                enabled = !busy, modifier = Modifier.fillMaxWidth(), singleLine = true,
                                visualTransformation = PasswordVisualTransformation(),
                            )
                            val connect: () -> Unit = {
                                focusManager.clearFocus()
                                problem = when {
                                    (needsAddress || draft.url.isNotBlank()) && !isOnboardingAddressValid(draft.url) ->
                                        R.string.onboarding_setup_invalid_address
                                    activeProvider != Constants.PROVIDER_OLLAMA && draft.key.isBlank() &&
                                        (!isCustom || settings.resolveActiveKey(activeProvider) != null) ->
                                        R.string.onboarding_setup_key_required
                                    else -> null
                                }
                                testedModels = emptyList()
                                chosenOnlineModel = null
                                if (problem == null) {
                                    busy = true
                                    scope.launch {
                                        try {
                                            val fetched = connectOnboardingProvider(viewModel, activeProvider, draft, isCustom)
                                            testedModels = fetched.distinct()
                                            chosenOnlineModel = initialModel.takeIf { it in fetched } ?: fetched.first()
                                        } catch (error: CancellationException) {
                                            throw error
                                        } catch (error: Exception) {
                                            problem = when (onboardingConnectionIssue(error)) {
                                                OnboardingConnectionIssue.AUTH -> R.string.onboarding_setup_bad_key
                                                OnboardingConnectionIssue.ADDRESS -> R.string.onboarding_setup_unreachable
                                                OnboardingConnectionIssue.EMPTY -> R.string.onboarding_setup_no_models
                                                OnboardingConnectionIssue.RESPONSE -> R.string.onboarding_setup_bad_response
                                                OnboardingConnectionIssue.FAILED -> R.string.onboarding_setup_connect_failed
                                            }
                                        } finally {
                                            busy = false
                                        }
                                    }
                                }
                            }
                            if (testedModels.isEmpty()) Button(connect, Modifier.fillMaxWidth(), enabled = ready && !busy) {
                                Text(stringResource(R.string.onboarding_setup_test))
                            }
                        }
                        if (testedModels.isNotEmpty()) {
                            Text(
                                stringResource(R.string.onboarding_setup_connected, testedModels.size),
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                            )
                            SetupPicker(
                                stringResource(R.string.onboarding_model_select_title), testedModels, chosenOnlineModel,
                                enabled = !busy, nameOf = { displayAliases[it] ?: ModelId.parse(it).apiModelName },
                                onSelect = { chosenOnlineModel = it },
                            )
                            Button(
                                onClick = { chosenOnlineModel?.let(enterChat) },
                                modifier = Modifier.fillMaxWidth(),
                                enabled = chosenOnlineModel != null && !busy,
                            ) { Text(stringResource(R.string.onboarding_setup_open_chat)) }
                        }
                    }
                    SetupPath.LOCAL -> {
                        OutlinedButton(
                            onClick = { picker.launch(arrayOf("*/*")) },
                            modifier = Modifier.fillMaxWidth(), enabled = !busy,
                        ) { Text(stringResource(if (busy && selectedLocal == null) R.string.onboarding_importing else R.string.onboarding_import_gguf)) }
                        if (localModelIds.isNotEmpty()) {
                            SetupPicker(
                                stringResource(R.string.onboarding_model_select_title), localModelIds, selectedLocal,
                                enabled = !busy, nameOf = { displayAliases[it] ?: ModelId.parse(it).apiModelName },
                                onSelect = { chosenLocalModel = it },
                            )
                            Button(
                                onClick = { selectedLocal?.let(enterChat) },
                                modifier = Modifier.fillMaxWidth(), enabled = !busy,
                            ) { Text(stringResource(R.string.onboarding_setup_open_chat)) }
                        }
                    }
                }
                if (busy) MotionAwareCircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                problem?.let {
                    Text(
                        stringResource(it),
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
            }
        }
    }
}

@Composable
private fun SetupPicker(
    label: String,
    entries: List<String>,
    current: String?,
    enabled: Boolean,
    nameOf: (String) -> String,
    onSelect: (String) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Box(Modifier.fillMaxWidth()) {
        OutlinedButton(onClick = { expanded = true }, modifier = Modifier.fillMaxWidth(), enabled = enabled) {
            Text(current?.let(nameOf)?.let { "$label · $it" } ?: label, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        DropdownMenu(expanded = expanded && enabled, onDismissRequest = { expanded = false }) {
            entries.forEach { entry ->
                DropdownMenuItem(
                    text = { Text(nameOf(entry), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    onClick = { expanded = false; onSelect(entry) },
                )
            }
        }
    }
}
