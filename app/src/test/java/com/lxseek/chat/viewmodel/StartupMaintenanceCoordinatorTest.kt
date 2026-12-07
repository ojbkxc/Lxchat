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
import kotlinx.coroutines.flow.first
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class StartupMaintenanceCoordinatorTest {
    @Test
    fun updateCheckAtExactDailyBoundaryIsNotDue() = runTest {
        val fixture = Fixture(this, now = DAY_MS + 1L)
        coEvery { fixture.settings.sm.autoUpdateCheck.first() } returns true
        coEvery { fixture.settings.sm.lastUpdateCheckTime.first() } returns 1L

        fixture.coordinator.start()
        runCurrent()

        coVerify(exactly = 0) { fixture.settings.sm.saveLastUpdateCheckTime(any()) }
        assertTrue(fixture.checkedVersions.isEmpty())
    }

    @Test
    fun dueUpdatePersistsTimestampBeforeNetworkAndPublishesResult() = runTest {
        val fixture = Fixture(this, now = DAY_MS + 2L)
        val update = UpdateInfo("3.0", "https://example.invalid", "notes")
        coEvery { fixture.settings.sm.autoUpdateCheck.first() } returns true
        coEvery { fixture.settings.sm.lastUpdateCheckTime.first() } returns 1L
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
        coEvery { fixture.settings.sm.autoUpdateCheck.first() } returns false
        coEvery { fixture.settings.sm.lastUpdateCheckTime.first() } returns 1L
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
        coEvery { fixture.settings.sm.autoUpdateCheck.first() } returns false
        coEvery { fixture.settings.sm.lastUpdateCheckTime.first() } returns 1L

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
        coEvery { fixture.settings.sm.embeddingModels.first() } returns listOf(active)
        coEvery { fixture.settings.sm.activeEmbeddingModelId.first() } returns active.id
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
        coEvery { fixture.settings.sm.embeddingModels.first() } returns listOf(active)
        coEvery { fixture.settings.sm.activeEmbeddingModelId.first() } returns active.id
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
            // SettingsManager 的 Flow 属性必须显式 stub：relaxed mock 对 Flow 返回
            // 空流，.first() 会抛 NoSuchElementException。
            every { sm.autoUpdateCheck } returns MutableStateFlow(false)
            // §12.11：即使 autoUpdateCheck=false 也会读取节流时间（强制更新检查），
            // 默认按"刚检查过"处理，避免其余用例触发网络检查。
            every { sm.lastUpdateCheckTime } returns MutableStateFlow(0L)
            every { sm.embeddingModels } returns MutableStateFlow(emptyList())
            every { sm.activeEmbeddingModelId } returns MutableStateFlow("")
            every { settings.sm } returns sm
            coEvery { conversations.deleteOrphanedEmbeddings() } returns Unit
        }
    }

    private companion object {
        const val DAY_MS = 24 * 60 * 60 * 1000L
    }
}
