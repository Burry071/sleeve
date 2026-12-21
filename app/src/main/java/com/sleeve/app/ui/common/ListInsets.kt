package com.sleeve.app.ui.common

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Scaffold padding for a scrolling list whose last row must sit clear of the gesture bar: never
 * less than the navigation-bar inset, plus [extra] so the tail row is not flush against it.
 */
@Composable
fun PaddingValues.clearingNavigationBar(extra: Dp = 24.dp): PaddingValues {
    val direction = LocalLayoutDirection.current
    val navigationBar = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    return PaddingValues(
        start = calculateStartPadding(direction),
        top = calculateTopPadding(),
        end = calculateEndPadding(direction),
        bottom = maxOf(calculateBottomPadding(), navigationBar) + extra,
    )
}
