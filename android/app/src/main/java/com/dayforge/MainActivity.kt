package com.dayforge

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.automirrored.filled.TrendingUp
import androidx.compose.material.icons.filled.AccountTree
import androidx.compose.material.icons.filled.Person
import androidx.compose.material3.windowsizeclass.calculateWindowSizeClass
import androidx.compose.material3.windowsizeclass.WindowSizeClass
import androidx.compose.material3.windowsizeclass.ExperimentalMaterial3WindowSizeClassApi
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBarDefaults
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.navigation.NavHostController
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.dayforge.R
import com.dayforge.ui.navigation.FirstReleaseNavigationGate
import com.dayforge.ui.navigation.OwnedLoginScreen
import com.dayforge.ui.navigation.verifiedNavigationSource
import com.dayforge.data.local.PreferencesManager
import com.dayforge.data.local.TokenManager
import com.dayforge.domain.service.DeviceThemeController
import com.dayforge.domain.service.AccountIconController
import com.dayforge.ui.components.LocalAccountIcons
import com.dayforge.data.appearance.DeviceThemeLoadState
import com.dayforge.ui.theme.ThemeLoadScreen
import com.dayforge.ui.theme.ThemeRecoveryScreen
import com.dayforge.ui.navigation.HabitNavGraph
import com.dayforge.ui.navigation.LoginNavigationStore
import com.dayforge.domain.service.ReplicaDisplayPermit
import com.dayforge.ui.navigation.Screen
import com.dayforge.ui.navigation.ReplicaPresentationGate
import com.dayforge.ui.navigation.ReplicaNavigationLifetime
import com.dayforge.ui.screens.recovery.ReplicaRecoveryRoot
import com.dayforge.ui.screens.recovery.SessionPreparationRoot
import com.dayforge.ui.screens.recovery.SessionPreparationViewModel
import com.dayforge.ui.screens.recovery.ReplicaRecoveryViewModel
import com.dayforge.domain.service.ReplicaPresentationController
import com.dayforge.ui.theme.DayForgeTheme
import com.dayforge.ui.theme.DayForgeWindow
import com.dayforge.ui.theme.DayForgeNavigationBar
import com.dayforge.ui.CalendarRefreshEffect
import com.dayforge.reminder.ReminderDetailRequest
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

@AndroidEntryPoint
class MainActivity : AppCompatActivity() {

    // Survives removal of the frozen business graph; never a business navigation store.
    private val recoveryModel: ReplicaRecoveryViewModel by viewModels()
    private val preparationModel: SessionPreparationViewModel by viewModels()
    private val loginStore: LoginNavigationStore by viewModels()

    private var reminderRequest by mutableStateOf<ReminderDetailRequest?>(null)

    @Inject
    lateinit var tokenManager: TokenManager

    @Inject
    lateinit var syncManager: com.dayforge.domain.service.SyncManager

    @Inject
    lateinit var preferencesManager: PreferencesManager

    @Inject
    lateinit var themeController: DeviceThemeController

    @Inject
    lateinit var iconController: AccountIconController

    @Inject
    lateinit var replicaPresentation: ReplicaPresentationController

