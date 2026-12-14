package com.sleeve.app.ui.page.settings.interaction

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import com.sleeve.app.R
import com.sleeve.app.ui.component.PreferenceItem
import com.sleeve.app.util.DOWNLOAD_TYPE_INITIALIZATION
import com.sleeve.app.util.PreferenceUtil.getInt
import com.sleeve.app.util.PreferenceUtil.updateInt
import com.sleeve.app.util.USE_PREVIOUS_SELECTION

/** "Download type" row for the Downloads settings page, with its dialog. */
@Composable
fun DownloadTypePreference() {
    var showDialog by remember { mutableStateOf(false) }
    val initialType by remember(showDialog) { mutableIntStateOf(DOWNLOAD_TYPE_INITIALIZATION.getInt()) }

    PreferenceItem(
        title = stringResource(id = R.string.download_type),
        description =
            when (initialType) {
                USE_PREVIOUS_SELECTION -> stringResource(id = R.string.use_previous_selection)
                else -> stringResource(id = R.string.none)
            },
    ) {
        showDialog = true
    }

    if (showDialog) {
        DownloadTypeCustomizationDialog(
            onDismissRequest = { showDialog = false },
            selectedItem = initialType,
        ) {
            DOWNLOAD_TYPE_INITIALIZATION.updateInt(it)
            showDialog = false
        }
    }
}
