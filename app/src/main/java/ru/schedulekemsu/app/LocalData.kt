package ru.schedulekemsu.app

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.system.Os
import android.system.OsConstants
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import okio.ByteString.Companion.encodeUtf8
import ru.schedulekemsu.app.room.RoomUniversityStorage
import ru.schedulekemsu.app.room.UniversityRoomDatabase
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.security.KeyStore
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

internal class AuthStorageUnavailable : Exception(
  "Защищённое хранилище недоступно. Попробуйте ещё раз.",
)

internal class AuthSessionLost : Exception(
  "Сохранённая сессия повреждена или её ключ недоступен. Войдите в ЭИОС снова.",
)

@Serializable
private data class GroupSemesterChange(val semesterId: Int, val observedDay: Int)

@Serializable
private data class AccountSchedules(
    val login: String,
    val tables: List<ScheduleSnapshot> = emptyList(),
    val groups: List<OwnGroup> = emptyList(),
    val groupSemesterChanges: Map<Int, List<GroupSemesterChange>> = emptyMap(),
    val profile: UserProfile? = null,
    val profileUpdatedAt: Long? = null,
    val selectedSubgroups: Map<Int, Int> = emptyMap(),
    // Opaque legacy payload. Preserve order and unknown fields without interpreting entries.
    val favorites: JsonElement? = null
)

private class AccountGeneration(val login: String?) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<AccountGeneration>
}

private class CacheGeneration : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<CacheGeneration>
}

/** Reads authenticated payloads only. Legacy preferences historically allowed extra keys. */
internal fun decodeStoredSession(
  plaintext: ByteArray,
  fromPreferences: Boolean,
): Pair<Session, Boolean> {
  val record = try {
    Json.parseToJsonElement(plaintext.decodeToString()) as? JsonObject
  } catch (error: SerializationException) {
    throw sanitizeLocalStorageCause(error)
  } ?: throw authStorageUnavailable(IllegalStateException("Invalid stored session payload"))
  val obsolete = record["password"]
  if (obsolete != null && obsolete != JsonNull) {
    check(obsolete is JsonPrimitive && obsolete.isString)
  }
  val decoder = if (fromPreferences) Json { ignoreUnknownKeys = true } else Json
  val session = try {
    decoder.decodeFromJsonElement<Session>(JsonObject(record - "password"))
  } catch (error: SerializationException) {
    throw sanitizeLocalStorageCause(error)
  }
  check(session.login.isNotBlank())
  check(session.userId == null || session.userId > 0)
  check(session.role != AccountType.STUDENT || session.teacherName == null)
  return session to (fromPreferences || obsolete != null)
}

