package labs.sypher.app.ui.screens.discover

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import labs.sypher.app.domain.model.DiscoveryCategory
import labs.sypher.app.domain.model.ModelCatalogState
import labs.sypher.app.domain.repository.ModelCatalogRepository

data class DiscoverUiState(
    val query: String = "",
    val selectedCategory: DiscoveryCategory = DiscoveryCategory.ALL,
    val catalogState: ModelCatalogState = ModelCatalogState.Loading,
)

@OptIn(ExperimentalCoroutinesApi::class)
class DiscoverViewModel(
    private val modelCatalogRepository: ModelCatalogRepository,
) : ViewModel() {

    private val queryFlow = MutableStateFlow("")
    private val categoryFlow = MutableStateFlow(DiscoveryCategory.ALL)

    val uiState: StateFlow<DiscoverUiState> = combine(
        queryFlow,
        categoryFlow,
    ) { query, category ->
        query to category
    }.flatMapLatest { (query, category) ->
        modelCatalogRepository.observeCatalog(query, category).map { catalog ->
            DiscoverUiState(
                query = query,
                selectedCategory = category,
                catalogState = catalog,
            )
        }
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = DiscoverUiState(),
    )

    fun onQueryChange(newQuery: String) {
        queryFlow.value = newQuery
    }

    fun onCategorySelected(category: DiscoveryCategory) {
        categoryFlow.value = category
    }

    fun refresh() {
        viewModelScope.launch {
            modelCatalogRepository.refreshCatalog()
        }
    }
}
