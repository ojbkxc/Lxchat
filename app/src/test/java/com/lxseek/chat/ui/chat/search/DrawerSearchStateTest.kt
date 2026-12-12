package com.lxseek.chat.ui.chat.search

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DrawerSearchStateTest {
    @Test
    fun queryPublishesResultsOnlyAfterDebounceAndNeverLeavesOldHitsClickable() = runTest {
        val calls = mutableListOf<DrawerSearchRequest>()
        val state = DrawerSearchState { request ->
            calls += request
            listOf(request.query)
        }
        state.query = "first"
        val first = DrawerSearchRequest(state.query, "text")
        launch { state.runSearch(first) }
        advanceTimeBy(199)
        assertEquals(DrawerSearchPhase.Loading, state.snapshot(first).phase)
        assertEquals(emptyList<DrawerSearchRequest>(), calls)

        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf(first), calls)
        assertEquals(DrawerSearchSnapshot(DrawerSearchPhase.Ready, listOf("first")), state.snapshot(first))

        state.query = "second"
        val second = DrawerSearchRequest(state.query, "text")
        assertEquals(DrawerSearchSnapshot<String>(DrawerSearchPhase.Loading), state.snapshot(second))
        state.runSearch(second)
        assertEquals(DrawerSearchSnapshot(DrawerSearchPhase.Ready, listOf("second")), state.snapshot(second))
    }

    @Test
    fun sameQueryWithChangedMethodRejectsLateResultsFromTheFirstBackend() = runTest {
        val calls = mutableListOf<DrawerSearchRequest>()
        val literal = CompletableDeferred<List<String>>()
        val state = DrawerSearchState { request ->
            calls += request
            if (request.method == "text") literal.await() else listOf("semantic hit")
        }
        state.query = "same"
        val text = DrawerSearchRequest("same", "text")
        val semantic = DrawerSearchRequest("same", "rag")
        val old = launch { state.runSearch(text) }
        advanceTimeBy(201)
        assertEquals(listOf(text), calls)

        assertEquals(DrawerSearchPhase.Loading, state.snapshot(semantic).phase)
        state.runSearch(semantic)
        literal.complete(listOf("stale literal hit"))
        old.join()

        assertEquals(listOf(text, semantic), calls)
        assertEquals(DrawerSearchSnapshot(DrawerSearchPhase.Ready, listOf("semantic hit")), state.snapshot(semantic))
    }

    @Test
    fun clearingBeforeDebouncePreventsTheLookupEvenIfTheEffectWasNotCancelled() = runTest {
        var calls = 0
        val state = DrawerSearchState<String> {
            calls++
            emptyList()
        }
        state.query = "old"
        val old = launch { state.runSearch(DrawerSearchRequest("old", "text")) }
        advanceTimeBy(100)
        state.query = " "
        val cleared = DrawerSearchRequest(state.query, "text")
        old.join()

        assertEquals(0, calls)
        assertEquals(DrawerSearchSnapshot<String>(DrawerSearchPhase.Idle), state.snapshot(cleared))
    }

    @Test
    fun cancelledProviderCannotPublishEvenIfItReturnsAFallback() = runTest {
        val state = DrawerSearchState {
            try {
                awaitCancellation()
            } catch (_: CancellationException) {
                listOf("cancelled fallback")
            }
        }
        state.query = "term"
        val request = DrawerSearchRequest(state.query, "rag")
        val job = launch { state.runSearch(request) }
        advanceTimeBy(201)
        job.cancelAndJoin()

        assertEquals(DrawerSearchSnapshot<String>(DrawerSearchPhase.Loading), state.snapshot(request))
    }

    @Test
    fun failedLookupIsDistinctFromAValidEmptyResult() = runTest {
        val state = DrawerSearchState<String> { request ->
            if (request.query == "failing") error("source unavailable")
            emptyList()
        }
        state.query = "failing"
        val failing = DrawerSearchRequest(state.query, "text")
        state.runSearch(failing)
        assertEquals(DrawerSearchSnapshot<String>(DrawerSearchPhase.Failed), state.snapshot(failing))

        state.query = "empty"
        val empty = DrawerSearchRequest(state.query, "text")
        state.runSearch(empty)
        assertEquals(DrawerSearchSnapshot<String>(DrawerSearchPhase.Ready), state.snapshot(empty))
    }
}
