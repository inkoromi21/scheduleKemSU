package ru.schedulekemsu.app

import io.ktor.http.HeadersBuilder
import io.ktor.http.HttpHeaders
import java.util.Locale
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

internal class EiosAcceptLanguageTest {
  @Test
  fun formatsSingleLanguageWithoutFabricatingBaseTagOrWeights() {
    assertEquals("ru-RU", EiosAcceptLanguage.format(listOf("ru-RU")))
    assertEquals("en-US", EiosAcceptLanguage.format(listOf("en-US")))
    assertEquals("ru", EiosAcceptLanguage.format(listOf("ru")))
    assertEquals("zh-Hans-CN", EiosAcceptLanguage.format(listOf("zh-Hans-CN")))
    assertEquals("es-419", EiosAcceptLanguage.format(listOf("es-419")))
  }

  @Test
  fun preservesOrderAndFormatsDecreasingQWeightsIndependentlyOfDecimalSeparator() {
    val previousDefault = Locale.getDefault()
    try {
      // Russian locale uses ',' as decimal separator; HTTP q-weights must always use '.'.
      Locale.setDefault(Locale.forLanguageTag("ru-RU"))
      assertEquals(
        "ru-RU,en-US;q=0.9",
        EiosAcceptLanguage.format(listOf("ru-RU", "en-US")),
      )
      assertEquals(
        "en-US,ru-RU;q=0.9",
        EiosAcceptLanguage.format(listOf("en-US", "ru-RU")),
      )
      assertEquals(
        "en-US,de-DE;q=0.9,ru-RU;q=0.8,fr-FR;q=0.7",
        EiosAcceptLanguage.format(listOf("en-US", "de-DE", "ru-RU", "fr-FR")),
      )
    } finally {
      Locale.setDefault(previousDefault)
    }
  }

  @Test
  fun deduplicatesCaseInsensitivelyKeepingFirstOccurrence() {
    assertEquals(
      "ru-RU,en-US;q=0.9",
      EiosAcceptLanguage.format(listOf("ru-RU", "RU-ru", "en-US", "en-us", "ru-RU")),
    )
  }

  @Test
  fun excludesEmptyUndefinedControlCharsAndMalformedTags() {
    val noisy = listOf(
      null,
      "",
      "   ",
      "und",
      "UND",
      "und-RU",
      "*",
      "ru_RU",
      "ru;q=0.9",
      "ru-RU\r\nX-Injected: 1",
      "en-US\n",
      "en\u0000US",
      "en\u007fUS",
      "русский",
      "123",
      "12-RU",
      "a",
      "-ru",
      "ru-",
      "ru--RU",
      "en-u",
      "en-" + "a".repeat(9),
      "en-" + "abcd-".repeat(8) + "efgh",
      "  en-US  ",
      "ru-RU",
    )
    assertEquals("en-US,ru-RU;q=0.9", EiosAcceptLanguage.format(noisy))
  }

  @Test
  fun returnsNullWhenNoValidPreferencesExist() {
    assertNull(EiosAcceptLanguage.format(emptyList()))
    assertNull(EiosAcceptLanguage.format(listOf(null, "", "  ", "und", "und-Latn", "ru\r\n")))
    assertEquals(
      ResolvedAcceptLanguage(null, AcceptLanguageSource.ABSENT),
      EiosAcceptLanguage.resolve(
        appLanguageTags = { listOf("und", "") },
        systemLanguageTags = { listOf("invalid_tag", "bad\n") },
      ),
    )
  }

