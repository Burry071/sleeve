package com.sleeve.app.ui.page.downloadv2

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.sleeve.app.R
import com.sleeve.app.ui.common.LocalFixedColorRoles
import com.sleeve.app.ui.component.SelectionGroupChip
import com.sleeve.app.ui.component.SelectionGroupDefaults

/** The downloads tab chips. Tapping the open tab calls [onReselect]. */
@Composable
internal fun DownloadTabRow(
    activeFilter: Filter,
    tabCounts: TabCounts,
    onSelect: (Filter) -> Unit,
    onReselect: () -> Unit,
) {
    // Each chip takes the width its label needs and the row scrolls when a narrow phone
    // cannot fit them all, so a label is never cut to "Downlo...".
    Row(
        modifier =
            Modifier.fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
                .selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        FILTER_DISPLAY_ORDER.forEach { filter ->
            SelectionGroupChip(
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                colors =
                    SelectionGroupDefaults.colors(
                        activeContainerColor =
                            LocalFixedColorRoles.current.tertiaryFixed,
                        activeContentColor =
                            LocalFixedColorRoles.current.onTertiaryFixed,
                    ),
                selected = activeFilter == filter,
                onClick = {
                    if (activeFilter == filter) onReselect() else onSelect(filter)
                },
            ) {
                Text(
                    text = formatFilterChipLabel(filter.label(), filter, tabCounts),
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
        // Pictures is an icon chip so five tabs still fit on a small phone.
        SelectionGroupChip(
            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
            colors =
                SelectionGroupDefaults.colors(
                    activeContainerColor = LocalFixedColorRoles.current.tertiaryFixed,
                    activeContentColor = LocalFixedColorRoles.current.onTertiaryFixed,
                ),
            selected = activeFilter == Filter.Pictures,
            onClick = { onSelect(Filter.Pictures) },
        ) {
            Icon(
                imageVector = Icons.Outlined.Image,
                contentDescription = stringResource(R.string.pictures),
                modifier = Modifier.size(18.dp),
            )
        }
    }
}
