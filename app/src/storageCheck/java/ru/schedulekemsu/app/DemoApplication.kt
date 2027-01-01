package ru.schedulekemsu.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import java.io.ByteArrayOutputStream
import ru.schedulekemsu.app.data.settings.AppearanceSettings
import ru.schedulekemsu.app.di.AppContainer

/** Only StorageCheck selects this graph. All persistent stores use the isolated app UID. */
class DemoApplication : KemsuApplication() {
  internal val demo = DemoTransport(avatar = ::avatar)

  internal override val appContainer: AppContainer by lazy { createGraph() }

  internal fun createGraph(): AppContainer {
    val policy = NetworkPolicy()
    val clock = SystemNetworkClock
    val network = NetworkCoordinator(policy, clock, PreferencesLimitStore(this))
    return AppContainer(
      policy = policy,
      clock = clock,
      network = network,
      networkStatus = demo.status,
      api = demo.api(network),
      localData = LocalData(this),
      appearanceStore = AppearanceSettings(this),
    )
  }
}

/** Shell-only scenario selection. No credentials, URLs or response bodies are accepted. */
class DemoScenarioReceiver : BroadcastReceiver() {
  override fun onReceive(context: Context, intent: Intent) {
    val mode = DemoMode.entries.firstOrNull { it.name == intent.getStringExtra("mode") } ?: return
    (context.applicationContext as DemoApplication).demo.select(mode)
  }
}

private fun avatar(account: Int): ByteArray {
  val image = Bitmap.createBitmap(192, 192, Bitmap.Config.ARGB_8888)
  try {
    val canvas = Canvas(image)
    canvas.drawColor(
      Color.parseColor(
        if (account == 1) {
          "#136689"
        } else {
          "#93485D"
        }
      )
    )
    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    canvas.drawCircle(96f, 69f, 37f, paint)
    canvas.drawCircle(96f, 192f, 73f, paint)
    return ByteArrayOutputStream().use { output ->
      check(image.compress(Bitmap.CompressFormat.PNG, 100, output))
      output.toByteArray()
    }
  } finally {
    image.recycle()
  }
}
