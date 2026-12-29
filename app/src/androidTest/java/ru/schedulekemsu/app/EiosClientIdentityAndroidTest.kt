package ru.schedulekemsu.app

import android.os.Bundle
import android.webkit.WebSettings
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
internal class EiosClientIdentityAndroidTest {
  @Test
  fun resolvesActualSystemWebViewUserAgentOnMainAndBackgroundThreads() {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val appContext = instrumentation.targetContext.applicationContext

    val fromBackground = EiosClientIdentity.androidUserAgent(appContext)
    val fromMainRef = AtomicReference<String?>()
    val directWebViewRef = AtomicReference<String?>()
    instrumentation.runOnMainSync {
      fromMainRef.set(EiosClientIdentity.androidUserAgent(appContext))
      directWebViewRef.set(WebSettings.getDefaultUserAgent(appContext))
    }

    val fromMain = fromMainRef.get()
    val directWebView = directWebViewRef.get()
    assertNotNull(fromMain)
    assertNotNull(fromBackground)
    assertEquals(directWebView, fromMain)
    assertEquals(fromMain, fromBackground)

    val resolved = checkNotNull(fromMain)
    assertTrue(resolved.isNotBlank())
    assertTrue(resolved.all { ch -> ch in ' '..'~' })

    val identity = EiosClientIdentity("15", "1.0.0") { fromBackground }
    assertFalse(identity.usesFallback)
    assertEquals(resolved, identity.userAgent)

    instrumentation.sendStatus(
      0,
      Bundle().apply { putString("system_user_agent", resolved) },
    )
  }
}
