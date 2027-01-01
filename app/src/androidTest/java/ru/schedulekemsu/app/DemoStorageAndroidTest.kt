package ru.schedulekemsu.app

import android.Manifest
import android.content.pm.PackageManager
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

internal class DemoStorageAndroidTest : StorageFixture() {
  @Test
  fun isolatedAppRestoresOfflineClearsCacheAndSeparatesAccounts() = runBlocking {
    val application = context.applicationContext as DemoApplication
    assertEquals(
      PackageManager.PERMISSION_DENIED,
      context.checkSelfPermission(Manifest.permission.INTERNET),
    )
    val initial = application.createGraph()
    try {
      checkNotNull(initial.authRepository.login("demo1", "demo"))
      val tables = initial.ownScheduleRepository.refreshSchedules(null)
      assertEquals("ДЕМО-101", tables.single().choice.name)
      checkNotNull(initial.localData).saveSchedules("demo1", tables)
      val profile = initial.profileRepository.profile(null, false, {}) {}
      assertTrue(!profile.photo.isNullOrEmpty())
    } finally {
      initial.close()
    }
    val restored = application.createGraph()
    try {
      application.demo.select(DemoMode.OFFLINE)
      assertEquals("demo1", restored.authRepository.restoreStoredSession()?.login)
      val store = checkNotNull(restored.localData)
      assertEquals("ДЕМО-101", store.readSchedules("demo1").single().choice.name)
      restored.settingsRepository.clearCachedData("demo1")
      assertTrue(store.readSchedules("demo1").isEmpty())
      assertEquals("demo1", store.readSession()?.login)
      application.demo.select(DemoMode.ONLINE)
      restored.authRepository.logout()
      assertNull(store.readSession())
      checkNotNull(restored.authRepository.login("demo2", "demo"))
      assertTrue(store.readSchedules("demo2").isEmpty())
      val next = restored.ownScheduleRepository.refreshSchedules(null)
      assertEquals("ДЕМО-102", next.single().choice.name)
    } finally {
      application.demo.select(DemoMode.ONLINE)
      restored.close()
    }
  }
}
