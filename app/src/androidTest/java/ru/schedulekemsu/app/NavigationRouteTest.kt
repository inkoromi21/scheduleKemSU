package ru.schedulekemsu.app

import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.navigation.compose.ComposeNavigator
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavHostController
import androidx.navigation.testing.TestNavHostController
import androidx.navigation.toRoute
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import ru.schedulekemsu.app.ui.schedule.ScheduleSearchCategory
import ru.schedulekemsu.app.ui.state.PreviousSchedule
import ru.schedulekemsu.app.ui.state.ScheduleSection
import ru.schedulekemsu.app.ui.state.ScheduleVisit
import ru.schedulekemsu.app.ui.state.ScreenState
import ru.schedulekemsu.app.ui.state.toSearchUiState

internal class NavigationRouteTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun productionGraphStartsAtOwnAndKeepsProfileSettingsBackStack() {
        lateinit var controller: TestNavHostController

        compose.setContent {
            val nav = remember {
                TestNavHostController(androidx.test.core.app.ApplicationProvider.getApplicationContext()).apply {
                    navigatorProvider.addNavigator(ComposeNavigator())
                }
            }
            controller = nav
            ScheduleNavHost(
                navController = nav,
                own = { Text("own-screen") },
                profile = { Text("profile-screen") },
                settings = { Text("settings-screen") }
            )
        }

        compose.onNodeWithText("own-screen").assertIsDisplayed()
        assertTrue(controller.currentBackStackEntry?.destination?.hasRoute<OwnRoute>() == true)

        compose.runOnIdle {
            navigateScheduleTab(controller, ScheduleSection.PROFILE, isProfile = false)
        }
        compose.waitForIdle()
        compose.onNodeWithText("profile-screen").assertIsDisplayed()

        compose.runOnIdle { controller.navigate(SettingsRoute) }
        compose.waitForIdle()
        compose.onNodeWithText("settings-screen").assertIsDisplayed()
        assertTrue(controller.currentBackStackEntry?.destination?.hasRoute<SettingsRoute>() == true)

        compose.runOnIdle { controller.popBackStack<ProfileRoute>(inclusive = false) }
        compose.waitForIdle()
        compose.onNodeWithText("profile-screen").assertIsDisplayed()
        assertTrue(controller.currentBackStackEntry?.destination?.hasRoute<ProfileRoute>() == true)

