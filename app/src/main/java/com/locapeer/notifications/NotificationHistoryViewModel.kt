package com.locapeer.notifications

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.locapeer.data.dao.NotificationRecordDao
import com.locapeer.data.entity.NotificationRecordEntity
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class NotificationHistoryViewModel @Inject constructor(
    private val dao: NotificationRecordDao
) : ViewModel() {
    /** Newest first; null until read. */
    val records: StateFlow<List<NotificationRecordEntity>?> = dao.observeAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), null)

    fun delete(record: NotificationRecordEntity) {
        viewModelScope.launch { dao.delete(record.id) }
    }

    fun clear() {
        viewModelScope.launch { dao.deleteAll() }
    }
}
