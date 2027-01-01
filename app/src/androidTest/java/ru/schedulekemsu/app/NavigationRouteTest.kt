package ru.schedulekemsu.app

import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavHostController
import androidx.navigation.compose.ComposeNavigator
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.testing.TestNavHostController
import androidx.navigation.toRoute
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import ru.schedulekemsu.app.presentation.schedule.ScheduleDisplay
import ru.schedulekemsu.app.presentation.schedule.ScheduleSection
import ru.schedulekemsu.app.presentation.schedule.ScheduleVisit
import ru.schedulekemsu.app.presentation.search.ScheduleSearchCategory
import ru.schedulekemsu.app.presentation.search.SearchUiState

internal class NavigationRouteTest {
  @get:Rule
  val compose = createComposeRule()

  @Test
  fun productionGraphStartsAtOwnAndKeepsProfileSettingsBackStack() {
    lateinit var controller: TestNavHostController

    compose.setContent {
      val nav = remember {
        TestNavHostController(
          androidx.test.core.app.ApplicationProvider.getApplicationContext(),
        ).apply {
          navigatorProvider.addNavigator(ComposeNavigator())
        }
      }
      controller = nav
      ScheduleNavHost(
        navController = nav,
        own = { Text("own-screen") },
        profile = { Text("profile-screen") },
        settings = { Text("settings-screen") },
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
    lateinit var screen: ScheduleDisplay

    compose.setContent {
      var currentScreen by remember {
        mutableStateOf(
          ScheduleDisplay(
            hasSession = true,
            schedule = TimeTable(
              ScheduleSnapshot(
                id = 42,
                name = "ПИ-251",
                kind = ScheduleKind.GROUP,
                week = Week.ODD,
                body = JsonObject(emptyMap()),
                savedAt = "",
              ),
              emptyList(),
            ),
            scheduleVisit = ScheduleVisit(7, 20_796, Choice(42, "ПИ-251", ScheduleKind.GROUP)),
          ),
        )
      }
      val nav = remember {
        TestNavHostController(
          androidx.test.core.app.ApplicationProvider.getApplicationContext(),
        ).apply {
          navigatorProvider.addNavigator(ComposeNavigator())
        }
      }
      val entry by nav.currentBackStackEntryAsState()
      val isProfile = entry?.destination?.hasRoute<ProfileRoute>() == true ||
        entry?.destination?.hasRoute<SettingsRoute>() == true
      LaunchedEffect(isProfile) {
        currentScreen = currentScreen.withNavigationSection(
          if (isProfile) {
            ScheduleSection.PROFILE
          } else {
            ScheduleSection.OWN
          },
        )
      }
      controller = nav
      screen = currentScreen
      ScheduleNavHost(
        navController = nav,
        own = {
          val ui = currentScreen
          Text("own:${ui.scheduleVisit?.id}:${ui.schedule?.choice?.id}:${ui.section}")
        },
        profile = { Text("profile-screen") },
        settings = { Text("settings-screen") },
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
  fun searchRoutePopsCleanlyIntoScheduleAndPreservesFiltersAcrossTabs() {
    lateinit var controller: TestNavHostController
    lateinit var search: SearchUiState

    compose.setContent {
      val currentSearch by remember {
        mutableStateOf(
          SearchUiState(
            visible = true,
            query = "ПИ-251",
            category = ScheduleSearchCategory.GROUPS,
          ),
        )
      }
      val nav = remember {
        TestNavHostController(
          androidx.test.core.app.ApplicationProvider.getApplicationContext(),
        ).apply {
          navigatorProvider.addNavigator(ComposeNavigator())
        }
      }
      controller = nav
      search = currentSearch
      ScheduleNavHost(
        navController = nav,
        own = { Text("own-schedule") },
        search = { Text("search:${currentSearch.query}:${currentSearch.category}") },
        group = { route -> Text("group:${route.id}:${route.day}:${route.visitId}") },
        teacher = { route -> Text("teacher:${route.id}:${route.day}:${route.visitId}") },
        profile = { Text("profile-screen") },
        settings = { Text("settings-screen") },
      )
    }

    compose.onNodeWithText("own-schedule").assertIsDisplayed()

    compose.runOnIdle { openSearchDestination(controller) }
    compose.waitForIdle()
    compose.onNodeWithText("search:ПИ-251:GROUPS").assertIsDisplayed()

    // Back from SearchDestination returns to OwnRoute while preserving SearchUiState filters.
    compose.runOnIdle { controller.popBackStack() }
    compose.waitForIdle()
    compose.onNodeWithText("own-schedule").assertIsDisplayed()

    compose.runOnIdle { openSearchDestination(controller) }
    compose.waitForIdle()
    compose.onNodeWithText("search:ПИ-251:GROUPS").assertIsDisplayed()

    // Choosing a schedule pops SearchDestination and pushes GroupDestination over OwnRoute.
    compose.runOnIdle {
      assertTrue(
        openScheduleDestination(
          navController = controller,
          choice = Choice(42, "ПИ-251", ScheduleKind.GROUP),
          day = 20_796,
          visitId = 1L,
          popSearch = true,
        ),
      )
    }
    compose.waitForIdle()
    compose.onNodeWithText("group:42:20796:1").assertIsDisplayed()
    compose.runOnIdle {
      assertFalse(controller.previousBackStackEntry?.isScheduleDestination() == true)
      assertEquals("ПИ-251", search.query)
      assertEquals(ScheduleSearchCategory.GROUPS, search.category)
    }

    // Tab switch to Profile and back preserves the opened GroupDestination.
    compose.runOnIdle {
      navigateScheduleTab(controller, ScheduleSection.PROFILE, isProfile = false)
    }
    compose.waitForIdle()
    compose.onNodeWithText("profile-screen").assertIsDisplayed()
    compose.runOnIdle {
      navigateScheduleTab(controller, ScheduleSection.OWN, isProfile = true)
    }
    compose.waitForIdle()
    compose.onNodeWithText("group:42:20796:1").assertIsDisplayed()

    // Back from GroupDestination returns directly to OwnRoute (SearchDestination was popped).
    compose.runOnIdle { controller.popBackStack() }
    compose.waitForIdle()
    compose.onNodeWithText("own-schedule").assertIsDisplayed()

    // Tab switch from SearchDestination to Profile -> Settings -> Own returns to SearchDestination.
    compose.runOnIdle { openSearchDestination(controller) }
    compose.waitForIdle()
    compose.onNodeWithText("search:ПИ-251:GROUPS").assertIsDisplayed()
    compose.runOnIdle {
      navigateScheduleTab(controller, ScheduleSection.PROFILE, isProfile = false)
    }
    compose.waitForIdle()
    compose.runOnIdle { controller.navigate(SettingsRoute) }
    compose.waitForIdle()
    compose.onNodeWithText("settings-screen").assertIsDisplayed()
    compose.runOnIdle {
      navigateScheduleTab(controller, ScheduleSection.OWN, isProfile = true)
    }
    compose.waitForIdle()
    compose.onNodeWithText("search:ПИ-251:GROUPS").assertIsDisplayed()
  }

  @Test
  fun navHostManagesNestedScheduleBackStackDatesAndReturnToOwn() {
    lateinit var controller: TestNavHostController
    lateinit var setOwnDay: (Int) -> Unit
    lateinit var setGroupDay: (Int) -> Unit

    compose.setContent {
      val nav = remember {
        TestNavHostController(
          androidx.test.core.app.ApplicationProvider.getApplicationContext(),
        ).apply {
          navigatorProvider.addNavigator(ComposeNavigator())
        }
      }
      controller = nav
      ScheduleNavHost(
        navController = nav,
        own = {
          var ownDay by rememberSaveable { mutableIntStateOf(20_800) }
          setOwnDay = { ownDay = it }
          Text("own-day:$ownDay")
        },
        group = { route ->
          var groupDay by rememberSaveable { mutableIntStateOf(route.day ?: 20_800) }
          setGroupDay = { groupDay = it }
          Text("group:${route.id}:$groupDay")
        },
        teacher = { route ->
          Text("teacher:${route.id}:${route.day}")
        },
        profile = { Text("profile") },
        settings = { Text("settings") },
      )
    }

    compose.onNodeWithText("own-day:20800").assertIsDisplayed()
    compose.runOnIdle { setOwnDay(20_805) }
    compose.waitForIdle()
    compose.onNodeWithText("own-day:20805").assertIsDisplayed()

    // Navigate Own -> Group(42) -> Teacher(42) (same numeric ID, distinct typed routes).
    compose.runOnIdle {
      openScheduleDestination(
        navController = controller,
        choice = Choice(42, "ПИ-251", ScheduleKind.GROUP),
        day = 20_805,
        visitId = 1L,
      )
    }
    compose.waitForIdle()
    compose.onNodeWithText("group:42:20805").assertIsDisplayed()
    compose.runOnIdle { setGroupDay(20_812) }
    compose.waitForIdle()
    compose.onNodeWithText("group:42:20812").assertIsDisplayed()

    compose.runOnIdle {
      openScheduleDestination(
        navController = controller,
        choice = Choice(42, "Иванов И. И.", ScheduleKind.TEACHER),
        day = 20_812,
        visitId = 2L,
      )
    }
    compose.waitForIdle()
    compose.onNodeWithText("teacher:42:20812").assertIsDisplayed()
    compose.runOnIdle {
      assertTrue(controller.previousBackStackEntry?.isScheduleDestination() == true)
      assertEquals(42, controller.currentBackStackEntry?.toRoute<TeacherDestination>()?.id)
    }

    // Back pops Teacher(42) and restores Group(42) with its preserved selectedDay (20_812).
    compose.runOnIdle { controller.popBackStack() }
    compose.waitForIdle()
    compose.onNodeWithText("group:42:20812").assertIsDisplayed()
    compose.runOnIdle {
      assertEquals(42, controller.currentBackStackEntry?.toRoute<GroupDestination>()?.id)
    }

    // Push Teacher(77) and use returnToOwnDestination to pop directly to OwnRoute with day 20_805.
    compose.runOnIdle {
      openScheduleDestination(
        navController = controller,
        choice = Choice(77, "Петров П. П.", ScheduleKind.TEACHER),
        day = 20_812,
        visitId = 3L,
      )
    }
    compose.waitForIdle()
    compose.onNodeWithText("teacher:77:20812").assertIsDisplayed()

    compose.runOnIdle { returnToOwnDestination(controller) }
    compose.waitForIdle()
    compose.onNodeWithText("own-day:20805").assertIsDisplayed()
    assertTrue(controller.currentBackStackEntry?.destination?.hasRoute<OwnRoute>() == true)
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
        if (previousController == null) {
          previousController = nav
        }
        controller = nav
        ScheduleNavHost(
          navController = nav,
          own = { Text("own-screen") },
          profile = { Text("profile-screen") },
          settings = { Text("settings-screen") },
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

  @Test
  fun invalidScheduleRouteSafelyReturnsToOwnDestination() {
    lateinit var controller: TestNavHostController

    compose.setContent {
      val nav = remember {
        TestNavHostController(
          androidx.test.core.app.ApplicationProvider.getApplicationContext(),
        ).apply {
          navigatorProvider.addNavigator(ComposeNavigator())
        }
      }
      val entry by nav.currentBackStackEntryAsState()
      LaunchedEffect(entry) {
        val currentEntry = entry ?: return@LaunchedEffect
        if (currentEntry.isScheduleDestination() && currentEntry.toScheduleTarget() == null) {
          returnToOwnDestination(nav)
        }
      }
      controller = nav
      ScheduleNavHost(
        navController = nav,
        own = { Text("own-screen") },
        group = { route -> Text("group:${route.id}") },
        teacher = { route -> Text("teacher:${route.id}") },
        profile = { Text("profile-screen") },
        settings = { Text("settings-screen") },
      )
    }

    compose.onNodeWithText("own-screen").assertIsDisplayed()

    compose.runOnIdle { controller.navigate(GroupDestination(id = 0)) }
    compose.waitForIdle()
    assertTrue(controller.currentBackStackEntry?.destination?.hasRoute<OwnRoute>() == true)
    compose.onNodeWithText("own-screen").assertIsDisplayed()

    compose.runOnIdle { controller.navigate(TeacherDestination(id = -5)) }
    compose.waitForIdle()
    assertTrue(controller.currentBackStackEntry?.destination?.hasRoute<OwnRoute>() == true)
    compose.onNodeWithText("own-screen").assertIsDisplayed()
  }
}
