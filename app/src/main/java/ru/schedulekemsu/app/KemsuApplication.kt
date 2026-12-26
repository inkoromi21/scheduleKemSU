package ru.schedulekemsu.app

import android.app.Application
import ru.schedulekemsu.app.di.AppContainer

class KemsuApplication : Application() {
  internal val appContainer: AppContainer by lazy { AppContainer.create(this) }
}
