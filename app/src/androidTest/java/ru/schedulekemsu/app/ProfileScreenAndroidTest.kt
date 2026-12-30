package ru.schedulekemsu.app

import androidx.compose.runtime.getValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TestTimeSource
import kotlin.time.TimeSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import ru.schedulekemsu.app.data.network.StaticNetworkStatusProvider
import ru.schedulekemsu.app.di.AppContainer
import ru.schedulekemsu.app.domain.model.AccountIdentity
import ru.schedulekemsu.app.domain.model.AppThemeMode
import ru.schedulekemsu.app.presentation.profile.ProfileUiState
import ru.schedulekemsu.app.presentation.profile.ProfileViewModel
import ru.schedulekemsu.app.presentation.profile.SubgroupViewModel
import ru.schedulekemsu.app.ui.design.ScheduleAppTheme
import ru.schedulekemsu.app.ui.profile.ProfileContent
import ru.schedulekemsu.app.ui.profile.ProfileSubgroupSettings

@RunWith(AndroidJUnit4::class)
internal class ProfileScreenAndroidTest {
  @get:Rule
  val compose = createComposeRule()

  @Test
  fun profileScreenRendersLoadedProfileAndSupportsSubgroupSelectionThroughUdf() {
    val container = createMockContainer { path ->
      when (path) {
        EiosSessionManager.PROFILE -> 200 to STUDENT_IDENTITY_FULL
        "/api/schedule/integration/currentGroupList" -> 200 to OWN_GROUPS
        ProfileRequest.USER_INFO.path -> 200 to """{"userInfo":{"PHOTO_URL":null}}"""
        else -> 404 to "{}"
      }
    }
    val store = ViewModelStore()
    try {
      container.authRepository.session = Session(
        login = "student-ui-profile",
        access = "access-ui",
        refresh = "refresh-ui",
        teacherName = null,
        accountType = AccountType.STUDENT,
      )
      val anchorMonday = mondayOf(kemerovoDay())
      container.cacheStore.seedLocalCache(
        listOf(personalGroupWithSubgroups(anchorMonday)),
        LocalAcademicCalendar(null, emptyMap()),
      )
      val viewModel = ViewModelProvider(store, container.profileViewModelFactory)[
        ProfileViewModel::class.java,
      ]
      val choices = ViewModelProvider(store, container.subgroupViewModelFactory)[
        SubgroupViewModel::class.java,
      ]
      viewModel.onProfileScreenVisible(true)

      compose.setContent {
        val state by viewModel.uiState.collectAsStateWithLifecycle()
        ScheduleAppTheme(AppThemeMode.LIGHT, hasHeader = false) {
          ProfileContent(
            state = state,
            onRetry = viewModel::retryProfile,
            subgroups = {
              val selection by choices.uiState.collectAsStateWithLifecycle()
              ProfileSubgroupSettings(selection, false, false) { group, id ->
                choices.selectSubgroup(checkNotNull(selection.account), group, id)
              }
            },
          )
        }
      }

      compose.waitUntil(timeoutMillis = 5_000L) {
        viewModel.uiState.value.profile?.name == "Петров Пётр Петрович"
      }
      compose.onNodeWithText("Петров Пётр Петрович").assertIsDisplayed()
      compose.onNodeWithText("Студент").assertIsDisplayed()
      compose.onNodeWithText("Моя подгруппа").assertIsDisplayed()
      compose.onNodeWithText("Все занятия группы").performClick()
      compose.onNodeWithText("2 подгруппа").performClick()

      compose.waitUntil(timeoutMillis = 5_000L) {
        container.settingsRepository.selectedSubgroups.value[GROUP_ID] == 102 &&
          choices.uiState.value.savedSubgroups[GROUP_ID] == 102
      }
      assertEquals(102, choices.uiState.value.savedSubgroups[GROUP_ID])
      compose.onNodeWithText("Выбор подгруппы сохранён.").assertIsDisplayed()
    } finally {
      store.clear()
      runBlocking { container.close() }
    }
  }