        compose.runOnIdle {
            navigateScheduleTab(controller, ScheduleSection.OWN, isProfile = true)
        }
        compose.waitForIdle()
        compose.onNodeWithText("own-screen").assertIsDisplayed()
    }

    @Test
    fun scheduleVisitAndSelectionSurviveTabAndSettingsNavigation() {
        lateinit var controller: TestNavHostController
        lateinit var screen: ScreenState

        compose.setContent {
            var currentScreen by remember {
                mutableStateOf(
                    ScreenState(
                        hasSession = true,
                        schedule = TimeTable(
                            ScheduleSnapshot(
                                id = 42,
                                name = "ПИ-251",
                                kind = ScheduleKind.GROUP,
                                week = Week.ODD,
                                body = JsonObject(emptyMap()),
                                savedAt = ""
                            ),
                            emptyList()
                        ),
                        openedSchedule = Choice(42, "ПИ-251", ScheduleKind.GROUP),
                        scheduleVisit = ScheduleVisit(id = 7, selectedDay = 20_796)
                    )
                )
            }
            val nav = remember {
                TestNavHostController(androidx.test.core.app.ApplicationProvider.getApplicationContext()).apply {
                    navigatorProvider.addNavigator(ComposeNavigator())
                }
            }
            val entry by nav.currentBackStackEntryAsState()
            val isProfile = entry?.destination?.hasRoute<ProfileRoute>() == true ||
                entry?.destination?.hasRoute<SettingsRoute>() == true
            LaunchedEffect(isProfile) {
                currentScreen = currentScreen.withNavigationSection(
                    if (isProfile) ScheduleSection.PROFILE else ScheduleSection.OWN
                )
            }
            controller = nav
            screen = currentScreen
            ScheduleNavHost(
                navController = nav,
                own = {
                    Text("own:${currentScreen.scheduleVisit?.id}:${currentScreen.schedule?.choice?.id}:${currentScreen.section}")
                },
                profile = { Text("profile-screen") },
                settings = { Text("settings-screen") }
            )
        }

        compose.onNodeWithText("own:7:42:OWN").assertIsDisplayed()
        compose.runOnIdle {
            navigateScheduleTab(controller, ScheduleSection.PROFILE, isProfile = false)
        }
        compose.waitForIdle()
        compose.onNodeWithText("profile-screen").assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(ScheduleSection.PROFILE, screen.section)
            assertEquals(7L, screen.scheduleVisit?.id)
            assertEquals(42, screen.schedule?.choice?.id)
        }

        compose.runOnIdle { controller.navigate(SettingsRoute) }
        compose.waitForIdle()
        compose.onNodeWithText("settings-screen").assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(ScheduleSection.PROFILE, screen.section)
            assertEquals(7L, screen.scheduleVisit?.id)
            assertEquals(20_796, screen.scheduleVisit?.selectedDay)
            assertEquals(42, screen.openedSchedule?.id)
            assertEquals(42, screen.schedule?.choice?.id)
        }
        compose.runOnIdle { controller.popBackStack<ProfileRoute>(inclusive = false) }
        compose.waitForIdle()
        compose.onNodeWithText("profile-screen").assertIsDisplayed()
        compose.runOnIdle {
            navigateScheduleTab(controller, ScheduleSection.OWN, isProfile = true)
        }
        compose.waitForIdle()

        compose.onNodeWithText("own:7:42:OWN").assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(7L, screen.scheduleVisit?.id)
            assertEquals(42, screen.schedule?.choice?.id)
        }
    }

    @Test
    fun searchStateSurvivesCloseReopenScheduleBackAndTabNavigation() {
        lateinit var controller: TestNavHostController
        lateinit var screen: ScreenState
        lateinit var closeSearch: () -> Unit
        lateinit var reopenSearch: () -> Unit

        compose.setContent {
            var currentScreen by remember {
                val group = TimeTable(
                    ScheduleSnapshot(
                        id = 42,
                        name = "ПИ-251",
                        kind = ScheduleKind.GROUP,
                        week = Week.ODD,
                        body = JsonObject(emptyMap()),
                        savedAt = ""
                    ),
                    emptyList()
                )
                mutableStateOf(
                    ScreenState(
                        hasSession = true,
                        schedule = group,
                        openedSchedule = group.choice,
                        scheduleVisit = ScheduleVisit(7, 20_796),
                        scheduleHistory = listOf(PreviousSchedule(null, group, null))
                    )
                        .withScheduleSearchQuery("ПИ-251")
                        .withScheduleSearchCategory(ScheduleSearchCategory.GROUPS)
                        .withScheduleSearchVisibility(true)
                )
            }
            val nav = remember {
                TestNavHostController(androidx.test.core.app.ApplicationProvider.getApplicationContext()).apply {
                    navigatorProvider.addNavigator(ComposeNavigator())
                }
            }
            val entry by nav.currentBackStackEntryAsState()
            val isProfile = entry?.destination?.hasRoute<ProfileRoute>() == true ||
                entry?.destination?.hasRoute<SettingsRoute>() == true
            LaunchedEffect(isProfile) {
                currentScreen = currentScreen.withNavigationSection(
                    if (isProfile) ScheduleSection.PROFILE else ScheduleSection.OWN
                )
            }
            controller = nav
            screen = currentScreen
            closeSearch = { currentScreen = currentScreen.withScheduleSearchVisibility(false) }
            reopenSearch = { currentScreen = currentScreen.withScheduleSearchVisibility(true) }
            ScheduleNavHost(
                navController = nav,
                own = {
                    when {
                        entry?.destination?.hasRoute<GroupDestination>() == true ->
                            Text("group:${entry?.toRoute<GroupDestination>()?.id}")
                        currentScreen.showScheduleSearch ->
                            currentScreen.toSearchUiState().let { Text("search:${it.query}:${it.category}") }
                        else -> Text("schedule")
                    }
                },
                profile = { Text("profile-screen") },
                settings = { Text("settings-screen") }
            )
        }

        compose.onNodeWithText("search:ПИ-251:GROUPS").assertIsDisplayed()

        compose.runOnIdle { closeSearch() }
        compose.waitForIdle()
        compose.onNodeWithText("schedule").assertIsDisplayed()
        compose.runOnIdle { reopenSearch() }
        compose.waitForIdle()
        compose.onNodeWithText("search:ПИ-251:GROUPS").assertIsDisplayed()

        compose.runOnIdle {
            closeSearch()
            controller.navigate(GroupDestination(42))
        }
        compose.waitForIdle()
        compose.onNodeWithText("group:42").assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(7L, screen.scheduleVisit?.id)
            assertEquals(42, screen.openedSchedule?.id)
            assertEquals(42, screen.schedule?.choice?.id)
        }
        compose.runOnIdle {
            assertEquals("ПИ-251", screen.toSearchUiState().query)
            assertEquals(ScheduleSearchCategory.GROUPS, screen.toSearchUiState().category)
        }

        compose.runOnIdle {
            navigateScheduleTab(controller, ScheduleSection.PROFILE, isProfile = false)
        }
        compose.waitForIdle()
        compose.onNodeWithText("profile-screen").assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(7L, screen.scheduleVisit?.id)
            assertEquals(42, screen.openedSchedule?.id)
            assertEquals(42, screen.schedule?.choice?.id)
        }
        compose.runOnIdle {
            navigateScheduleTab(controller, ScheduleSection.OWN, isProfile = true)
        }
        compose.waitForIdle()
        compose.onNodeWithText("group:42").assertIsDisplayed()

        compose.runOnIdle { controller.popBackStack() }
        compose.waitForIdle()
        compose.onNodeWithText("schedule").assertIsDisplayed()
        compose.runOnIdle { reopenSearch() }
        compose.waitForIdle()
        compose.onNodeWithText("search:ПИ-251:GROUPS").assertIsDisplayed()

        compose.runOnIdle {
            navigateScheduleTab(controller, ScheduleSection.PROFILE, isProfile = false)
        }
        compose.waitForIdle()
        compose.onNodeWithText("profile-screen").assertIsDisplayed()
        compose.runOnIdle { controller.navigate(SettingsRoute) }
        compose.waitForIdle()
        compose.onNodeWithText("settings-screen").assertIsDisplayed()
        compose.runOnIdle {
            assertEquals("ПИ-251", screen.toSearchUiState().query)
            assertEquals(ScheduleSearchCategory.GROUPS, screen.toSearchUiState().category)
        }
        compose.runOnIdle { controller.popBackStack<ProfileRoute>(inclusive = false) }
        compose.waitForIdle()
        compose.onNodeWithText("profile-screen").assertIsDisplayed()
        compose.runOnIdle {
            navigateScheduleTab(controller, ScheduleSection.OWN, isProfile = true)
        }
        compose.waitForIdle()
        compose.onNodeWithText("search:ПИ-251:GROUPS").assertIsDisplayed()
        compose.runOnIdle {
            assertEquals("ПИ-251", screen.toSearchUiState().query)
            assertEquals(ScheduleSearchCategory.GROUPS, screen.toSearchUiState().category)
        }
    }

    @Test
    fun productionGraphSeparatesGroupAndTeacherRoutesWithSameId() {
        lateinit var controller: TestNavHostController

        compose.setContent {
            val nav = remember {
                TestNavHostController(androidx.test.core.app.ApplicationProvider.getApplicationContext()).apply {
                    navigatorProvider.addNavigator(ComposeNavigator())
                }
            }
            controller = nav
            ScheduleNavHost(
                navController = nav,
                own = {
                    when {
                        controller.currentBackStackEntry?.destination?.hasRoute<GroupDestination>() == true ->
                            Text("group:${controller.currentBackStackEntry?.toRoute<GroupDestination>()?.id}")
                        controller.currentBackStackEntry?.destination?.hasRoute<TeacherDestination>() == true ->
                            Text("teacher:${controller.currentBackStackEntry?.toRoute<TeacherDestination>()?.id}")
                        else -> Text("own")
                    }
                },
                profile = { Text("profile") },
                settings = { Text("settings") }
            )
        }

        compose.runOnIdle { controller.navigate(GroupDestination(42)) }
        compose.waitForIdle()
        compose.onNodeWithText("group:42").assertIsDisplayed()

        compose.runOnIdle { controller.navigate(TeacherDestination(42)) }
        compose.waitForIdle()
        compose.onNodeWithText("teacher:42").assertIsDisplayed()
        assertEquals(42, controller.currentBackStackEntry?.toRoute<TeacherDestination>()?.id)

        compose.runOnIdle { controller.popBackStack() }
        compose.waitForIdle()
        compose.onNodeWithText("group:42").assertIsDisplayed()
        assertEquals(42, controller.currentBackStackEntry?.toRoute<GroupDestination>()?.id)
    }

    @Test
    fun newAuthorizedControllerDoesNotRestoreExpiredSessionRoutes() {
        lateinit var controller: NavHostController
        var previousController: NavHostController? = null
        lateinit var setAuthorized: (Boolean) -> Unit

        compose.setContent {
            var authorized by remember { mutableStateOf(true) }
            setAuthorized = { authorized = it }
            val nav = rememberScheduleNavController(authorized)
            if (nav != null) {
                if (previousController == null) previousController = nav
                controller = nav
                ScheduleNavHost(
                    navController = nav,
                    own = { Text("own-screen") },
                    profile = { Text("profile-screen") },
                    settings = { Text("settings-screen") }
                )
            }
        }

        compose.runOnIdle { controller.navigate(ProfileRoute) }
        compose.runOnIdle { setAuthorized(false) }
        compose.waitForIdle()
        compose.runOnIdle { setAuthorized(true) }
        compose.waitForIdle()

        assertNotSame(previousController, controller)
        assertTrue(controller.currentBackStackEntry?.destination?.hasRoute<OwnRoute>() == true)
        compose.onNodeWithText("own-screen").assertIsDisplayed()
    }

}
