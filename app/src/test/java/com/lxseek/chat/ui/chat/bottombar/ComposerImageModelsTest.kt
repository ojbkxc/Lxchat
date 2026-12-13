package com.lxseek.chat.ui.chat.bottombar

import org.junit.Assert.assertEquals
import org.junit.Test

class ComposerImageModelsTest {
    @Test
    fun localModelUsesConfiguredProjectorRatherThanTheModelName() {
        val projectors = mapOf("Local:custom" to true, "Local:llava" to false)
        assertEquals(ImageInputHint.LOCAL_PROJECTOR, imageInputHint("Local:custom", projectors))
        assertEquals(ImageInputHint.LOCAL_NO_PROJECTOR, imageInputHint("Local:llava", projectors))
        assertEquals(ImageInputHint.UNKNOWN, imageInputHint("Local:qwen2.5-vl", projectors))
    }

    @Test
    fun recognizesExpectedChatFamiliesButNotGenerationOrAudioModels() {
        listOf(
            "OpenAI:gpt-4o-mini",
            "Google:models/gemini-2.5-flash",
            "Open Router:anthropic/claude-sonnet-4.5",
            "Custom:Qwen/Qwen2.5-VL-72B-Instruct",
        ).forEach { model -> assertEquals(model, ImageInputHint.LIKELY, imageInputHint(model, emptyMap())) }

        listOf(
            "OpenAI:gpt-image-1",
            "OpenAI:gpt-4o-mini-tts",
            "OpenAI:gpt-4o-search-preview",
            "OpenAI:gpt-4o-transcribe",
            "Google:gemini-2.5-flash-image",
            "DeepSeek:deepseek-chat",
            "Custom:unknown-alias",
        ).forEach { model -> assertEquals(model, ImageInputHint.UNKNOWN, imageInputHint(model, emptyMap())) }
    }

    @Test
    fun ranksImageSuggestionsOnlyForImageDraftsWithoutRemovingUnconfirmedModels() {
        val plain = "Custom:tenant-alias"
        val native = "Local:private-model"
        val remote = "OpenAI:gpt-4o-mini"
        val enabled = setOf(remote, plain, native)
        val projectors = mapOf(native to true)
        assertEquals(listOf(native, remote, plain), sortComposerModels(enabled, true, projectors))
        assertEquals(listOf(plain, native, remote), sortComposerModels(enabled, false, projectors))
    }
}
