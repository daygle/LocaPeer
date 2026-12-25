package com.locapeer.support

import android.app.Activity
import androidx.lifecycle.ViewModel
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.StateFlow
import javax.inject.Inject

/** Keeps the billing connection open for as long as the Support screen is on the back stack. */
@HiltViewModel
class SupportViewModel @Inject constructor(private val tipJar: TipJar) : ViewModel() {
    val state: StateFlow<TipState> = tipJar.state

    init {
        load()
    }

    fun load() = tipJar.open()

    fun give(activity: Activity, tip: Tip) = tipJar.give(activity, tip)

    override fun onCleared() = tipJar.close()
}
