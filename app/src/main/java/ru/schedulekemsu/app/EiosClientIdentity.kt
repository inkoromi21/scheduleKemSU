package ru.schedulekemsu.app

import android.content.Context
import android.os.Looper
import android.webkit.WebSettings
import io.ktor.http.HeadersBuilder
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.CancellationException

internal class EiosClientIdentity(
    androidVersion: String,
    appVersion: String,
    systemUserAgent: (() -> String?)? = null
) {
    // Resolve once, before any requests. Do not retain the provider or its Context.
    private val resolved = resolve(systemUserAgent)
    val usesFallback = resolved == null
    val userAgent = resolved ?: "KemsuSchedule/$appVersion (Android $androidVersion)"

    fun applyTo(headers: HeadersBuilder) {
        headers[HttpHeaders.UserAgent] = userAgent
    }

    companion object {
        fun androidUserAgent(context: Context): String? {
            // ScheduleRuntime is initialized by the ViewModel on the main thread.
            if (Looper.myLooper() != Looper.getMainLooper()) return null
            return WebSettings.getDefaultUserAgent(context.applicationContext)
        }

        private fun resolve(provider: (() -> String?)?): String? = try {
            // Avoid passing invalid control characters or non-ASCII values to OkHttp.
            provider?.invoke()?.takeIf { value ->
                value.isNotBlank() && value.all { it in ' '..'~' }
            }?.trim()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: RuntimeException) {
            // Missing, disabled or unsupported WebView provider.
            null
        } catch (_: LinkageError) {
            // WebView implementation or native library failed to load.
            null
        }
    }
}