  @Test
  fun profileScreenDisplaysRetryButtonOnFailureAndRecoversWhenClicked() {
    val failIdentity = AtomicBoolean(true)
    val clock = MutableNetworkClock()
    val container = createMockContainer(clock = clock) { path ->
      when (path) {
        EiosSessionManager.PROFILE -> {
          if (failIdentity.get()) {
            500 to """{"message":"server error"}"""
          } else {
            200 to STUDENT_IDENTITY_FULL
          }
        }

        "/api/schedule/integration/currentGroupList" -> 200 to OWN_GROUPS

        ProfileRequest.USER_INFO.path -> 200 to """{"userInfo":{"PHOTO_URL":null}}"""

        else -> 404 to "{}"
      }
    }
    val store = ViewModelStore()
    try {
      container.authRepository.session = Session(
        login = "student-ui-retry",
        access = "access-retry",
        refresh = "refresh-retry",
        teacherName = null,
        accountType = AccountType.STUDENT,
      )
      val viewModel = ViewModelProvider(store, container.profileViewModelFactory)[
        ProfileViewModel::class.java,
      ]
      val choices = ViewModelProvider(store, container.subgroupViewModelFactory)[
        SubgroupViewModel::class.java,
      ]
      viewModel.onProfileScreenVisible(true)

      compose.setContent {
        val state by viewModel.uiState.collectAsStateWithLifecycle()
        ScheduleAppTheme(AppThemeMode.LIGHT, hasHeader = false) {
          ProfileContent(
            state = state,
            onRetry = viewModel::retryProfile,
            subgroups = {
              val selection by choices.uiState.collectAsStateWithLifecycle()
              ProfileSubgroupSettings(selection, false, false) { group, id ->
                choices.selectSubgroup(checkNotNull(selection.account), group, id)
              }
            },
          )
        }
      }

      compose.waitUntil(timeoutMillis = 5_000L) {
        viewModel.uiState.value.profileRetryable && !viewModel.uiState.value.profileLoading
      }
      compose.onNodeWithText("Повторить").assertIsDisplayed()

      failIdentity.set(false)
      clock.advanceBy(2.minutes)
      compose.onNodeWithText("Повторить").performClick()

      compose.waitUntil(timeoutMillis = 5_000L) {
        viewModel.uiState.value.profile?.name == "Петров Пётр Петрович"
      }
      compose.onNodeWithText("Петров Пётр Петрович").assertIsDisplayed()
    } finally {
      store.clear()
      runBlocking { container.close() }
    }
  }

  @Test
  fun formerStudentWithoutActiveGroupOrRoleDisplaysConfirmedFieldsWithoutInfiniteSkeleton() {
    val container = createMockContainer(browser = true) { path ->
      when (path) {
        EiosApi.WEB_PROFILE -> 200 to BROWSER_FORMER_STUDENT_AREA
        "/api/security/users/photo" -> 200 to """{"success":true,"photoPath":null}"""
        else -> 404 to "{}"
      }
    }
    val store = ViewModelStore()
    try {
      container.authRepository.session = Session(
        login = "former-student-ui",
        access = "access-former-ui",
        refresh = "refresh-former-ui",
        teacherName = null,
        accountType = null,
        cookies = listOf(
          "accessToken=access-former-ui; Path=/; Secure; HttpOnly",
          "refreshToken=refresh-former-ui; Path=/; Secure; HttpOnly",
        ),
        userId = 99_001L,
      )
      val viewModel = ViewModelProvider(store, container.profileViewModelFactory)[
        ProfileViewModel::class.java,
      ]
      val choices = ViewModelProvider(store, container.subgroupViewModelFactory)[
        SubgroupViewModel::class.java,
      ]
      viewModel.onProfileScreenVisible(true)

      compose.setContent {
        val state by viewModel.uiState.collectAsStateWithLifecycle()
        ScheduleAppTheme(AppThemeMode.LIGHT, hasHeader = false) {
          ProfileContent(
            state = state,
            onRetry = viewModel::retryProfile,
            subgroups = {
              val selection by choices.uiState.collectAsStateWithLifecycle()
              ProfileSubgroupSettings(selection, false, false) { group, id ->
                choices.selectSubgroup(checkNotNull(selection.account), group, id)
              }
            },
          )
        }
      }

      compose.waitUntil(timeoutMillis = 5_000L) {
        !viewModel.uiState.value.profileLoading &&
          viewModel.uiState.value.profile?.name == "Соколов Алексей Петрович"
      }
      assertFalse(viewModel.uiState.value.profileLoading)
      assertTrue(viewModel.uiState.value.profileMessage == null)
      compose.onNodeWithText("Соколов Алексей Петрович").assertIsDisplayed()
      compose.onNodeWithText("Код специальности").assertIsDisplayed()
      compose.onNodeWithText("09.03.03").assertIsDisplayed()
      compose.onNodeWithText("Студент").assertDoesNotExist()
      compose.onNodeWithText("Преподаватель").assertDoesNotExist()
      compose.onNodeWithText("Институт").assertDoesNotExist()
      compose.onNodeWithText("Курс").assertDoesNotExist()
    } finally {
      store.clear()
      runBlocking { container.close() }
    }
  }

