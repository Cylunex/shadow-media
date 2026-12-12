package com.shadow.media

import com.shadow.media.model.UnifiedMediaPage
import com.shadow.media.provider.ProviderSearchFailure

internal fun MainUiState.resetSearch(query: String, searching: Boolean = false) = copy(
    discoverQuery = query,
    discoverResults = emptyList(),
    providerSearchFailures = emptyList(),
    providerSearchNext = emptyMap(),
    visitedSearchPages = emptyMap(),
    loadingSearchPages = emptySet(),
    isSearchingProviders = searching,
    errorMessage = null,
)

internal fun MainUiState.withSearchPage(
    providerId: String,
    name: String,
    token: String?,
    page: UnifiedMediaPage,
): MainUiState {
    val visited = visitedSearchPages[providerId].orEmpty()
    val previousPage = token != visited.lastOrNull() && (token == null || token in visited)
    val consumed = if (token == null || token in visited) visited else visited + token
    val next = page.nextPageToken?.takeIf { it.isNotBlank() && it !in consumed }
    val failures = providerSearchFailures.filterNot { it.providerId == providerId && it.pageToken == token }
    val failure = page.failedSources.takeIf { it.isNotEmpty() }?.let {
        ProviderSearchFailure(providerId, name, it.joinToString("、", prefix = "未响应站点："), token)
    }
    val keys = discoverResults.mapTo(hashSetOf()) { it.key }
    return copy(
        discoverResults = discoverResults + page.items.filter { keys.add(it.key) },
        providerSearchFailures = if (failure == null) failures else failures + failure,
        visitedSearchPages = visitedSearchPages + (providerId to consumed),
        // An earlier partial page can be retried after loading more. Never rewind the forward cursor.
        providerSearchNext = when {
            previousPage -> providerSearchNext
            next != null -> providerSearchNext + (providerId to next)
            else -> providerSearchNext - providerId
        },
    )
}
