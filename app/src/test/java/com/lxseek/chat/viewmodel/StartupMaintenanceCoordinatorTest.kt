package com.lxseek.chat.viewmodel

import com.lxseek.chat.data.EmbeddingModelConfig
import com.lxseek.chat.data.EmbeddingModelType
import com.lxseek.chat.data.repository.ConversationRepository
import com.lxseek.chat.data.SettingsManager
import com.lxseek.chat.data.repository.SettingsRepository
import com.lxseek.chat.util.SnackbarEvent
import com.lxseek.chat.util.UpdateInfo
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.every
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class StartupMaintenanceCoordinatorTest {
    @Test
    fun updateCheckAtExactDailyBoundaryIsNotDue() = runTest {
        val fixture = Fixture(this, now = DAY_MS + 1L)
        fixture.autoUpdateCheck.value = true
        fixture.lastUpdateCheckTime.value = 1L

        fixture.coordinator.start()
        runCurrent()

        coVerify(exactly = 0) { fixture.settings.sm.saveLastUpdateCheckTime(any()) }
        assertTrue(fixture.checkedVersions.isEmpty())
    }

    @Test
    fun dueUpdatePersistsTimestampBeforeNetworkAndPublishesResult() = runTest {
        val fixture = Fixture(this, now = DAY_MS + 2L)
        val update = UpdateInfo("3.0", "https://example.invalid", "notes")
        fixture.autoUpdateCheck.value = true
        fixture.lastUpdateCheckTime.value = 1L
        coEvery { fixture.settings.sm.saveLastUpdateCheckTime(DAY_MS + 2L) } answers {
            fixture.events += "timestamp"
        }
        fixture.updateResult = update

        fixture.coordinator.start()
        runCurrent()

        assertEquals(listOf("timestamp", "check"), fixture.events.filter { it != "backup" })
        assertEquals(listOf("current"), fixture.checkedVersions)
        assertEquals(listOf(update), fixture.updates)
    }

    @Test
    fun forcedUpdateIsPublishedEvenWhenAutoCheckDisabled() = runTest {
        val fixture = Fixture(this, now = DAY_MS + 2L)
        val update = UpdateInfo(
            version = "3.0",
            url = "https://activate.lxseek.com/lxchat/download",
            body = "notes",
            minSupportedVersion = "3.0",
            isForced = true,
        )
        fixture.autoUpdateCheck.value = false
        fixture.lastUpdateCheckTime.value = 1L
        fixture.updateResult = update

        fixture.coordinator.start()
        runCurrent()

        // §12.11：强制更新必须弹出，即使关闭了"自动检查更新"。
        assertEquals(listOf(update), fixture.updates)
        assertEquals(listOf("current"), fixture.checkedVersions)
    }

    @Test
    fun optionalUpdateIsSuppressedWhenAutoCheckDisabled() = runTest {
        val fixture = Fixture(this, now = DAY_MS + 2L)
        fixture.updateResult = UpdateInfo("3.0", "https://example.invalid", "notes")
        fixture.autoUpdateCheck.value = false
        fixture.lastUpdateCheckTime.value = 1L

        fixture.coordinator.start()
        runCurrent()

        // 普通可选更新仍尊重"自动检查更新"开关（只检查、不弹窗）。
        assertEquals(listOf("current"), fixture.checkedVersions)
        assertTrue(fixture.updates.isEmpty())
    }

    @Test
    fun uncachedReminderKeepsCountsAndExactCacheAction() = runTest {
        val fixture = Fixture(this)
        val active = EmbeddingModelConfig(
            id = "embedding",
            name = "Embedding",
            type = EmbeddingModelType.REMOTE,
        )
        fixture.embeddingModels.value = listOf(active)
        fixture.activeEmbeddingModelId.value = active.id
        coEvery { fixture.conversations.getIndexableMessageCount() } returns 10
        coEvery { fixture.conversations.getEmbeddingCountByModel(active.id) } returns 3

        fixture.coordinator.start()
        runCurrent()
        fixture.snackbars.single().onAction?.invoke()

        assertEquals("7/10", fixture.snackbars.single().message)
        assertEquals(listOf(active.id), fixture.cacheRequests)
    }

    @Test
    fun activeCachingSuppressesReminder() = runTest {
        val fixture = Fixture(this, cachingIds = setOf("embedding"))
        val active = EmbeddingModelConfig(
            id = "embedding",
            name = "Embedding",
            type = EmbeddingModelType.LOCAL,
        )
        fixture.embeddingModels.value = listOf(active)
        fixture.activeEmbeddingModelId.value = active.id
        coEvery { fixture.conversations.getIndexableMessageCount() } returns 10
        coEvery { fixture.conversations.getEmbeddingCountByModel(active.id) } returns 0

        fixture.coordinator.start()
        runCurrent()

        assertTrue(fixture.snackbars.isEmpty())
    }

    @Test
    fun sweepFailureIsReportedWhileOtherMaintenanceStillRuns() = runTest {
        val error = IllegalStateException("sweep")
        val fixture = Fixture(this, sweepFailure = error)

        fixture.coordinator.start()
        assertEquals(listOf("backup"), fixture.events)
        runCurrent()

        assertSame(error, fixture.sweepFailures.single())
        coVerify(exactly = 1) { fixture.conversations.deleteOrphanedEmbeddings() }
    }

    private class Fixture(
        testScope: kotlinx.coroutines.test.TestScope,
        now: Long = 0L,
        cachingIds: Set<String> = emptySet(),
        private val sweepFailure: Exception? = null,
    ) {
        val settings = mockk<SettingsRepository>()
        val sm = mockk<SettingsManager>(relaxed = true)
        // SettingsManager 的 Flow 属性必须用真实 StateFlow stub：relaxed mock 对
        // Flow 返回空流，.first() 会抛 NoSuchElementException。
        val autoUpdateCheck = MutableStateFlow(false)
        val lastUpdateCheckTime = MutableStateFlow(0L)
        val embeddingModels = MutableStateFlow(emptyList<EmbeddingModelConfig>())
        val activeEmbeddingModelId = MutableStateFlow("")
        val conversations = mockk<ConversationRepository>()
        val events = mutableListOf<String>()
        val checkedVersions = mutableListOf<String>()
        val updates = mutableListOf<UpdateInfo>()
        val snackbars = mutableListOf<SnackbarEvent>()
        val cacheRequests = mutableListOf<String>()
        val sweepFailures = mutableListOf<Exception>()
        var updateResult: UpdateInfo? = null
        private val dispatcher = StandardTestDispatcher(testScope.testScheduler)
        val coordinator = StartupMaintenanceCoordinator(
            settings = settings,
            conversations = conversations,
            scope = testScope,
            currentVersion = { "current" },
            checkUpdate = { version ->
                events += "check"
                checkedVersions += version
                updateResult
            },
            onUpdateFound = updates::add,
            isCaching = { it in cachingIds },
            cacheMessages = cacheRequests::add,
            cacheReminder = { notCached, total, action ->
                SnackbarEvent("$notCached/$total", "cache", action)
            },
            emitSnackbar = snackbars::add,
            sweepAttachments = { sweepFailure?.let { throw it } },
            onAttachmentSweepFailure = sweepFailures::add,
            startAutoBackup = { events += "backup" },
            now = { now },
            ioDispatcher = dispatcher,
        )

        init {
            every { settings.sm } returns sm
            every { sm.autoUpdateCheck } returns autoUpdateCheck
            every { sm.lastUpdateCheckTime } returns lastUpdateCheckTime
            every { sm.embeddingModels } returns embeddingModels
            every { sm.activeEmbeddingModelId } returns activeEmbeddingModelId
            coEvery { conversations.deleteOrphanedEmbeddings() } returns Unit
        }
    }

    private companion object {
        const val DAY_MS = 24 * 60 * 60 * 1000L
    }
}