  @Test
  fun confirmedCourseAndSpecialtyCodeRenderWhenAvailable() {
    val state = ProfileUiState(
      account = AccountIdentity(
        login = "student-course-ui",
        role = AccountType.STUDENT,
        teacherName = null,
        sessionGeneration = 1L,
        userId = 99_002L,
      ),
      profile = UserProfile(
        role = AccountType.STUDENT,
        name = "Петров Пётр Петрович",
        userId = 99_002L,
      ),
      profileStudies = listOf(
        ProfileStudy(
          group = "ПИ-251",
          institute = "ИЦ",
          course = 2,
          specialtyCode = "09.03.03",
          serverGroupId = GROUP_ID,
        ),
      ),
    )

    compose.setContent {
      ScheduleAppTheme(AppThemeMode.LIGHT, hasHeader = false) {
        ProfileContent(
          state = state,
          onRetry = {},
          subgroups = {},
        )
      }
    }

    compose.onNodeWithText("Петров Пётр Петрович").assertIsDisplayed()
    compose.onNodeWithText("ПИ-251").assertIsDisplayed()
    compose.onNodeWithText("ИЦ").assertIsDisplayed()
    compose.onNodeWithText("Курс").assertIsDisplayed()
    compose.onNodeWithText("2").assertIsDisplayed()
    compose.onNodeWithText("Код специальности").assertIsDisplayed()
    compose.onNodeWithText("09.03.03").assertIsDisplayed()
  }

  @Test
  fun unconfirmedStoredGroupIsNotDisplayedAsCurrentWhileSpecialtyRemainsVisible() {
    val state = ProfileUiState(
      account = AccountIdentity(
        login = "student-unconfirmed-group",
        role = AccountType.STUDENT,
        teacherName = null,
        sessionGeneration = 1L,
        userId = 99_003L,
      ),
      profile = UserProfile(
        role = AccountType.STUDENT,
        name = "Смирнов Дмитрий Олегович",
        userId = 99_003L,
        study = ProfileStudySummary(
          groupName = "ПИ-251",
          specialtyCode = "09.03.03",
          groupListState = GroupListState.ABSENT,
          groupUnconfirmedInLatestResponse = true,
        ),
      ),
    )

    compose.setContent {
      ScheduleAppTheme(AppThemeMode.LIGHT, hasHeader = false) {
        ProfileContent(
          state = state,
          onRetry = {},
          subgroups = {},
        )
      }
    }

    compose.onNodeWithText("Смирнов Дмитрий Олегович").assertIsDisplayed()
    compose.onNodeWithText("Код специальности").assertIsDisplayed()
    compose.onNodeWithText("09.03.03").assertIsDisplayed()
    compose.onNodeWithText("ПИ-251").assertDoesNotExist()
    compose.onNodeWithText("Учебная группа").assertDoesNotExist()
  }

