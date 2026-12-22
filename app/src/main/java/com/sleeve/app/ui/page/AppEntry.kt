package com.sleeve.app.ui.page

import com.sleeve.app.download.engine.browserSheetType
import android.os.SystemClock
import android.webkit.CookieManager
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import androidx.navigation.navigation
import com.sleeve.app.BuildConfig
import com.sleeve.app.ui.common.HapticFeedback.slightHapticFeedback
import com.sleeve.app.ui.common.LocalWindowWidthState
import com.sleeve.app.ui.common.Route
import com.sleeve.app.ui.common.animatedComposable
import com.sleeve.app.ui.common.animatedComposableVariant
import com.sleeve.app.ui.common.arg
import com.sleeve.app.ui.common.id
import com.sleeve.app.ui.common.slideInVerticallyComposable
import com.sleeve.app.ui.page.browser.SniffBrowserPage
import com.sleeve.app.ui.page.command.TaskListPage
import com.sleeve.app.ui.page.command.TaskLogPage
import com.sleeve.app.ui.page.downloadv2.DownloadPageV2
import com.sleeve.app.ui.page.downloadv2.configure.DownloadDialogViewModel
import com.sleeve.app.ui.page.settings.SettingsPage
import com.sleeve.app.ui.page.settings.about.AboutPage
import com.sleeve.app.ui.page.settings.about.CreditsPage
import com.sleeve.app.ui.page.settings.about.UpdatePage
import com.sleeve.app.ui.page.settings.appearance.AppearancePreferences
import com.sleeve.app.ui.page.settings.appearance.DarkThemePreferences
import com.sleeve.app.ui.page.settings.appearance.LanguagePage
import com.sleeve.app.ui.page.settings.command.TemplateEditPage
import com.sleeve.app.ui.page.settings.command.TemplateListPage
import com.sleeve.app.ui.page.settings.directory.DownloadDirectoryPreferences
import com.sleeve.app.ui.page.settings.format.DownloadFormatPreferences
import com.sleeve.app.ui.page.settings.format.SubtitlePreference
import com.sleeve.app.ui.page.settings.general.GeneralDownloadPreferences
import com.sleeve.app.ui.page.settings.network.CookieProfilePage
import com.sleeve.app.ui.page.settings.network.CookiesViewModel
import com.sleeve.app.ui.page.settings.network.NetworkPreferences
import com.sleeve.app.ui.page.settings.network.WebViewPage
import com.sleeve.app.ui.page.settings.troubleshooting.TroubleShootingPage
import com.sleeve.app.ui.page.videolist.VideoListPage
import com.sleeve.app.util.AppUpdateManager
import com.sleeve.app.util.PreferenceUtil
import kotlinx.coroutines.launch
import org.koin.androidx.compose.koinViewModel

private const val TAG = "HomeEntry"

private val TopDestinations =
    listOf(Route.HOME, Route.TASK_LIST, Route.SETTINGS_PAGE, Route.DOWNLOADS)

