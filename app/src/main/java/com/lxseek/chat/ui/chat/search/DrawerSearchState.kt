package com.lxseek.chat.ui.chat.search

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.lxseek.chat.data.local.MessageEntity
import com.lxseek.chat.util.Constants
import com.lxseek.chat.viewmodel.ChatViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

internal data class DrawerSearchRequest(val query: String, val method: String)

internal enum class DrawerSearchPhase { Idle, Loading, Ready, Failed }

internal data class DrawerSearchSnapshot<T>(
    val phase: DrawerSearchPhase,
    val results: List<T> = emptyList(),
) {
    val isActive: Boolean get() = phase != DrawerSearchPhase.Idle
}

/** Each lookup owns its query and method. Results from a replaced request must never be shown. */
internal class DrawerSearchState<T>(
    private val lookup: suspend (DrawerSearchRequest) -> List<T>,
) {
    private var input by mutableStateOf("")
    private var generation = 0L
    private var completed by mutableStateOf<Pair<DrawerSearchRequest, DrawerSearchSnapshot<T>>?>(null)

    var query: String
        get() = input
        set(value) {
            if (value == input) return
            input = value
            generation++
            completed = null
        }

    fun snapshot(request: DrawerSearchRequest): DrawerSearchSnapshot<T> = when {
        request.query.isBlank() -> DrawerSearchSnapshot(DrawerSearchPhase.Idle)
        else -> completed?.takeIf { it.first == request }?.second
            ?: DrawerSearchSnapshot(DrawerSearchPhase.Loading)
    }

    suspend fun runSearch(request: DrawerSearchRequest) {
        if (request.query != query) return
        val thisGeneration = ++generation
        completed = null
        if (request.query.isBlank()) return

        delay(200)
        if (thisGeneration != generation) return
        val result: DrawerSearchSnapshot<T> = try {
            DrawerSearchSnapshot(DrawerSearchPhase.Ready, lookup(request))
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Exception) {
            DrawerSearchSnapshot(DrawerSearchPhase.Failed)
        }
        currentCoroutineContext().ensureActive()
        if (thisGeneration == generation) completed = request to result
    }
}

internal typealias DrawerSearchHit = Pair<MessageEntity, Float>

@Composable
internal fun rememberDrawerSearchState(
    viewModel: ChatViewModel,
): Pair<DrawerSearchState<DrawerSearchHit>, DrawerSearchSnapshot<DrawerSearchHit>> {
    val state = remember(viewModel) {
        DrawerSearchState { request ->
            if (request.method == Constants.SEARCH_METHOD_RAG) {
                viewModel.semanticSearch(request.query)
            } else {
                viewModel.searchMessages(request.query).map { it to 0f }
            }
        }
    }
    val manualSearchMethod by viewModel.settings.manualSearchMethod.collectAsState()
    val request = DrawerSearchRequest(state.query, manualSearchMethod)
    LaunchedEffect(state, request) { state.runSearch(request) }
    return state to state.snapshot(request)
}