  @Test
  fun corruptBase64PhotoRendersFallbackWithoutCrashOrStuckSpinner() {
    val state = ProfileUiState(
      account = AccountIdentity(
        login = "student-corrupt-photo",
        role = AccountType.STUDENT,
        teacherName = null,
        sessionGeneration = 1L,
        userId = 99_004L,
      ),
      profile = UserProfile(
        role = AccountType.STUDENT,
        name = "Иванов Сергей Петрович",
        photo = "!!!corrupt-base64-payload!!!",
        userId = 99_004L,
      ),
    )

    compose.setContent {
      ScheduleAppTheme(AppThemeMode.LIGHT, hasHeader = false) {
        ProfileContent(
          state = state,
          onRetry = {},
          subgroups = {},
        )
      }
    }

    compose.onNodeWithText("Иванов Сергей Петрович").assertIsDisplayed()
    compose.onNodeWithText("Студент").assertIsDisplayed()
  }

  private fun personalGroupWithSubgroups(anchorMonday: Int): TimeTable {
    val snapshot = ScheduleSnapshot(
      id = GROUP_ID,
      name = "ПИ-251",
      kind = ScheduleKind.GROUP,
      week = Week.ODD,
      body = JsonObject(emptyMap()),
      savedAt = "2026-12-01T10:00:00.000",
      personal = true,
      referenceDay = anchorMonday,
      referenceWeek = 1,
      firstDay = anchorMonday,
      lastDay = anchorMonday + 6,
    )
    val lessons = listOf(
      Lesson(
        number = 1,
        time = "08:30–10:00",
        week = Week.BOTH,
        subject = "Информатика",
        audience = LessonAudience.Subgroups(mapOf(101 to "1 подгруппа", 102 to "2 подгруппа")),
      ),
    )
    return TimeTable(
      snapshot = snapshot,
      days = listOf(ScheduleDay(name = "Понедельник", lessons = lessons, number = 1)),
    )
  }

  private fun createMockContainer(
    clock: NetworkClock = SystemNetworkClock,
    browser: Boolean = false,
    responder: (String) -> Pair<Int, String>,
  ): AppContainer {
    val policy = NetworkPolicy()
    val network = NetworkCoordinator(policy = policy, clock = clock, jitter = { 0 })
    val client = HttpClient(MockEngine) {
      configureEiosHttp()
      engine {
        addHandler { request ->
          val (status, body) = responder(request.url.encodedPath)
          respond(
            content = body,
            status = HttpStatusCode.fromValue(status),
            headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
          )
        }
      }
    }
    val api = EiosApi(
      androidVersion = "15",
      version = "3.0.0",
      baseUrl = "https://example.test/",
      client = client,
      photoLog = {},
      coordinator = network,
      browser = browser,
      isOffline = { false },
    )
    return AppContainer(
      policy = policy,
      clock = clock,
      network = network,
      networkStatus = StaticNetworkStatusProvider(ScheduleConnection(online = true)),
      api = api,
      localData = null,
      containerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    )
  }

  private class MutableNetworkClock(initialMillis: Long = 1_000_000L) : NetworkClock {
    private val now = AtomicLong(initialMillis)
    private val timeSource = TestTimeSource()

    override val monotonic: TimeSource = timeSource

    override fun epochMillis(): Long = now.get()

    fun advanceBy(duration: Duration) {
      timeSource += duration
      now.addAndGet(duration.inWholeMilliseconds)
    }
  }

  private companion object {
    const val GROUP_ID = 42
    const val STUDENT_IDENTITY_FULL =
      """{"userType":"обучающийся","lastName":"Петров",""" +
        """"firstName":"Пётр","middleName":"Петрович"}"""
    const val OWN_GROUPS =
      """{"success":true,"currentGroupList":[{"groupId":42,"groupName":"ПИ-251",""" +
        """"facultyId":5,"facultyName":"ИЦ","studyYear":2,"semesterId":101}]}"""
    const val BROWSER_FORMER_STUDENT_AREA =
      """{"success":true,"userInfo":{"LAST_NAME":"Соколов","FIRST_NAME":"Алексей",""" +
        """"MIDDLE_NAME":"Петрович","SPEC_CODE":"09.03.03","GROUP_NAME":null,""" +
        """"GROUP_NAME_LIST":null}}"""
  }
}