@Composable
fun AppEntry(dialogViewModel: DownloadDialogViewModel) {

    val navController = rememberNavController()
    val context = LocalContext.current
    val view = LocalView.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val windowWidth = LocalWindowWidthState.current
    val sheetState by dialogViewModel.sheetStateFlow.collectAsStateWithLifecycle()
    val routeRequest by dialogViewModel.routeRequestFlow.collectAsStateWithLifecycle()
    val cookiesViewModel: CookiesViewModel = koinViewModel()

    val drawerState = rememberDrawerState(initialValue = DrawerValue.Closed)
    val scope = rememberCoroutineScope()

    val onNavigateBack: () -> Unit = {
        with(navController) {
            if (currentBackStackEntry?.lifecycle?.currentState == Lifecycle.State.RESUMED) {
                popBackStack()
            }
        }
    }

    if (sheetState is DownloadDialogViewModel.SheetState.Configure) {
        if (navController.currentDestination?.route != Route.HOME) {
            navController.popBackStack(route = Route.HOME, inclusive = false, saveState = true)
        }
    }

    LaunchedEffect(routeRequest) {
        val route = routeRequest ?: return@LaunchedEffect
        dialogViewModel.consumeRouteRequest()
        navController.navigate(route) {
            launchSingleTop = true
            popUpTo(route = Route.HOME)
        }
    }

    val currentRoute = navController.currentBackStackEntryAsState().value?.destination?.route
    var currentTopDestination by rememberSaveable { mutableStateOf(currentRoute) }

    // Drawer items navigate only after the drawer close animation, so a
    // double tap delivers two completions. Both used to run navigate(), and
    // because popUpTo(HOME) makes HOME the top before each push, the second
    // call pushed a second copy of the destination (Back then looked dead).
    var lastNavigationAt by remember { mutableStateOf(0L) }

    LaunchedEffect(currentRoute) {
        if (currentRoute in TopDestinations) {
            currentTopDestination = currentRoute
        }
    }

    Box(modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        NavigationDrawer(
            windowWidth = windowWidth,
            drawerState = drawerState,
            currentRoute = currentRoute,
            currentTopDestination = currentTopDestination,
            gesturesEnabled = currentRoute == Route.HOME,
            onDismissRequest = { drawerState.close() },
            onNavigateToRoute = { route ->
                val now = SystemClock.elapsedRealtime()
                if (currentRoute != route && now - lastNavigationAt > 400) {
                    lastNavigationAt = now
                    navController.navigate(route) {
                        launchSingleTop = true
                        popUpTo(route = Route.HOME)
                    }
                }
            },
        ) {
            NavHost(
                modifier = Modifier.align(Alignment.Center),
                navController = navController,
                startDestination = Route.HOME,
            ) {
                animatedComposable(Route.HOME) {
                    DownloadPageV2(
                        dialogViewModel = dialogViewModel,
                        onMenuOpen = {
                            view.slightHapticFeedback()
                            scope.launch { drawerState.open() }
                        },
                        onOpenBrowser = {
                            navController.navigate(Route.SNIFF_BROWSER) { launchSingleTop = true }
                        },
                        onOpenLibrary = {
                            navController.navigate(Route.DOWNLOADS) { launchSingleTop = true }
                        },
                        onOpenCookies = {
                            navController.navigate(Route.COOKIE_PROFILE) { launchSingleTop = true }
                        },
                    )
                }
                animatedComposable(Route.SNIFF_BROWSER) {
                    SniffBrowserPage(
                        onNavigateBack = onNavigateBack,
                        onConfigureDownload = { url ->
                            dialogViewModel.postAction(
                                DownloadDialogViewModel.Action.ShowSheet(
                                    urlList = listOf(url),
                                    preferredType = browserSheetType(url),
                                )
                            )
                            onNavigateBack()
                        },
                    )
                }
                animatedComposable(Route.DOWNLOADS) { VideoListPage { onNavigateBack() } }
                animatedComposableVariant(Route.TASK_LIST) {
                    TaskListPage(
                        onNavigateBack = onNavigateBack,
                        onNavigateToDetail = { navController.navigate(Route.TASK_LOG id it) },
                    )
                }
                slideInVerticallyComposable(
                    Route.TASK_LOG arg Route.TASK_HASHCODE,
                    arguments = listOf(navArgument(Route.TASK_HASHCODE) { type = NavType.IntType }),
                ) {
                    TaskLogPage(
                        onNavigateBack = onNavigateBack,
                        taskHashCode = it.arguments?.getInt(Route.TASK_HASHCODE) ?: -1,
                    )
                }

                settingsGraph(
                    onNavigateBack = onNavigateBack,
                    onNavigateTo = { route ->
                        navController.navigate(route = route) { launchSingleTop = true }
                    },
                    cookiesViewModel = cookiesViewModel,
                )
            }

            YtdlpUpdater()

            // Re-checks whenever the app comes back to the foreground, so a
            // release published while it was open still raises the banner.
            if (BuildConfig.ENABLE_IN_APP_UPDATER) {
                LaunchedEffect(lifecycleOwner) {
                    lifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                        if (BuildConfig.ENABLE_IN_APP_UPDATER && PreferenceUtil.isAutoUpdateEnabled()) {
                            AppUpdateManager.checkIfStale(context)
                        }
                    }
                }
            }
        }
    }
}

