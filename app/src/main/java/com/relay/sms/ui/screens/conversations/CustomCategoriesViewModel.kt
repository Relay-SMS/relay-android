/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.conversations

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.relay.sms.domain.categories.CustomCategory
import com.relay.sms.domain.repository.CustomCategoryRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Round 64 — the categories management screen's ViewModel: the
 * categories in the user's order, plus create / rename / move /
 * delete. The paid gate is checked on create only (hook point 1) —
 * the screen itself is gate-checked at its entry points (the tab
 * row's Manage pill and the Settings row), and rename / move /
 * delete create nothing.
 */
@HiltViewModel
class CustomCategoriesViewModel @Inject constructor(
    private val repo: CustomCategoryRepository,
) : ViewModel() {

    val categories: StateFlow<List<CustomCategory>> = repo.observeAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    fun create(name: String, colorArgb: Int?) = viewModelScope.launch {
        if (!repo.isCustomCategoriesAllowed()) return@launch
        repo.create(name, colorArgb)
    }

    fun rename(categoryId: Long, name: String, colorArgb: Int?) = viewModelScope.launch {
        repo.rename(categoryId, name, colorArgb)
    }

    /** Moves the category one step up (`direction = -1`) or down (`+1`) in the order. */
    fun move(categoryId: Long, direction: Int) = viewModelScope.launch {
        repo.move(categoryId, up = direction < 0)
    }

    /**
     * Deletes the category. Its conversations are NOT deleted — the
     * join rows cascade away and the conversations simply lose the
     * category (see [CustomCategoryRepository.delete]).
     */
    fun delete(categoryId: Long) = viewModelScope.launch {
        repo.delete(categoryId)
    }
}
