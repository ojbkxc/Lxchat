package com.lxseek.chat.ui.chat.bottombar

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.lxseek.chat.R
import com.lxseek.chat.model.ModelId
import com.lxseek.chat.model.apiModelName
import com.lxseek.chat.util.Constants
import java.util.Locale

internal enum class ImageInputHint {
    LOCAL_PROJECTOR, LOCAL_NO_PROJECTOR, LIKELY, UNKNOWN,
}

private val knownVisionChatModels = listOf(
    Regex("""gpt-(?:4o|4\.1|5)(?:[.-].*)?"""),
    Regex("""claude-(?:3(?:[-.].*)?|(?:sonnet|opus|haiku)-4(?:[-.].*)?)"""),
    Regex("""gemini-(?:1\.5|2\.0|2\.5|3(?:\.\d+)?)-(?:flash|pro)(?:[-.].*)?"""),
    Regex("""qwen(?:2(?:\.5)?|3(?:\.5)?)-vl(?:[-:].*)?"""),
    Regex("""(?:llava|moondream|llama3\.2-vision|minicpm-v)(?:[-:].*)?"""),
)

private val nonChatVariants = Regex("""(?:^|[-_.])(?:image|imagen|tts|audio|realtime|codex|embedding|embed|transcribe|search|robotics|moderation)(?:[-_.]|$)""")

/** A model-list API does not attest image support; remote names are suggestions, not gates. */
internal fun imageInputHint(modelId: String, localProjectors: Map<String, Boolean>): ImageInputHint {
    val parsed = ModelId.parse(modelId)
    if (parsed.providerName == Constants.PROVIDER_LOCAL) {
        return when (localProjectors[modelId]) {
            true -> ImageInputHint.LOCAL_PROJECTOR
            false -> ImageInputHint.LOCAL_NO_PROJECTOR
            null -> ImageInputHint.UNKNOWN
        }
    }
    val name = parsed.apiModelName.substringAfterLast('/').lowercase(Locale.ROOT)
    return if (nonChatVariants.containsMatchIn(name) || knownVisionChatModels.none { it.matches(name) }) {
        ImageInputHint.UNKNOWN
    } else ImageInputHint.LIKELY
}

internal fun ImageInputHint.isSuggested(): Boolean =
    this == ImageInputHint.LOCAL_PROJECTOR || this == ImageInputHint.LIKELY

internal fun sortComposerModels(
    models: Set<String>,
    preferImages: Boolean,
    localProjectors: Map<String, Boolean>,
): List<String> {
    val ordered = models.sortedWith(
        compareBy(
            { id -> ModelId.parse(id).providerName.lowercase(Locale.ROOT) },
            { id -> ModelId.parse(id).apiModelName.lowercase(Locale.ROOT) },
        ),
    )
    if (!preferImages) return ordered
    val (suggested, other) = ordered.partition { imageInputHint(it, localProjectors).isSuggested() }
    return suggested + other
}

@Composable
internal fun ComposerImageModelNotice(
    selectedHint: ImageInputHint,
    transcriptionConfigured: Boolean,
    hasEnabledModels: Boolean,
    onChooseModel: () -> Unit,
) {
    val message = when {
        !hasEnabledModels -> R.string.composer_vision_enable_model
        transcriptionConfigured -> R.string.composer_vision_transcription_configured
        else -> when (selectedHint) {
            ImageInputHint.LOCAL_PROJECTOR -> R.string.composer_vision_local_configured
            ImageInputHint.LOCAL_NO_PROJECTOR -> R.string.composer_vision_missing_projector
            ImageInputHint.LIKELY -> R.string.composer_vision_likely
            ImageInputHint.UNKNOWN -> R.string.composer_vision_unknown
        }
    }
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(
            text = stringResource(message),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (hasEnabledModels && !transcriptionConfigured && !selectedHint.isSuggested()) {
            TextButton(onClick = onChooseModel) {
                Text(stringResource(R.string.composer_vision_choose_model))
            }
        }
    }
}
