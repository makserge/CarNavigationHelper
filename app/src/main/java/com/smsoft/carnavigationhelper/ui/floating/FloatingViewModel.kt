package com.smsoft.carnavigationhelper.ui.floating

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.smsoft.carnavigationhelper.repository.UserPreferencesRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch

class FloatingViewModel(
    private val userPreferencesRepository: UserPreferencesRepository,
) : ViewModel() {

    val location: Flow<Pair<Int, Int>>
        get() = userPreferencesRepository.buttonPositionFlow

    private val _navigateToNext = MutableSharedFlow<Boolean>()
    val navigateToNext = _navigateToNext.asSharedFlow()

    fun updateLocation(x: Int, y: Int) = viewModelScope.launch {
        userPreferencesRepository.setButtonPosition(x, y)
    }

    suspend fun showApp(context: Context) {
        // The button is not hidden here: when the app is already in front (waiting for the internet) it would
        // stay hidden. When the app comes to the front, AppNavigation hides the button itself (ON_START).
        _navigateToNext.emit(true)
    }
}
