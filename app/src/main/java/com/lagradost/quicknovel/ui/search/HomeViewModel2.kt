package com.lagradost.quicknovel.ui.search

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lagradost.cloudstream4.state.ActionHandler
import com.lagradost.cloudstream4.state.DefaultEffectContainer
import com.lagradost.cloudstream4.state.DefaultStateContainer
import com.lagradost.cloudstream4.state.EffectContainer
import com.lagradost.cloudstream4.state.SingleActiveQuery
import com.lagradost.cloudstream4.state.StateContainer
import com.lagradost.quicknovel.APIRepository
import com.lagradost.quicknovel.MainAPI
import com.lagradost.quicknovel.ui.common.ImmutableSearchResponse
import com.lagradost.quicknovel.ui.common.SearchResponseAction
import com.lagradost.quicknovel.ui.mainpage.FilterQuery
import com.lagradost.quicknovel.ui.search.HomeEffect.NavigateToMainPage
import com.lagradost.quicknovel.util.Apis
import com.lagradost.quicknovel.util.cmap
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.ImmutableSet
import kotlinx.collections.immutable.PersistentList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentSetOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.collections.immutable.toPersistentList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull

@Immutable
data class HomeViewModelState(
    val allApis: ImmutableList<MainAPI> = Apis.apis.toImmutableList(),
    val mainPageApis: ImmutableList<MainAPI> = allApis.filter { api -> api.hasMainPage }
        .toImmutableList(),
    val shownMainPageApis: ImmutableList<MainAPI> = mainPageApis,
    val filterNames: ImmutableSet<String> = persistentSetOf(),
    val filterLanguages: ImmutableSet<String> = persistentSetOf(),
    val isConfigureShow: Boolean = false,
    val searchRows: PersistentList<SearchRow> = persistentListOf(),
    val isLoading: Boolean = false,
    val isQueryOpen: Boolean = false,
    val openRow: SearchRow? = null,
)

@Immutable
data class SearchRow(
    val name: String,
    val items: ImmutableList<ImmutableSearchResponse> = persistentListOf(),
    val error: Throwable? = null,
)

@Immutable
sealed class HomeAction {
    data class Search(val query: String) : HomeAction()
    object ConfigureApis : HomeAction()
    object DismissConfigureApis : HomeAction()
    data class Open(val item: MainAPI) : HomeAction()
    data class ConfigureApisNames(val names: ImmutableSet<String>) : HomeAction()
    data class ConfigureApisLanguages(val languages: ImmutableSet<String>) : HomeAction()
    object CloseQuery : HomeAction()
    data class ResultAction(val action: SearchResponseAction) : HomeAction()
    data class OpenRow(val row: SearchRow) : HomeAction()
    object CloseRow : HomeAction()
}
@Immutable
sealed class HomeEffect {
    data class NavigateToMainPage(val api: String, val filter: FilterQuery) : HomeEffect()
}

