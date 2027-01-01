package ru.schedulekemsu.app

import androidx.compose.runtime.getValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import ru.schedulekemsu.app.data.network.StaticNetworkStatusProvider
import ru.schedulekemsu.app.di.AppContainer
import ru.schedulekemsu.app.domain.model.AccountType
import ru.schedulekemsu.app.domain.model.AppThemeMode
import ru.schedulekemsu.app.presentation.search.ScheduleSearchCategory
import ru.schedulekemsu.app.presentation.search.SearchViewModel
import ru.schedulekemsu.app.ui.design.ScheduleAppTheme
import ru.schedulekemsu.app.ui.schedule.ScheduleDirectory
import ru.schedulekemsu.app.ui.schedule.rememberDirectoryState

@RunWith(AndroidJUnit4::class)
internal class SearchScreenAndroidTest {
  @get:Rule
  val compose = createComposeRule()

  @Test
  fun searchScreenFiltersCategoriesAndSelectsFoundGroupThroughUdf() {
    val container = createMockContainer { path, facultyId ->
      when (path) {
        "/api/schedule/integration/teacherList" ->
          200 to """{"teacherList":[{"prepId":7,"fio":"Иванов Иван"}]}"""

        "/api/schedule/integration/facultyList" ->
          200 to """{"result":[{"Id":10,"Faculty":"Институт цифры"}]}"""

        "/api/schedule/integration/groupList" -> if (facultyId == "10") {
          200 to """{"result":[{"Id":42,"GroupName":"ПИ-251"}]}"""
        } else {
          404 to "{}"
        }

        else -> 404 to "{}"
      }
    }
    val store = ViewModelStore()
    try {
      container.authRepository.session = studentSession("student-search-ui")
      val viewModel = ViewModelProvider(store, container.searchViewModelFactory)[
        SearchViewModel::class.java,
      ]
      var chosen: Choice? = null
      viewModel.openSearch()

      compose.setContent {
        val state by viewModel.uiState.collectAsStateWithLifecycle()
        val directory = rememberDirectoryState(state.query, state.category)
        ScheduleAppTheme(AppThemeMode.LIGHT, hasHeader = false) {
          ScheduleDirectory(
            state = state,
            directory = directory,
            onQueryChange = viewModel::updateQuery,
            onCategoryChange = viewModel::updateCategory,
            onRetry = viewModel::retry,
            onChoose = { choice ->
              if (viewModel.chooseResult(choice)) {
                chosen = choice
              }
            },
          )
        }
      }

      compose.waitUntil(timeoutMillis = 5_000L) {
        viewModel.uiState.value.directoryLoading.isEmpty() &&
          viewModel.uiState.value.resultsReady &&
          viewModel.uiState.value.results.isNotEmpty()
      }
      compose.onNodeWithText("Иванов Иван").assertIsDisplayed()

      // Switch to Groups category, filter, and choose the found group.
      compose.onNodeWithText("Группы").performClick()
      compose.onNodeWithContentDescription("Группа или фамилия").performTextInput("ПИ-251")
      compose.waitUntil(timeoutMillis = 5_000L) {
        viewModel.uiState.value.category == ScheduleSearchCategory.GROUPS &&
          viewModel.uiState.value.query == "ПИ-251" &&
          viewModel.uiState.value.resultsReady
      }
      compose.onNodeWithText("Институт цифры").assertIsDisplayed()
      val groupRow = hasText("ПИ-251") and hasClickAction() and hasSetTextAction().not()
      compose.onNode(groupRow).assertIsDisplayed()
      compose.onNode(groupRow).performClick()

      compose.runOnIdle {
        assertEquals(Choice(42, "ПИ-251", ScheduleKind.GROUP), chosen)
        assertFalse(viewModel.uiState.value.visible)
        assertEquals("ПИ-251", viewModel.uiState.value.query)
        assertEquals(ScheduleSearchCategory.GROUPS, viewModel.uiState.value.category)
      }
    } finally {
      store.clear()
      runBlocking { container.close() }
    }
  }

