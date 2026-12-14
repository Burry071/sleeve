package com.sleeve.app.ui.page.downloadv2

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.sleeve.app.database.objects.DownloadedVideoInfo
import com.sleeve.app.util.DatabaseUtil
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn

/** Download history for the Done tab, read once and shared across redraws. */
class DownloadHistoryViewModel : ViewModel() {
    val history: StateFlow<List<DownloadedVideoInfo>> =
        DatabaseUtil.getDownloadHistoryFlow()
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
}