class HomeViewModel2 : ViewModel(),
    StateContainer<HomeViewModelState> by DefaultStateContainer(HomeViewModelState()),
    ActionHandler<HomeAction>,
    EffectContainer<HomeEffect> by DefaultEffectContainer() {

    /*companion object {
        // Todo do this with injection of perf instead?
        fun provideFactory(selection: PreferenceData<Set<String>>) = viewModelFactory {
            initializer {
                val selection = selection.get()
                val state = HomeViewModelState()
                HomeViewModel2(
                    state.copy(shownMainPageApis = state.shownMainPageApis.filter { api ->
                        selection.contains(
                            api.name
                        )
                    }.toPersistentList())
                )
            }
        }
    }*/

    fun filterApis(
        apis: ImmutableList<MainAPI>,
        names: ImmutableSet<String>,
        languages: ImmutableSet<String>
    ): ImmutableList<MainAPI> {
        if (names.isEmpty() || languages.isEmpty()) return persistentListOf()

        return apis.filter { api ->
            languages.contains(api.lang) && names.contains(
                api.name
            )
        }.toPersistentList()
    }

    override fun onAction(action: HomeAction) {
        when (action) {
            HomeAction.ConfigureApis -> {
                updateState {
                    copy(isConfigureShow = true)
                }
            }

            is HomeAction.Open -> {
                viewModelScope.launch {
                    postEffect {
                        NavigateToMainPage(action.item.name, FilterQuery())
                    }
                }
            }

            is HomeAction.Search -> {
                search(action.query)
            }

            HomeAction.DismissConfigureApis -> {
                updateState {
                    copy(isConfigureShow = false)
                }
            }

            is HomeAction.ConfigureApisNames -> {
                updateState {
                    copy(
                        filterNames = action.names,
                        shownMainPageApis = filterApis(
                            mainPageApis,
                            action.names,
                            filterLanguages
                        )
                    )
                }
            }

            is HomeAction.ConfigureApisLanguages -> {
                updateState {
                    copy(
                        filterLanguages = action.languages,
                        shownMainPageApis = filterApis(
                            mainPageApis,
                            filterNames,
                            action.languages
                        )
                    )
                }
            }

            HomeAction.CloseQuery -> {
                searchId++
                searchJob?.cancel()
                updateState { copy(isQueryOpen = false, isLoading = false) }
            }

            is HomeAction.ResultAction -> {
                resultAction(action.action)
            }

            HomeAction.CloseRow -> {
                updateState {
                    copy(openRow = null)
                }
            }

            is HomeAction.OpenRow -> {
                updateState {
                    copy(openRow = action.row)
                }
            }
        }
    }

    private fun resultAction(action: SearchResponseAction) {
        action.doAction()
    }
    private val providerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var searchJob: Job? = null
    @Volatile
    private var searchId = 0

    override fun onCleared() {
        providerScope.cancel()
        super.onCleared()
    }

    private fun search(query: String) {
        val id = ++searchId              // invalidates any older search
        searchJob?.cancel()              // cancel, but do NOT wait for it
        updateState { copy(isQueryOpen = true, isLoading = true, searchRows = persistentListOf()) }

        searchJob = viewModelScope.launch {
            val s = state.value
            val apis = filterApis(s.allApis, s.filterNames, s.filterLanguages)
            //Log.d(TAG, "search #$id START '$query' with ${apis.size} providers")
            coroutineScope {
                for (api in apis) {
                    launch { searchProvider(id, query, api) }
                }
            }
            if (id == searchId) {
                updateState { copy(isLoading = false) }
                //Log.d(TAG, "search #$id COMPLETE")
            }
        }
    }

    private suspend fun searchProvider(id: Int, query: String, api: MainAPI) {
        val t0 = System.currentTimeMillis()
        // Runs in its own scope so a provider that ignores cancellation can't block the search
        val deferred = providerScope.async { APIRepository(api).searchResult(query) }

        val finished = try {
            withTimeoutOrNull(12_000L.milliseconds) { deferred.await() }
        } catch (e: CancellationException) {
            deferred.cancel()            // abandon it, don't join
            throw e
        }
        val result = finished ?: run {
            deferred.cancel()
            //Log.w(TAG, "  [${api.name}] timed out, abandoning")
            Result.failure(Exception("Timed out after 12s"))
        }

        if (id != searchId) return       // stale search, drop its result

        result.onSuccess { value ->
            //Log.d(TAG, "  [${api.name}] success: ${value.size} items in ${System.currentTimeMillis() - t0}ms")
            val row = SearchRow(name = api.name, items = value.toImmutableList())
            updateState {
                if (value.isEmpty()) {
                    copy(searchRows = searchRows.adding(row))
                } else {
                    val hasResults = searchRows.count { it.items.isNotEmpty() }
                    copy(searchRows = searchRows.addingAt(hasResults, row))
                }
            }
        }.onFailure { error ->
            //Log.e(TAG, "  [${api.name}] FAILED: ${error::class.java.simpleName}: ${error.message}")
            val row = SearchRow(name = api.name, error = error)
            updateState { copy(searchRows = searchRows.adding(row)) }
        }
    }
}