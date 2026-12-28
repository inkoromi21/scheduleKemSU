package ru.schedulekemsu.app

import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import ru.schedulekemsu.app.di.AppContainer
import ru.schedulekemsu.app.domain.model.AppThemeMode
import ru.schedulekemsu.app.presentation.settings.SettingsViewModel

@RunWith(AndroidJUnit4::class)
internal class AppContainerAndroidTest {
  private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

  @Test
  fun kemsuApplicationOwnsSingleAppContainerInstanceAndPreservesItAcrossAccesses() {
    val app = context.applicationContext
    assertTrue("Expected KemsuApplication, got ${app.javaClass.name}", app is KemsuApplication)
    val kemsuApp = app as KemsuApplication

    val first = kemsuApp.appContainer
    val second = kemsuApp.appContainer
    assertSame(first, second)
    assertSame(first.sessionManager, second.sessionManager)
    assertSame(first.network, second.network)
    assertSame(first.requestGate, second.requestGate)
    assertSame(first.localData, second.localData)
    assertSame(first.cacheStore, second.cacheStore)
    assertSame(first.authorizedClient, second.authorizedClient)
    val directory = second.ownScheduleRepository.javaClass.getDeclaredField("directoryRepository")
    directory.isAccessible = true
    assertSame(first.directoryRepository, directory.get(second.ownScheduleRepository))
    val settings = second.localSessionRestorer.javaClass.getDeclaredField("settingsRepository")
    settings.isAccessible = true
    assertSame(first.settingsRepository, settings.get(second.localSessionRestorer))
  }

  @Test
  fun factoryCreatesSettingsViewModelAndPreservesThemeAcrossSimulatedActivityRecreation() =
    runBlocking {
      val container = AppContainer.create(context)
      try {
        val originalTheme = container.settingsRepository.theme.value
        try {
          val firstStore = ViewModelStore()
          val firstVm = ViewModelProvider(firstStore, container.settingsViewModelFactory)[
            SettingsViewModel::class.java,
          ]
          container.settingsRepository.setTheme(AppThemeMode.DARK)
          assertEquals(AppThemeMode.DARK, firstVm.theme.value)

          // Simulating Activity recreation with a fresh ViewModelStore over the SAME AppContainer.
          firstStore.clear()
          val secondStore = ViewModelStore()
          val secondVm = ViewModelProvider(secondStore, container.settingsViewModelFactory)[
            SettingsViewModel::class.java,
          ]
          assertEquals(AppThemeMode.DARK, secondVm.theme.value)
          secondStore.clear()
        } finally {
          container.settingsRepository.setTheme(originalTheme)
        }
      } finally {
        container.close()
      }
    }
}