internal class LocalData(
    private val context: Context,
    universityFactory: () -> UniversityStorage = { RoomUniversityStorage(UniversityRoomDatabase.openApplication(context)) }
) : Closeable {
    private val sessionFile by lazy { File(context.noBackupFilesDir, "eios-session.bin") }
    private val pendingFile by lazy { File(context.noBackupFilesDir, "eios-session.tmp") }
    private val logoutMarker by lazy { File(context.noBackupFilesDir, "account-logout.pending") }
    private val scheduleFile by lazy { File(context.noBackupFilesDir, "account-schedules.bin") }
    private val pendingScheduleFile by lazy { File(context.noBackupFilesDir, "account-schedules.tmp") }
    private val sharedStore = lazy(universityFactory)
    private val university by sharedStore
    private var closed = false

    // The runtime owns this handle for the process lifetime. Explicit teardown runs on a worker.
    override fun close() = synchronized(LOCK) {
        if (!closed) {
            closed = true
            if (sharedStore.isInitialized()) university.close()
        }
    }

    // One lock order for personal files, Room transactions, cleanup and close. No suspensions
    // under the lock. A cancelled worker already inside Room must finish before cleanup proceeds.
    private suspend fun <T> storageIO(action: () -> T): T = withContext(Dispatchers.IO) {
        val caller = currentCoroutineContext()
        synchronized(LOCK) {
            caller.ensureActive()
            check(!closed) { "Local storage closed" }
            action()
        }
    }

    private suspend fun <T> sharedWrite(started: CoroutineContext = accountContext, action: () -> T): T {
        val caller = currentCoroutineContext()
        val account = caller[AccountGeneration] ?: started[AccountGeneration]
        val cache = caller[CacheGeneration] ?: started[CacheGeneration]
        return storageIO {
            if (account !== activeGeneration || cache !== cacheGeneration) {
                throw CancellationException("Obsolete storage operation")
            }
            action()
        }
    }

    @Volatile private var generation = activeGeneration
    // Capture when starting account work, before waiting for a response or a writer lock.
    val accountContext: CoroutineContext get() = generation + cacheGeneration

  suspend fun <T> withCapturedGeneration(captured: CoroutineContext, block: suspend () -> T): T {
    val caller = currentCoroutineContext()
    val accountElement =
      if (caller[AccountGeneration] == null) captured[AccountGeneration] else null
    val cacheElement =
      if (caller[CacheGeneration] == null) captured[CacheGeneration] else null
    val merged = (accountElement ?: EmptyCoroutineContext) + (cacheElement ?: EmptyCoroutineContext)
    return if (merged === EmptyCoroutineContext) block() else withContext(merged) { block() }
  }

    private fun bindAccount(login: String?, newSession: Boolean = false) {
        if (newSession || login == null || activeGeneration.login != login) {
            activeGeneration = AccountGeneration(login)
        }
        generation = activeGeneration
    }

    private suspend fun <T> accountStorage(
        login: String, started: CoroutineContext = accountContext, action: () -> T
    ): T = accountIO(login, started) { privateData(action) }

    // Keep Room failures distinct from failures of the encrypted container.
    private suspend fun <T> accountIO(
        login: String, started: CoroutineContext = accountContext, action: () -> T
    ): T {
        val caller = currentCoroutineContext()
        val expected = caller[AccountGeneration] ?: checkNotNull(started[AccountGeneration])
        val cache = caller[CacheGeneration] ?: started[CacheGeneration]
        return storageIO {
            privateData {
                check(expected === activeGeneration && expected.login == login)
                if (cache !== cacheGeneration) throw CancellationException("Obsolete cache operation")
                check(!logoutMarker.exists() && sessionFile.exists())
            }
            action()
        }
    }

    private val profileStudyRevision = MutableStateFlow(0)
    val profileStudyChanges = profileStudyRevision.asStateFlow()
    private val cache get() = context.getSharedPreferences(ACCOUNT_SCHEDULE_CACHE, Context.MODE_PRIVATE)
    private val legacy get() = context.getSharedPreferences(LEGACY_PREFS, Context.MODE_PRIVATE)
    private val subgroupPreferences get() = context.getSharedPreferences(SUBGROUP_PREFERENCES, Context.MODE_PRIVATE)

    suspend fun readSession(): Session? = authStorage {
        if (logoutMarker.exists()) {
            finishLogout()
            return@authStorage null
        }
        deleteIfPresent(pendingFile)
        try {
            if (sessionFile.exists()) {
                val data = sessionFile.readBytes()
                if (data.firstOrNull() != FORMAT_VERSION) throw InvalidSession()
        decodeSession(data, offset = 1, alias = KEY_ALIAS)
            } else {
                val saved = legacy.all[LEGACY_SESSION]
                if (saved == null) {
                    clearAccountData()
                    null
                } else {
                    if (saved !is String) throw InvalidSession()
                    val bytes = try {
                        Base64.decode(saved, Base64.NO_WRAP)
          } catch (error: IllegalArgumentException) {
            throw InvalidSession(sanitizeLocalStorageCause(error))
                    }
          decodeSession(bytes, offset = 0, alias = LEGACY_SESSION)
                }
            }
    } catch (error: InvalidSession) {
            clearAccountData()
      throw authSessionLost(error.cause)
        }
    }

    suspend fun saveSession(session: Session) {
        val expected = currentCoroutineContext()[AccountGeneration] ?: generation
        authStorage {
            check(!logoutMarker.exists() && expected === activeGeneration)
            val newSession = !sessionFile.exists()
            check(newSession || expected.login == null || expected.login == session.login)
            writeSession(session)
            bindAccount(session.login, newSession)
        }
    }

    suspend fun cacheUsage(login: String): CacheUsage = accountIO(login) {
        val account = privateData { migrateScheduleCache(login) }
        val shared = university.cacheSizeBytes()
        val temporary = context.cacheDir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        val photos = account.profile?.photo?.let { Base64.decode(it, Base64.NO_WRAP).size.toLong() } ?: 0L
        CacheUsage(shared, scheduleFile.length() + pendingScheduleFile.length(), photos, temporary)
    }

    // Called after timetable downloads and other cache writers have stopped.
    suspend fun clearCachedData(login: String) {
        accountIO(login) {
            val account = privateData { migrateScheduleCache(login) }
            try {
                university.clearCachedData()
                privateData {
                    writeAccountSchedules(account.copy(tables = emptyList(), groups = emptyList(),
                        groupSemesterChanges = emptyMap(), profile = null, profileUpdatedAt = null))
                }
                // Only disposable files. Never remove preferences or noBackupFilesDir wholesale.
                context.cacheDir.listFiles().orEmpty().forEach { file -> check(file.deleteRecursively()) }
            } finally {
                // Invalidate writers started before OR during cleanup, even after a partial failure.
                cacheGeneration = CacheGeneration()
            }
        }
    }

    suspend fun readProfile(login: String): UserProfile? = accountStorage(login) {
        migrateScheduleCache(login).profile
    }

    suspend fun saveProfile(login: String, profile: UserProfile) = accountStorage(login) {
        val account = migrateScheduleCache(login)
        writeAccountSchedules(account.copy(profile = profile))
    }

    suspend fun markProfileUpdated(login: String, updatedAt: Long) = accountStorage(login) {
        val account = migrateScheduleCache(login)
        writeAccountSchedules(account.copy(profileUpdatedAt = updatedAt))
    }

    suspend fun readProfileUpdatedAt(login: String): Long? = accountStorage(login) {
        migrateScheduleCache(login).profileUpdatedAt
    }

    suspend fun readSchedules(login: String): List<TimeTable> = accountStorage(login) {
        deleteIfPresent(pendingScheduleFile)
        val account = migrateScheduleCache(login)
        account.tables.mapNotNull { table ->
            try {
                if (!table.personal || table.kind != ScheduleKind.GROUP) return@mapNotNull table.table()
                val changes = account.groupSemesterChanges[table.id].orEmpty()
                val index = changes.indexOfLast { it.semesterId == table.semesterId }
                val start = changes.getOrNull(index)?.observedDay
                val end = changes.getOrNull(index + 1)?.observedDay?.minus(1)
                table.copy(
                    firstDay = start?.let { maxOf(table.firstDay ?: it, it) } ?: table.firstDay,
                    lastDay = end?.let { minOf(table.lastDay ?: it, it) } ?: table.lastDay
                ).table()
            } catch (_: SerializationException) {
                null
            }
        }.groupBy { it.choice.key }.values.mapNotNull { it.currentPeriodTable() }
    }.let { tables ->
        storageIO {
            tables.map { table ->
                if (!table.snapshot.personal || table.choice.kind != ScheduleKind.GROUP) return@map table
                optionalSharedRead("subgroup_observations", table) {
                    university.schedule(table.choice)?.let(table::withSubgroupObservations) ?: table
                }
            }
        }
    }

    suspend fun saveSchedules(login: String, tables: List<TimeTable>) {
        val started = accountContext
        val (personal, shared) = tables.partition { it.snapshot.personal }
        if (personal.isNotEmpty()) accountStorage(login, started) {
            val account = migrateScheduleCache(login)
            writeAccountSchedules(account.copy(
                tables = mergeSchedules(account.tables, personal.map(TimeTable::snapshotForPersonalCache))
            ))
        }
        if (shared.isNotEmpty()) sharedWrite(started) {
            check(started[AccountGeneration]?.login == login)
            university.saveSchedules(shared)
        }
    }

    suspend fun readOwnGroups(login: String): List<OwnGroup> = accountStorage(login) {
        migrateScheduleCache(login).groups
    }

    suspend fun readProfileStudies(login: String): List<ProfileStudy> {
        val groups = readOwnGroups(login)
        return storageIO {
            groups.map { group ->
                val institute = group.instituteName?.trim()?.takeIf(String::isNotEmpty)
                    ?: optionalSharedRead("institute", null) { university.instituteName(group.id, group.instituteId) }
        ProfileStudy(
          group = group.name,
          institute = institute,
          course = group.studyYear?.takeIf { it > 0 },
          serverGroupId = group.id.takeIf { it > 0 },
        )
            }
        }
    }

    suspend fun saveOwnGroups(login: String, groups: List<OwnGroup>) = accountStorage(login) {
        val account = migrateScheduleCache(login)
        val changes = account.groupSemesterChanges.toMutableMap()
        for (group in groups) {
            val current = group.semesterId ?: continue
            val previous = account.groups.firstOrNull { it.id == group.id }?.semesterId
                ?: account.tables.firstOrNull { it.personal && it.kind == ScheduleKind.GROUP && it.id == group.id }?.semesterId
            if (previous != null && previous != current) {
                changes[group.id] = changes[group.id].orEmpty() + GroupSemesterChange(current, kemerovoDay())
            }
        }
        val previousGroups = account.groups.associateBy(OwnGroup::id)
        val preservedGroups = groups.map { group ->
            val previous = previousGroups[group.id]
            if (previous != null && (group.instituteId == null || group.instituteId == previous.instituteId)) {
                group.copy(
                    instituteId = group.instituteId
                        ?: previous.instituteId.takeIf {
                            group.instituteName.isNullOrBlank() ||
                                group.instituteName?.trim() == previous.instituteName?.trim()
                        },
                    instituteName = group.instituteName?.takeIf(String::isNotBlank) ?: previous.instituteName
                )
            } else group
        }
        val updated = account.copy(groups = preservedGroups, groupSemesterChanges = changes)
        if (updated != account) {
            writeAccountSchedules(updated)
            profileStudyRevision.update { it + 1 }
        }
    }

    suspend fun selectedSubgroups(login: String): Map<Int, Int> {
        if (generation.login == null) return emptyMap()
        return accountStorage(login) { readSubgroupPreferences(subgroupPreferenceKey(login), login) }
    }

    suspend fun setSelectedSubgroup(login: String, groupId: Int, subgroupId: Int?): Map<Int, Int> = accountStorage(login) {
        val key = subgroupPreferenceKey(login)
        val current = readSubgroupPreferences(key, login)
        val updated = if (subgroupId == null) current - groupId else current + (groupId to subgroupId)
        writeSubgroupPreferences(key, updated)
        updated
    }

    private fun subgroupPreferenceKey(login: String) = login.encodeUtf8().sha256().hex()

    private fun readSubgroupPreferences(key: String, login: String): Map<Int, Int> {
        subgroupPreferences.getString(key, null)?.let { return Json.decodeFromString(it) }
        val previous = readAccountSchedules(login).selectedSubgroups
        if (previous.isNotEmpty()) writeSubgroupPreferences(key, previous)
        return previous
    }

    private fun writeSubgroupPreferences(key: String, subgroups: Map<Int, Int>) {
        // An empty selection also supersedes any selection left in the old cache.
        check(subgroupPreferences.edit().putString(key, Json.encodeToString(subgroups)).commit())
    }

    suspend fun saveUniversityCatalog(
        catalog: Catalog, faculty: Int?, entries: List<CatalogEntry>
    ) = sharedWrite {
        university.saveCatalog(catalog, faculty, entries)
        if (catalog == Catalog.FACULTIES || catalog == Catalog.GROUPS) profileStudyRevision.update { it + 1 }
    }

    suspend fun universityChoices(catalog: Catalog, query: String = "", faculty: Int? = null) =
        storageIO { university.choices(catalog, query, faculty) }

    suspend fun universitySchedule(choice: Choice) = storageIO { university.schedule(choice) }

    // Only optional enrichment of private data may degrade. Never report a failed write as success.
    private inline fun <T> optionalSharedRead(operation: String, fallback: T, read: () -> T): T =
        try {
            read()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Log.w("KemsuStorage", "$operation unavailable: ${failure.javaClass.simpleName}")
            fallback
        }

    suspend fun cachedCalendar(): LocalAcademicCalendar = storageIO {
        LocalAcademicCalendar(
            optionalSharedRead("academic_period", null) { university.activePeriod() },
            optionalSharedRead("academic_weeks", emptyMap()) { university.observedWeeks() }
        )
    }

    suspend fun activeAcademicPeriod() = storageIO { university.activePeriod() }

    suspend fun observeAcademicPeriod(period: AcademicPeriod) =
        sharedWrite { university.observePeriod(period) }

    suspend fun observedAcademicWeeks() = storageIO { university.observedWeeks() }

    suspend fun saveObservedAcademicWeek(week: ObservedAcademicWeek) =
        sharedWrite { university.saveObservedWeek(week) }

    suspend fun scheduleDirectory(kind: ScheduleKind) =
        storageIO { university.directory(kind) }

    suspend fun directoryUpdatedAt(catalog: Catalog) =
        storageIO { university.directoryUpdatedAt(catalog) }

    suspend fun markDirectoryUpdated(catalog: Catalog, completedAt: Long) =
        sharedWrite { university.markDirectoryUpdated(catalog, completedAt) }

    suspend fun completeDirectory(catalog: Catalog, ids: Set<Int>, completedAt: Long) =
        sharedWrite { university.completeDirectory(catalog, ids, completedAt) }

    suspend fun relatedSchedules(name: String, kind: ScheduleKind, known: List<TimeTable>): List<Choice> =
        storageIO {
            val directory = university.directory(kind).map(ScheduleDirectoryEntry::choice)
            participantMatches(name, kind, directory + known.map(TimeTable::choice))
        }

    suspend fun universityLessonsOn(choice: Choice, day: Int): List<Lesson>? = storageIO {
        university.schedule(choice, weekdayIndex(day) + 1)?.lessonsOn(day, university.activePeriod())
    }

    private fun mergeSchedules(previous: List<ScheduleSnapshot>, incoming: List<ScheduleSnapshot>) =
        (incoming + previous).sortedWith(compareByDescending<ScheduleSnapshot> { it.receivedAt ?: 0L }
            .thenByDescending { it.savedAt })
            .distinctBy { listOf(it.kind, it.id, it.periodKey, it.semesterId, it.sourceWeekId, it.personal) }

    private fun migrateScheduleCache(login: String): AccountSchedules {
        val account = readAccountSchedules(login)
        val legacyEntries = legacy.all
        val hashedLogin = login.encodeUtf8().sha256().hex()
        val mixedCache = cache.all[SCHEDULE] as? String
        val olderCache = (legacyEntries["schedule-v2:$hashedLogin"] ?: legacyEntries["schedule:$login"]) as? String
        if (mixedCache == null && olderCache == null && legacyEntries.isEmpty()) return account

        // Neither cache proves that a timetable is shared university data.
        val imported = listOfNotNull(mixedCache, olderCache).flatMap { encoded ->
            val array = try {
                Json.parseToJsonElement(encoded) as? JsonArray
            } catch (_: SerializationException) {
                null
            }
            array.orEmpty().mapNotNull { entry ->
                try {
                    Json.decodeFromJsonElement<ScheduleSnapshot>(entry)
                } catch (_: SerializationException) {
                    null
                }
            }
        }
        val migrated = account.copy(tables = mergeSchedules(account.tables, imported))
        if (migrated != account) writeAccountSchedules(migrated)
        check(context.deleteSharedPreferences(ACCOUNT_SCHEDULE_CACHE))
        dropLegacyPreferences()
        return migrated
    }

    private val accountSchedulesJson = Json { ignoreUnknownKeys = true }
    private fun readAccountSchedules(login: String): AccountSchedules {
        if (!scheduleFile.exists()) return AccountSchedules(login)
        val bytes = scheduleFile.readBytes()
    if (bytes.firstOrNull() != FORMAT_VERSION ||
      bytes.getOrNull(1)?.toInt() != 12 ||
      bytes.size <= 30
    ) {
      throw InvalidSession(IllegalStateException("Invalid local schedule cache format"))
    }
    val key = keyStore().getKey(KEY_ALIAS, null) as? SecretKey
      ?: throw InvalidSession(IllegalStateException("Missing local schedule cache key"))
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes, 2, 12))
        cipher.updateAAD(SCHEDULE_AAD)
        val payload = cipher.doFinal(bytes, 14, bytes.size - 14)
        return try {
      val decoded = try {
        accountSchedulesJson.decodeFromString<AccountSchedules>(payload.decodeToString())
      } catch (error: SerializationException) {
        throw sanitizeLocalStorageCause(error)
      }
      decoded.also { check(it.login == login) }
        } finally {
            payload.fill(0)
        }
    }

    private fun writeAccountSchedules(account: AccountSchedules) {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, encryptionKey())
        cipher.updateAAD(SCHEDULE_AAD)
        val payload = accountSchedulesJson.encodeToString(account).encodeToByteArray()
        val encrypted = try {
            cipher.doFinal(payload)
        } finally {
            payload.fill(0)
        }
        writeEncryptedFile(scheduleFile, pendingScheduleFile, cipher.iv, encrypted)
    }

    suspend fun clearAccount() {
        val expected = currentCoroutineContext()[AccountGeneration] ?: generation
        authStorage {
            check(expected === activeGeneration)
            FileOutputStream(logoutMarker).use { it.fd.sync() }
            syncSessionDirectory()
            finishLogout()
        }
    }

    private fun finishLogout() {
        clearAccountData()
        val store = keyStore()
        if (store.containsAlias(KEY_ALIAS)) store.deleteEntry(KEY_ALIAS)
        if (store.containsAlias(LEGACY_SESSION)) store.deleteEntry(LEGACY_SESSION)
        deleteIfPresent(logoutMarker)
        syncSessionDirectory()
    }

    private fun clearAccountData() {
        bindAccount(null)
        dropLegacyPreferences()
        check(context.deleteSharedPreferences(ACCOUNT_SCHEDULE_CACHE))
        check(context.deleteSharedPreferences(ACCOUNT_DATA))
    check(context.deleteSharedPreferences(SUBGROUP_PREFERENCES))
        deleteIfPresent(pendingFile)
        deleteIfPresent(pendingScheduleFile)
        deleteIfPresent(scheduleFile)
        deleteIfPresent(sessionFile)
        syncSessionDirectory()
    }

    private fun dropLegacyPreferences() {
        check(context.deleteSharedPreferences(LEGACY_PREFS))
    }

    private fun deleteIfPresent(file: File): Boolean {
        val deleted = file.delete()
        check(deleted || !file.exists())
        return deleted
    }

    private fun syncSessionDirectory() {
        val directory = Os.open(context.noBackupFilesDir.path, OsConstants.O_RDONLY, 0)
        try {
            Os.fsync(directory)
        } finally {
            Os.close(directory)
        }
    }

    private fun keyStore() = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }

    private fun encryptionKey(): SecretKey {
        val store = keyStore()
        (store.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        ).setKeySize(256)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE).run {
            init(spec)
            generateKey()
        }
    }

    private fun writeSession(session: Session) {
        val cipher = Cipher.getInstance(TRANSFORMATION)
    cipher.init(Cipher.ENCRYPT_MODE, encryptionKey())
        cipher.updateAAD(byteArrayOf(FORMAT_VERSION))
        val plaintext = Json.encodeToString(session).encodeToByteArray()
        val encrypted = try {
            cipher.doFinal(plaintext)
        } finally {
            plaintext.fill(0)
        }
        writeEncryptedFile(sessionFile, pendingFile, cipher.iv, encrypted)
    }

    private fun writeEncryptedFile(target: File, pending: File, iv: ByteArray, encrypted: ByteArray) {
        try {
            FileOutputStream(pending).use { stream ->
                stream.write(byteArrayOf(FORMAT_VERSION, iv.size.toByte()))
                stream.write(iv)
                stream.write(encrypted)
                stream.fd.sync()
            }
            Os.rename(pending.path, target.path)
            syncSessionDirectory()
        } finally {
            deleteIfPresent(pending)
        }
    }

  private fun decodeSession(data: ByteArray, offset: Int, alias: String): Session {
    val ivSize = data.getOrNull(offset)?.toInt()
      ?: throw InvalidSession(IllegalStateException("Invalid stored session header"))
    val start = offset + 1 + ivSize
    if (ivSize != 12 || data.size - start <= 16) {
      throw InvalidSession(IllegalStateException("Invalid stored session format"))
    }
    val key = keyStore().getKey(alias, null) as? SecretKey
      ?: throw InvalidSession(IllegalStateException("Missing stored session key"))
        val cipher = Cipher.getInstance(TRANSFORMATION)
        try {
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, data, offset + 1, ivSize))
    } catch (error: KeyPermanentlyInvalidatedException) {
      throw InvalidSession(error)
        }
        if (offset != 0) cipher.updateAAD(byteArrayOf(FORMAT_VERSION))
        val plaintext = try {
            cipher.doFinal(data, start, data.size - start)
    } catch (error: AEADBadTagException) {
      throw InvalidSession(sanitizeLocalStorageCause(error))
        }
    return try {
      restorePayload(plaintext, fromPreferences = offset == 0)
    } finally {
      plaintext.fill(0)
    }
  }

  /** Strip only the obsolete field after GCM authentication, before publishing any session. */
  private fun restorePayload(plaintext: ByteArray, fromPreferences: Boolean): Session {
    val (session, rewrite) = decodeStoredSession(plaintext, fromPreferences)
    if (rewrite) {
      // A mismatch or failed rewrite leaves the original files available for a later retry.
      val cached = try {
        readAccountSchedules(session.login).profile
      } catch (error: InvalidSession) {
        throw authStorageUnavailable(error.cause)
      }
      check(cached == null || cached.matchesAccount(session.role, session.userId))
      writeSession(session)
    }
    if (rewrite || legacy.contains(LEGACY_SESSION)) {
      check(legacy.edit().remove(LEGACY_SESSION).commit())
    }
    bindAccount(session.login)
    return session
  }

    private suspend fun <T> authStorage(action: () -> T): T = storageIO { privateData(action) }

    private fun <T> privateData(action: () -> T): T {
        return try {
            action()
        } catch (error: CancellationException) {
            throw error
        } catch (error: AuthSessionLost) {
            throw error
    } catch (error: AuthStorageUnavailable) {
      throw error
    } catch (error: Exception) {
      throw authStorageUnavailable(error)
        }
    }

  private class InvalidSession(cause: Throwable? = null) : Exception(cause)

    private companion object {
        val LOCK = Any()
        @Volatile var activeGeneration = AccountGeneration(null)
        @Volatile var cacheGeneration = CacheGeneration()
        const val FORMAT_VERSION: Byte = 1
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val KEY_ALIAS = "eios-session-v2"
        val SCHEDULE_AAD = "account-schedules:v1".encodeToByteArray()
        const val LEGACY_PREFS = "schedule"
        const val LEGACY_SESSION = "eios-session"
        // App settings and any verified public data belong outside these account stores.
        const val ACCOUNT_SCHEDULE_CACHE = "schedule-cache"
        const val ACCOUNT_DATA = "account-data"
        const val SUBGROUP_PREFERENCES = "subgroup-preferences"
        const val SCHEDULE = "schedule"
    }
}