fun NavGraphBuilder.settingsGraph(
    onNavigateBack: () -> Unit,
    onNavigateTo: (route: String) -> Unit,
    cookiesViewModel: CookiesViewModel,
) {
    navigation(startDestination = Route.SETTINGS_PAGE, route = Route.SETTINGS) {
        animatedComposable(Route.DOWNLOAD_DIRECTORY) {
            DownloadDirectoryPreferences(onNavigateBack)
        }
        animatedComposable(Route.SETTINGS_PAGE) {
            SettingsPage(onNavigateBack = onNavigateBack, onNavigateTo = onNavigateTo)
        }
        animatedComposable(Route.GENERAL_DOWNLOAD_PREFERENCES) {
            GeneralDownloadPreferences(onNavigateBack = { onNavigateBack() }) {
                onNavigateTo(Route.TEMPLATE)
            }
        }
        animatedComposable(Route.DOWNLOAD_FORMAT) {
            DownloadFormatPreferences(onNavigateBack = onNavigateBack) {
                onNavigateTo(Route.SUBTITLE_PREFERENCES)
            }
        }
        animatedComposable(Route.SUBTITLE_PREFERENCES) { SubtitlePreference { onNavigateBack() } }
        animatedComposable(Route.ABOUT) {
            AboutPage(
                onNavigateBack = onNavigateBack,
                onNavigateToCreditsPage = { onNavigateTo(Route.CREDITS) },
                onNavigateToUpdatePage = { onNavigateTo(Route.AUTO_UPDATE) },
            )
        }
        animatedComposable(Route.CREDITS) { CreditsPage(onNavigateBack) }
        animatedComposable(Route.AUTO_UPDATE) { UpdatePage(onNavigateBack) }
        animatedComposable(Route.APPEARANCE) {
            AppearancePreferences(onNavigateBack = onNavigateBack, onNavigateTo = onNavigateTo)
        }
        animatedComposable(Route.LANGUAGES) { LanguagePage { onNavigateBack() } }
        animatedComposable(Route.DOWNLOAD_DIRECTORY) {
            DownloadDirectoryPreferences { onNavigateBack() }
        }
        animatedComposable(Route.TEMPLATE) {
            TemplateListPage(onNavigateBack = onNavigateBack) {
                onNavigateTo(Route.TEMPLATE_EDIT id it)
            }
        }
        animatedComposable(
            Route.TEMPLATE_EDIT arg Route.TEMPLATE_ID,
            arguments = listOf(navArgument(Route.TEMPLATE_ID) { type = NavType.IntType }),
        ) {
            TemplateEditPage(onNavigateBack, it.arguments?.getInt(Route.TEMPLATE_ID) ?: -1)
        }
        animatedComposable(Route.DARK_THEME) { DarkThemePreferences { onNavigateBack() } }
        animatedComposable(Route.NETWORK_PREFERENCES) {
            NetworkPreferences(
                navigateToCookieProfilePage = { onNavigateTo(Route.COOKIE_PROFILE) }
            ) {
                onNavigateBack()
            }
        }
        animatedComposable(Route.COOKIE_PROFILE) {
            CookieProfilePage(
                cookiesViewModel = cookiesViewModel,
                navigateToCookieGeneratorPage = { onNavigateTo(Route.COOKIE_GENERATOR_WEBVIEW) },
            ) {
                onNavigateBack()
            }
        }
        animatedComposable(Route.COOKIE_GENERATOR_WEBVIEW) {
            WebViewPage(cookiesViewModel = cookiesViewModel) {
                onNavigateBack()
                CookieManager.getInstance().flush()
            }
        }
        animatedComposable(Route.TROUBLESHOOTING) {
            TroubleShootingPage(onNavigateTo = onNavigateTo, onBack = onNavigateBack)
        }
    }
}
