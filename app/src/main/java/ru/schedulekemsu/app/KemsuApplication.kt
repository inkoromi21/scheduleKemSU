package ru.schedulekemsu.app

import android.app.Application
import ru.schedulekemsu.app.di.AppContainer

open class KemsuApplication : Application() {
  internal open val appContainer: AppContainer by lazy { AppContainer.create(this) }
}
