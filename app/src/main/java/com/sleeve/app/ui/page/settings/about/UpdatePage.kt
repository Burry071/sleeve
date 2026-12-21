package com.sleeve.app.ui.page.settings.about

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Update
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LargeTopAppBar
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberTopAppBarState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.sleeve.app.App
import com.sleeve.app.BuildConfig
import com.sleeve.app.R
import com.sleeve.app.ui.common.intState
import com.sleeve.app.ui.component.BackButton
import com.sleeve.app.ui.component.PreferenceInfo
import com.sleeve.app.ui.component.PreferenceSingleChoiceItem
import com.sleeve.app.ui.component.PreferenceSubtitle
import com.sleeve.app.ui.component.PreferenceSwitchWithContainer
import com.sleeve.app.ui.component.UpdateBanner
import com.sleeve.app.util.AUTO_UPDATE
import com.sleeve.app.util.AppUpdateManager
import com.sleeve.app.util.PRE_RELEASE
import com.sleeve.app.util.PreferenceUtil
import com.sleeve.app.util.PreferenceUtil.updateBoolean
import com.sleeve.app.util.PreferenceUtil.updateInt
import com.sleeve.app.util.STABLE
import com.sleeve.app.util.ToastUtil
import com.sleeve.app.util.UPDATE_CHANNEL
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun UpdatePage(onNavigateBack: () -> Unit) {
    val scrollBehavior =
        TopAppBarDefaults.exitUntilCollapsedScrollBehavior(
            rememberTopAppBarState(),
            canScroll = { true },
        )
    var autoUpdate by remember { mutableStateOf(PreferenceUtil.isAutoUpdateEnabled()) }
    var updateChannel by UPDATE_CHANNEL.intState
    val scope = rememberCoroutineScope()
    val context = LocalContext.current

    var showUnavailableDialog by remember {
        mutableStateOf(!BuildConfig.ENABLE_IN_APP_UPDATER || App.isFDroidBuild())
    }

    Scaffold(
        modifier = Modifier.fillMaxSize().nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            LargeTopAppBar(
                title = {
                    Text(modifier = Modifier, text = stringResource(id = R.string.auto_update))
                },
                navigationIcon = { BackButton { onNavigateBack() } },
                scrollBehavior = scrollBehavior,
            )
        },
        content = { paddings ->
            LazyColumn(modifier = Modifier.padding(paddings)) {
                if (BuildConfig.ENABLE_IN_APP_UPDATER) {
                    item {
                        UpdateBanner(
                            modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp),
                            showFailure = true,
                        )
                    }
                }
                item {
                    PreferenceSwitchWithContainer(
                        title = stringResource(id = R.string.enable_auto_update),
                        icon = null,
                        isChecked = BuildConfig.ENABLE_IN_APP_UPDATER && autoUpdate,
                    ) {
                        if (!BuildConfig.ENABLE_IN_APP_UPDATER) {
                            showUnavailableDialog = true
                            return@PreferenceSwitchWithContainer
                        }
                        autoUpdate = !autoUpdate
                        AUTO_UPDATE.updateBoolean(autoUpdate)
                    }
                }
                item {
                    PreferenceSubtitle(
                        modifier = Modifier.padding(horizontal = 4.dp),
                        text = stringResource(id = R.string.update_channel),
                    )
                }
                item {
                    PreferenceSingleChoiceItem(
                        text = stringResource(id = R.string.stable_channel),
                        selected = updateChannel == STABLE,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 12.dp),
                    ) {
                        updateChannel = STABLE
                        UPDATE_CHANNEL.updateInt(updateChannel)
                    }
                }

                item {
                    PreferenceSingleChoiceItem(
                        text = stringResource(id = R.string.pre_release_channel),
                        selected = updateChannel == PRE_RELEASE,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 12.dp),
                    ) {
                        updateChannel = PRE_RELEASE
                        UPDATE_CHANNEL.updateInt(updateChannel)
                    }
                }
                item {
                    var isLoading by remember { mutableStateOf(false) }
                    Row(
                        horizontalArrangement = Arrangement.End,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        ProgressIndicatorButton(
                            modifier =
                                Modifier.padding(horizontal = 24.dp)
                                    .padding(top = 6.dp)
                                    .padding(bottom = 12.dp),
                            text = stringResource(id = R.string.check_for_updates),
                            icon = Icons.Outlined.Update,
                            isLoading = isLoading,
                        ) {
                            if (!BuildConfig.ENABLE_IN_APP_UPDATER) {
                                showUnavailableDialog = true
                                return@ProgressIndicatorButton
                            }
                            if (!isLoading)
                                scope.launch {
                                    isLoading = true
                                    AppUpdateManager.check(context)
                                    isLoading = false
                                    when (val state = AppUpdateManager.state.value) {
                                        is AppUpdateManager.State.Available ->
                                            ToastUtil.makeToastSuspend(
                                                context.getString(
                                                    R.string.app_update_available,
                                                    state.version,
                                                )
                                            )
                                        AppUpdateManager.State.UpToDate ->
                                            ToastUtil.makeToastSuspend(
                                                context.getString(R.string.app_up_to_date)
                                            )
                                        // The banner shows the reason too, but a toast that
                                        // hides it leaves a rate limit looking like a bug.
                                        is AppUpdateManager.State.Failed ->
                                            ToastUtil.makeToastSuspend(
                                                context.getString(
                                                    R.string.app_update_banner_failed,
                                                    state.message,
                                                )
                                            )
                                        else -> {}
                                    }
                                }
                        }
                    }
                    androidx.compose.material3.HorizontalDivider()
                }
                item {
                    PreferenceInfo(
                        modifier = Modifier.padding(horizontal = 4.dp),
                        text = stringResource(id = R.string.update_channel_desc),
                    )
                }
            }
        },
    )
    if (showUnavailableDialog) {
        AutoUpdateUnavailableDialog {
            showUnavailableDialog = false
            onNavigateBack()
        }
    }
}

@Composable
fun ProgressIndicatorButton(
    modifier: Modifier = Modifier,
    isLoading: Boolean = false,
    text: String,
    icon: ImageVector,
    onClick: () -> Unit,
) {
    FilledTonalButton(
        modifier = modifier,
        onClick = onClick,
        contentPadding = ButtonDefaults.ButtonWithIconContentPadding,
    ) {
        if (isLoading)
            Box(modifier = Modifier.size(18.dp)) {
                CircularProgressIndicator(
                    modifier = Modifier.size(16.dp).align(Alignment.Center),
                    strokeWidth = 3.dp,
                )
            }
        else Icon(imageVector = icon, contentDescription = null, modifier = Modifier.size(18.dp))
        Text(text = text, modifier = Modifier.padding(start = 8.dp))
    }
}