  @Test
  fun enforcesLanguageCountAndHeaderLengthCapsWithoutReordering() {
    val many = listOf("ru-RU", "en-US", "de-DE", "fr-FR", "es-ES", "it-IT", "ja-JP")
    assertEquals(
      "ru-RU,en-US;q=0.9,de-DE;q=0.8,fr-FR;q=0.7,es-ES;q=0.6",
      EiosAcceptLanguage.format(many),
    )

    val longTags = listOf(
      "zh-Hans-CN-variant1",
      "sr-Cyrl-RS-variant2",
      "az-Latn-AZ-variant3",
      "uz-Cyrl-UZ-variant4",
      "bs-Latn-BA-variant5",
      "ru",
    )
    val capped = EiosAcceptLanguage.format(longTags, maxLanguages = 6, maxHeaderLength = 48)
    assertEquals("zh-Hans-CN-variant1,sr-Cyrl-RS-variant2;q=0.9", capped)
    assertTrue(checkNotNull(capped).length <= 48)
    assertFalse(capped.contains("ru"))

    assertNull(EiosAcceptLanguage.format(listOf("ru-RU", "ru"), maxHeaderLength = 4))
  }

  @Test
  fun resolvesPriorityAppOverSystemOverAbsentAndHandlesFailures() {
    assertEquals(
      ResolvedAcceptLanguage("en-US", AcceptLanguageSource.APP),
      EiosAcceptLanguage.resolve(
        appLanguageTags = { listOf("en-US") },
        systemLanguageTags = { listOf("ru-RU") },
      ),
    )
    assertEquals(
      ResolvedAcceptLanguage("ru-RU,en-US;q=0.9", AcceptLanguageSource.SYSTEM),
      EiosAcceptLanguage.resolve(
        appLanguageTags = { emptyList() },
        systemLanguageTags = { listOf("ru-RU", "en-US") },
      ),
    )
    assertEquals(
      ResolvedAcceptLanguage("ru-RU", AcceptLanguageSource.SYSTEM),
      EiosAcceptLanguage.resolve(
        appLanguageTags = { throw IllegalStateException("LocaleManager unavailable") },
        systemLanguageTags = { listOf("ru-RU") },
      ),
    )
    assertEquals(
      ResolvedAcceptLanguage(null, AcceptLanguageSource.ABSENT),
      EiosAcceptLanguage.resolve(
        appLanguageTags = { emptyList() },
        systemLanguageTags = { throw UnsatisfiedLinkError("broken locale") },
      ),
    )
    assertThrows(CancellationException::class.java) {
      EiosAcceptLanguage.resolve(
        appLanguageTags = { throw CancellationException("cancelled") },
        systemLanguageTags = { listOf("ru-RU") },
      )
    }
  }

  @Test
  fun applyToReplacesOrRemovesAcceptLanguageWithoutDuplicates() {
    var current = ResolvedAcceptLanguage("ru-RU,en-US;q=0.9", AcceptLanguageSource.SYSTEM)
    val identity = EiosClientIdentity(
      androidVersion = "15",
      appVersion = "1.0.0",
      acceptLanguageProvider = { current },
    )
    val headers = HeadersBuilder().apply {
      append(HttpHeaders.AcceptLanguage, "stale-1")
      append(HttpHeaders.AcceptLanguage, "stale-2")
    }

    identity.applyTo(headers)
    assertEquals(listOf("ru-RU,en-US;q=0.9"), headers.getAll(HttpHeaders.AcceptLanguage))

    current = ResolvedAcceptLanguage(null, AcceptLanguageSource.ABSENT)
    identity.applyTo(headers)
    assertNull(headers.getAll(HttpHeaders.AcceptLanguage))
  }

  @Test
  fun validatesFormattedHeaderForAnonymizedDiagnostics() {
    assertTrue(EiosAcceptLanguage.isValidFormattedHeader("ru-RU"))
    assertTrue(EiosAcceptLanguage.isValidFormattedHeader("ru-RU,en-US;q=0.9,de-DE;q=0.8"))
    assertFalse(EiosAcceptLanguage.isValidFormattedHeader(""))
    assertFalse(EiosAcceptLanguage.isValidFormattedHeader("ru-RU;q=0,9"))
    assertFalse(EiosAcceptLanguage.isValidFormattedHeader("ru-RU,secret-header-value"))
    assertFalse(EiosAcceptLanguage.isValidFormattedHeader("ru-RU\r\nEvil: 1"))
  }
}