  @Test
  fun searchScreenShowsErrorStateAndRecoversOnRetryClick() {
    val failTeachers = AtomicBoolean(true)
    val clock = MutableNetworkClock()
    val container = createMockContainer(clock = clock) { path, _ ->
      when (path) {
        "/api/schedule/integration/teacherList" -> if (failTeachers.getAndSet(false)) {
          500 to "{}"
        } else {
          200 to """{"teacherList":[{"prepId":9,"fio":"Смирнов Алексей"}]}"""
        }

        "/api/schedule/integration/facultyList" -> 200 to """{"result":[]}"""

        else -> 404 to "{}"
      }
    }
    val store = ViewModelStore()
    try {
      container.authRepository.session = studentSession("student-search-retry")
      val viewModel = ViewModelProvider(store, container.searchViewModelFactory)[
        SearchViewModel::class.java,
      ]
      viewModel.openSearch()

      compose.setContent {
        val state by viewModel.uiState.collectAsStateWithLifecycle()
        val directory = rememberDirectoryState(state.query, state.category)
        ScheduleAppTheme(AppThemeMode.LIGHT, hasHeader = false) {
          ScheduleDirectory(
            state = state,
            directory = directory,
            onQueryChange = viewModel::updateQuery,
            onCategoryChange = viewModel::updateCategory,
            onRetry = viewModel::retry,
            onChoose = {},
          )
        }
      }

      compose.waitUntil(timeoutMillis = 5_000L) {
        viewModel.uiState.value.directoryLoading.isEmpty() &&
          viewModel.uiState.value.error != null
      }
      compose.onNodeWithText("Не удалось загрузить справочник").assertIsDisplayed()
      compose.onNodeWithText("Повторить").assertIsDisplayed()

      clock.advanceBy(2.minutes)
      compose.onNodeWithText("Повторить").performClick()

      compose.waitUntil(timeoutMillis = 5_000L) {
        viewModel.uiState.value.directoryLoading.isEmpty() &&
          viewModel.uiState.value.error == null &&
          viewModel.uiState.value.resultsReady &&
          viewModel.uiState.value.results.isNotEmpty()
      }
      compose.onNodeWithText("Смирнов Алексей").assertIsDisplayed()
    } finally {
      store.clear()
      runBlocking { container.close() }
    }
  }

  private fun studentSession(login: String): Session = Session(
    login = login,
    access = "access-$login",
    refresh = "refresh-$login",
    teacherName = null,
    accountType = AccountType.STUDENT,
  )

  private fun createMockContainer(
    clock: NetworkClock = SystemNetworkClock,
    respondTo: (String, String?) -> Pair<Int, String>,
  ): AppContainer {
    val policy = NetworkPolicy(maxConcurrentRequests = 4)
    val network = NetworkCoordinator(policy = policy, clock = clock, jitter = { 0 })
    val client = HttpClient(
      MockEngine { request ->
        val (status, body) = respondTo(request.url.encodedPath, request.url.parameters["facultyId"])
        respond(
          content = body,
          status = HttpStatusCode.fromValue(status),
          headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
        )
      },
    ) {
      expectSuccess = false
    }
    val api = EiosApi(
      androidVersion = "15",
      version = "test",
      baseUrl = "https://api-next.kemsu.ru/",
      client = client,
      coordinator = network,
      browser = false,
    )
    return AppContainer(
      policy = policy,
      clock = clock,
      network = network,
      networkStatus = StaticNetworkStatusProvider(ScheduleConnection(online = true)),
      api = api,
      localData = null,
      containerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
      viewModelScopeFactory = { CoroutineScope(SupervisorJob() + Dispatchers.Default) },
    )
  }

  private class MutableNetworkClock(initialEpochMillis: Long = 1_795_654_800_000L) : NetworkClock {
    private val epoch = AtomicLong(initialEpochMillis)
    private val timeSource = TestTimeSource()

    override val monotonic: TimeSource
      get() = timeSource

    override fun epochMillis(): Long = epoch.get()

    fun advanceBy(duration: Duration) {
      epoch.addAndGet(duration.inWholeMilliseconds)
      timeSource += duration
    }
  }
}
