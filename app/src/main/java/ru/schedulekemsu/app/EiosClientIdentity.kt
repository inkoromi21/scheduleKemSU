package ru.schedulekemsu.app

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.WebSettings
import io.ktor.http.HeadersBuilder
import io.ktor.http.HttpHeaders
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException

/**
 * Single client-identity owner per [EiosApi] instance.
 *
 * Resolves the platform Android System WebView `User-Agent` once during initialization without
 * retaining [Context] or the provider lambda, so all HTTP requests (auth, JSON, photos) on any
 * thread reuse the cached value without re-initializing WebView. Sending the system WebView
 * `User-Agent` over Ktor/OkHttp is an operator-agreed header format only and does not turn the
 * client into a browser transport.
 *
 * When the system WebView is unavailable or returns an unsafe value, falls back to a sanitized
 * native application identifier (`KemsuSchedule/<appVersion> (Android <androidVersion>)`) and
 * never switches to a hardcoded browser string on network failures.
 */
internal class EiosClientIdentity(
  androidVersion: String,
  appVersion: String,
  systemUserAgent: (() -> String?)? = null,
) {
  // Resolve once before any requests. Do not retain the provider or its Context.
  private val resolved: String? = resolve(systemUserAgent)
  val usesFallback: Boolean = resolved == null
  val userAgent: String = resolved ?: buildFallbackUserAgent(appVersion, androidVersion)

  fun applyTo(headers: HeadersBuilder) {
    headers[HttpHeaders.UserAgent] = userAgent
  }

  companion object {
    private const val UNKNOWN_VERSION = "unknown"
    private const val MAX_VERSION_LENGTH = 64
    private const val MAX_USER_AGENT_LENGTH = 512
    private const val MAIN_THREAD_RESOLVE_TIMEOUT_MS = 2_000L

    /**
     * Reads the actual installed Android System WebView `User-Agent` via
     * [WebSettings.getDefaultUserAgent].
     *
     * Executes directly when already on the Android main thread, or dispatches once to the main
     * [Looper] with a bounded timeout when initialized from a background thread.
     */
    fun androidUserAgent(context: Context): String? {
      val appContext = context.applicationContext
      val mainLooper = Looper.getMainLooper() ?: return null
      return resolveOnMainThread(
        isMainThread = Looper.myLooper() == mainLooper,
        dispatchToMain = { action -> Handler(mainLooper).post(action) },
        read = { WebSettings.getDefaultUserAgent(appContext) },
      )
    }

    internal fun resolveOnMainThread(
      isMainThread: Boolean,
      dispatchToMain: (Runnable) -> Boolean,
      read: () -> String?,
      timeoutMs: Long = MAIN_THREAD_RESOLVE_TIMEOUT_MS,
    ): String? {
      if (isMainThread) return read()
      val result = AtomicReference<String?>()
      val failure = AtomicReference<Throwable?>()
      val latch = CountDownLatch(1)
      val posted = dispatchToMain(
        Runnable {
          try {
            result.set(read())
          } catch (error: Throwable) {
            failure.set(error)
          } finally {
            latch.countDown()
          }
        },
      )
      if (!posted) return null
      val completed = try {
        latch.await(timeoutMs, TimeUnit.MILLISECONDS)
      } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        return null
      }
      if (!completed) return null
      failure.get()?.let { throw it }
      return result.get()
    }

    private fun resolve(provider: (() -> String?)?): String? = try {
      // Avoid passing invalid control characters, non-ASCII, or oversized values to OkHttp.
      provider?.invoke()?.trim()?.takeIf { value ->
        value.isNotEmpty() &&
          value.length <= MAX_USER_AGENT_LENGTH &&
          value.all { ch -> ch in ' '..'~' }
      }
    } catch (cancelled: CancellationException) {
      throw cancelled
    } catch (_: RuntimeException) {
      // Missing, disabled, updating, or unsupported WebView provider.
      null
    } catch (_: LinkageError) {
      // WebView implementation or native library failed to load.
      null
    }

    private fun buildFallbackUserAgent(appVersion: String, androidVersion: String): String {
      val safeApp = sanitizeAppVersion(appVersion)
      val safeAndroid = sanitizeAndroidVersion(androidVersion)
      return "KemsuSchedule/$safeApp (Android $safeAndroid)"
    }

    private fun sanitizeAppVersion(raw: String): String {
      val trimmed = raw.trim()
      val valid = trimmed.isNotEmpty() &&
        trimmed.length <= MAX_VERSION_LENGTH &&
        trimmed.all(::isHttpTokenChar)
      return if (valid) trimmed else UNKNOWN_VERSION
    }

    private fun sanitizeAndroidVersion(raw: String): String {
      val trimmed = raw.trim()
      if (trimmed.isEmpty()) return UNKNOWN_VERSION
      val normalized = buildString(trimmed.length) {
        var previousSpace = false
        for (ch in trimmed) {
          if (ch == ' ') {
            if (!previousSpace) append(ch)
            previousSpace = true
          } else {
            append(ch)
            previousSpace = false
          }
        }
      }
      val valid = normalized.length <= MAX_VERSION_LENGTH &&
        normalized.all { ch -> ch in ' '..'~' && ch != '(' && ch != ')' && ch != '\\' }
      return if (valid) normalized else UNKNOWN_VERSION
    }

    private fun isHttpTokenChar(ch: Char): Boolean = ch in '0'..'9' ||
      ch in 'A'..'Z' ||
      ch in 'a'..'z' ||
      ch in "!#$%&'*+-.^_`|~"
  }
}