    @OptIn(ExperimentalMaterial3WindowSizeClassApi::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        reminderRequest = if (savedInstanceState == null) ReminderDetailRequest.decode(intent)
            else ReminderDetailRequest.restore(savedInstanceState.getBundle("reminderRequest"))
        enableEdgeToEdge()

        setContent {
            ReplicaRecoveryRoot(replicaPresentation, recoveryModel) { presentation ->
                SessionPreparationRoot(this@MainActivity, preparationModel, recoveryModel::show) {
                    ReplicaPresentationGate(presentation, replicaPresentation::retry) { permit ->
                        val themeState by themeController.state.collectAsState()

                        // Calculate WindowSizeClass - auto-updates on resize/rotation
                        val windowSizeClass: WindowSizeClass = calculateWindowSizeClass(this)

                        val loaded = (themeState as? DeviceThemeLoadState.Ready)?.theme
                        if (loaded == null) {
                            var recovering by remember { mutableStateOf(false) }
                            if (recovering) ThemeRecoveryScreen(onBack = { recovering = false })
                            else ThemeLoadScreen(themeState, themeController::retry, onManage = { recovering = true })
                        } else DayForgeTheme(theme = loaded) {
                            CompositionLocalProvider(LocalAccountIcons provides iconController) {
                                ReplicaNavigationLifetime(permit) {
                                    FirstReleaseNavigationGate(
                                        load = {
                                            if (loginStore.resumesLogin()) null
                                            else verifiedNavigationSource(tokenManager, preferencesManager, syncManager)
                                        },
                                        login = { recheck ->
                                            OwnedLoginScreen(this@MainActivity, loginStore, permit,
                                                isCurrentPage = permit::canRender, onSuccess = recheck)
                                        }
                                    ) {
                                        val navController = rememberNavController()
                                        MainScreen(
                                            activity = this@MainActivity,
                                            loginStore = loginStore,
                                            permit = permit,
                                            navController = navController,
                                            preferencesManager = preferencesManager,
                                            windowSizeClass = windowSizeClass,
                                            reminderRequest = reminderRequest,
                                            onReminderConsumed = { if (reminderRequest == it) reminderRequest = null }
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        reminderRequest = ReminderDetailRequest.decode(intent)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBundle("reminderRequest", reminderRequest?.save())
        super.onSaveInstanceState(outState)
    }
}

@Composable
internal fun MainScreen(
    activity: ComponentActivity,
    loginStore: LoginNavigationStore,
    permit: ReplicaDisplayPermit,
    navController: NavHostController,
    preferencesManager: PreferencesManager,
    windowSizeClass: WindowSizeClass,
    reminderRequest: ReminderDetailRequest? = null,
    onReminderConsumed: (ReminderDetailRequest) -> Unit = {}
) {
    val context = LocalContext.current
    var selectedTab by remember { mutableIntStateOf(0) }
    CalendarRefreshEffect(preferencesManager)

    // Double-back-to-exit state
    var lastBackPressTime by remember { mutableLongStateOf(0L) }

    // Check current route to determine if we're on main tabs or detail screens
    val navBackStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = navBackStackEntry?.destination?.route

    // Main tab routes
    val mainTabRoutes = listOf(
        Screen.Dashboard.route,
        Screen.Nested.route,
        Screen.Metrics.route,
        Screen.Profile.route
    )
    val isOnMainTab = currentRoute in mainTabRoutes

    // Back handler for double-back-to-exit (on Dashboard tab)
    BackHandler(enabled = isOnMainTab && selectedTab == 0) {
        val currentTime = System.currentTimeMillis()
        if (currentTime - lastBackPressTime < 2000) {
            (context as? Activity)?.finish()
        } else {
            lastBackPressTime = currentTime
            Toast.makeText(context, context.getString(R.string.toast_press_again_exit), Toast.LENGTH_SHORT).show()
        }
    }

    // Back handler for non-Dashboard tabs - return to Dashboard
    BackHandler(enabled = isOnMainTab && selectedTab != 0) {
        selectedTab = 0
    }

    DayForgeWindow(
        activity = activity,
        navigationBarColor = if (isOnMainTab) NavigationBarDefaults.containerColor
            else MaterialTheme.colorScheme.background,
        bottomBar = {
            // Hide bottom bar on detail screens
            if (isOnMainTab) MainNavigationBar(selectedTab) { selectedTab = it }
        }
    ) { contentModifier ->
        androidx.compose.foundation.layout.Column(contentModifier) {
        if (isOnMainTab) {
            // The panel is outside NavHost's composition but belongs to its authenticated
            // graph. Keep Hilt/default extras and SavedState tied to that actual entry,
            // whose store is cleared by logout and the existing replica lifetime fence.
            val owner = com.dayforge.ui.navigation.businessGraphOwner(navController, requireNotNull(navBackStackEntry))
            com.dayforge.ui.recovery.CountCommandRecoveryPanel(androidx.hilt.navigation.compose.hiltViewModel(owner))
        }
        val page = when (currentRoute) {
            in mainTabRoutes -> listOf("habits", "goals", "metrics", "profile")[selectedTab]
            Screen.HabitDetail.route -> "habit_detail"
            Screen.MetricDetail.route -> "metric_detail"
            Screen.Settings.route -> "settings"
            Screen.IconLibrary.route -> "icons"
            Screen.CreateHabit.route, Screen.CreateTempTask.route, Screen.CreateMetric.route,
            Screen.CreateGoal.route, Screen.CreateGoalChild.route -> "create"
            Screen.EditHabit.route, Screen.EditGoal.route, Screen.EditMetric.route -> "edit"
            else -> null
        }
        val entry = navBackStackEntry
        val navContent: @Composable (androidx.compose.ui.Modifier) -> Unit = { navModifier ->
        HabitNavGraph(
            activity = activity,
            loginStore = loginStore,
            permit = permit,
            navController = navController,
            selectedTab = selectedTab,
            onTabSelected = { selectedTab = it },
            windowSizeClass = windowSizeClass,
            modifier = navModifier,
            reminderRequest = reminderRequest,
            onReminderConsumed = onReminderConsumed
        )
        }
        val area = androidx.compose.ui.Modifier.weight(1f)
        val model: com.dayforge.ui.companion.CompanionDisplayModel? = if (page != null && entry != null) {
            val owner = com.dayforge.ui.navigation.businessGraphOwner(navController, entry)
            androidx.hilt.navigation.compose.hiltViewModel(owner)
        } else null
        val tab = selectedTab
        val onPage = { navController.currentBackStackEntry === entry && selectedTab == tab }
        com.dayforge.ui.companion.CompanionHost(model, page.orEmpty(), entry ?: navController, onPage,
            area, permit::canRender) { navContent(androidx.compose.ui.Modifier.fillMaxSize()) }
        }
    }
}

@Composable
internal fun MainNavigationBar(selectedTab: Int, onTabSelected: (Int) -> Unit) {
    DayForgeNavigationBar {
        NavigationBarItem(
            selected = selectedTab == 0,
            onClick = { onTabSelected(0) },
            icon = { Icon(Icons.AutoMirrored.Filled.List, contentDescription = stringResource(R.string.dashboard_tab_habits)) },
            label = { Text(stringResource(R.string.dashboard_tab_habits)) }
        )
        NavigationBarItem(
            selected = selectedTab == 1,
            onClick = { onTabSelected(1) },
            icon = { Icon(Icons.Default.AccountTree, contentDescription = stringResource(R.string.tab_nested)) },
            label = { Text(stringResource(R.string.tab_nested)) }
        )
        NavigationBarItem(
            selected = selectedTab == 2,
            onClick = { onTabSelected(2) },
            icon = { Icon(Icons.AutoMirrored.Filled.TrendingUp, contentDescription = stringResource(R.string.dashboard_tab_metrics)) },
            label = { Text(stringResource(R.string.dashboard_tab_metrics)) }
        )
        NavigationBarItem(
            selected = selectedTab == 3,
            onClick = { onTabSelected(3) },
            icon = { Icon(Icons.Default.Person, contentDescription = stringResource(R.string.tab_profile)) },
            label = { Text(stringResource(R.string.tab_profile)) }
        )
    }
}
