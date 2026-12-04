package ru.schedulekemsu.app

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.system.Os
import android.system.OsConstants
import android.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.decodeFromJsonElement
import okio.ByteString.Companion.encodeUtf8
import java.io.File
import java.io.FileOutputStream
import java.security.KeyStore
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal class AuthStorageUnavailable : Exception(
    "Защищённое хранилище недоступно. Попробуйте ещё раз."
)

internal class AuthSessionLost : Exception(
    "Сохранённая сессия повреждена или её ключ недоступен. Войдите в ЭИОС снова."
)

@Serializable
private data class GroupSemesterChange(val semesterId: Int, val observedDay: Int)

@Serializable
private data class AccountSchedules(
    val login: String,
    val tables: List<ScheduleSnapshot> = emptyList(),
    val groups: List<OwnGroup> = emptyList(),
    val favorites: List<Choice> = emptyList(),
    val groupSemesterChanges: Map<Int, List<GroupSemesterChange>> = emptyMap(),
    val selectedSubgroups: Map<Int, Int> = emptyMap()
)

internal class LocalData(private val context: Context) {
    private val sessionFile by lazy { File(context.noBackupFilesDir, "eios-session.bin") }
    private val pendingFile by lazy { File(context.noBackupFilesDir, "eios-session.tmp") }
    private val logoutMarker by lazy { File(context.noBackupFilesDir, "account-logout.pending") }
    private val scheduleFile by lazy { File(context.noBackupFilesDir, "account-schedules.bin") }
    private val pendingScheduleFile by lazy { File(context.noBackupFilesDir, "account-schedules.tmp") }
    private val university by lazy { UniversityScheduleDb(context.applicationContext) }
    private val cache get() = context.getSharedPreferences(ACCOUNT_SCHEDULE_CACHE, Context.MODE_PRIVATE)
    private val legacy get() = context.getSharedPreferences(LEGACY_PREFS, Context.MODE_PRIVATE)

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
                    } catch (_: IllegalArgumentException) {
                        throw InvalidSession()
                    }
                    val session = decodeSession(bytes, offset = 0, alias = LEGACY_SESSION)
                    writeSession(session)
                    session
                }
            }
        } catch (_: InvalidSession) {
            clearAccountData()
            throw AuthSessionLost()
        }
    }

    suspend fun saveSession(session: Session) = authStorage {
        check(!logoutMarker.exists())
        writeSession(session)
    }

    suspend fun readSchedules(login: String): List<TimeTable> = authStorage {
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
    }

    suspend fun saveSchedules(login: String, tables: List<TimeTable>) {
        val personal = tables.filter { it.snapshot.personal }
        val shared = tables.filterNot { it.snapshot.personal }
        if (personal.isNotEmpty()) authStorage {
            check(!logoutMarker.exists())
            val account = migrateScheduleCache(login)
            writeAccountSchedules(account.copy(
                tables = mergeSchedules(account.tables, personal.map(TimeTable::snapshotForPersonalCache))
            ))
        }
        withContext(Dispatchers.IO) { university.saveSchedules(shared) }
    }

    suspend fun saveOwnGroups(login: String, groups: List<OwnGroup>) = authStorage {
        check(!logoutMarker.exists())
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
        val updated = account.copy(groups = groups, groupSemesterChanges = changes)
        if (updated != account) writeAccountSchedules(updated)
    }

    suspend fun favorites(login: String): List<Choice> = authStorage {
        migrateScheduleCache(login).favorites
    }

    suspend fun setFavorite(login: String, choice: Choice, favorite: Boolean): List<Choice> = authStorage {
        check(!logoutMarker.exists())
        require(choice.kind == ScheduleKind.GROUP || choice.kind == ScheduleKind.TEACHER)
        val account = migrateScheduleCache(login)
        val remaining = account.favorites.filterNot { it.key == choice.key }
        val updated = if (favorite) remaining + choice else remaining
        if (updated != account.favorites) writeAccountSchedules(account.copy(favorites = updated))
        updated
    }

    suspend fun selectedSubgroups(login: String): Map<Int, Int> = authStorage {
        migrateScheduleCache(login).selectedSubgroups
    }

    suspend fun setSelectedSubgroup(login: String, groupId: Int, subgroupId: Int?) = authStorage {
        check(!logoutMarker.exists())
        val account = migrateScheduleCache(login)
        val current = account.selectedSubgroups
        val updated = if (subgroupId == null) current - groupId else current + (groupId to subgroupId)
        if (updated != current) writeAccountSchedules(account.copy(selectedSubgroups = updated))
    }

    suspend fun saveUniversityCatalog(
        catalog: Catalog, faculty: Int?, entries: List<CatalogEntry>, checkpoint: SyncCheckpoint? = null
    ) = withContext(Dispatchers.IO) { university.saveCatalog(catalog, faculty, entries, checkpoint) }

    suspend fun universitySyncDelay(now: Long) =
        withContext(Dispatchers.IO) { university.syncDelayMillis(now) }

    suspend fun beginUniversitySync(period: String, now: Long) =
        withContext(Dispatchers.IO) { university.beginSync(period, now) }

    suspend fun finishUniversitySync(run: UniversitySyncRun, now: Long) =
        withContext(Dispatchers.IO) { university.finishSync(run, now) }

    suspend fun universitySyncProgress(run: UniversitySyncRun) =
        withContext(Dispatchers.IO) { university.syncProgress(run) }

    suspend fun recordUnavailableUniversitySchedule(choice: Choice, weekId: Int?, checkpoint: SyncCheckpoint) =
        withContext(Dispatchers.IO) { university.recordUnavailableSchedule(choice, weekId, checkpoint) }

    suspend fun universityScheduleRefreshFailed(choice: Choice) =
        withContext(Dispatchers.IO) { university.scheduleRefreshFailed(choice) }

    suspend fun saveUniversitySchedule(table: TimeTable, checkpoint: SyncCheckpoint) =
        withContext(Dispatchers.IO) { university.saveSchedules(listOf(table), checkpoint) }

    suspend fun completeCachedUniversitySchedule(choice: Choice, weekId: Int?, checkpoint: SyncCheckpoint) =
        withContext(Dispatchers.IO) { university.completeCachedSchedule(choice, weekId, checkpoint) }

    suspend fun universityChoices(catalog: Catalog, query: String = "", faculty: Int? = null) =
        withContext(Dispatchers.IO) { university.choices(catalog, query, faculty) }

    suspend fun universitySchedule(choice: Choice) = withContext(Dispatchers.IO) { university.schedule(choice) }

    suspend fun activeAcademicPeriod() = withContext(Dispatchers.IO) { university.activePeriod() }

    suspend fun observeAcademicPeriod(period: AcademicPeriod) =
        withContext(Dispatchers.IO) { university.observePeriod(period) }

    suspend fun observedAcademicWeeks() = withContext(Dispatchers.IO) { university.observedWeeks() }

    suspend fun saveObservedAcademicWeek(week: ObservedAcademicWeek) =
        withContext(Dispatchers.IO) { university.saveObservedWeek(week) }

    suspend fun scheduleDirectory(kind: ScheduleKind) =
        withContext(Dispatchers.IO) { university.directory(kind) }

    suspend fun relatedSchedules(
        source: Choice, lesson: Lesson, day: Int, kind: ScheduleKind,
        known: List<TimeTable>, period: AcademicPeriod?
    ): List<Choice> = withContext(Dispatchers.IO) {
        val sourceKind = requireNotNull(source.kind)
        val names = lesson.participantLabel(kind)?.participantNameKeys().orEmpty()
        if (names.isEmpty() || sourceKind == kind) return@withContext emptyList()
        val sourceName = source.name.participantNameKey()
        val knownById = known.filter { it.choice.kind == kind }.associateBy { it.choice.id }
        val directory = university.directory(kind).map(ScheduleDirectoryEntry::choice)
        (directory + knownById.values.map(TimeTable::choice))
            .filter { it.id > 0 && it.name.participantNameKey() in names }
            .distinctBy(Choice::id)
            .filter { target ->
                // Both timetable owners come from EIOS IDs. A matching name alone is insufficient.
                fun TimeTable?.confirms() = this?.lessonsOn(day, period).orEmpty().any { other ->
                    sourceName in other.participantLabel(sourceKind)?.participantNameKeys().orEmpty() &&
                        lesson.matchesRelatedLesson(other)
                }
                knownById[target.id].confirms() || university.schedule(target, weekdayIndex(day) + 1).confirms()
            }
            .groupBy { it.name.participantNameKey() }.values.mapNotNull { it.singleOrNull() }
    }

    suspend fun hasScheduleDirectory() = withContext(Dispatchers.IO) { university.hasScheduleDirectory() }

    suspend fun universityLessonsOn(choice: Choice, day: Int): List<Lesson>? = withContext(Dispatchers.IO) {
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

    private fun readAccountSchedules(login: String): AccountSchedules {
        if (!scheduleFile.exists()) return AccountSchedules(login)
        val bytes = scheduleFile.readBytes()
        if (bytes.firstOrNull() != FORMAT_VERSION || bytes.getOrNull(1)?.toInt() != 12 || bytes.size <= 30) {
            throw InvalidSession()
        }
        val key = keyStore().getKey(KEY_ALIAS, null) as? SecretKey ?: throw InvalidSession()
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes, 2, 12))
        cipher.updateAAD(SCHEDULE_AAD)
        val payload = cipher.doFinal(bytes, 14, bytes.size - 14)
        return try {
            Json.decodeFromString<AccountSchedules>(payload.decodeToString()).also { check(it.login == login) }
        } finally {
            payload.fill(0)
        }
    }

    private fun writeAccountSchedules(account: AccountSchedules) {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, encryptionKey())
        cipher.updateAAD(SCHEDULE_AAD)
        val payload = Json.encodeToString(account).encodeToByteArray()
        val encrypted = try {
            cipher.doFinal(payload)
        } finally {
            payload.fill(0)
        }
        writeEncryptedFile(scheduleFile, pendingScheduleFile, cipher.iv, encrypted)
    }

    suspend fun clearAccount() = authStorage {
        FileOutputStream(logoutMarker).use { it.fd.sync() }
        syncSessionDirectory()
        finishLogout()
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
        dropLegacyPreferences()
        check(context.deleteSharedPreferences(ACCOUNT_SCHEDULE_CACHE))
        check(context.deleteSharedPreferences(ACCOUNT_DATA))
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
        try {
            cipher.init(Cipher.ENCRYPT_MODE, encryptionKey())
        } catch (_: KeyPermanentlyInvalidatedException) {
            keyStore().deleteEntry(KEY_ALIAS)
            cipher.init(Cipher.ENCRYPT_MODE, encryptionKey())
        }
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
        val ivSize = data.getOrNull(offset)?.toInt() ?: throw InvalidSession()
        val start = offset + 1 + ivSize
        if (ivSize != 12 || data.size - start <= 16) throw InvalidSession()
        val key = keyStore().getKey(alias, null) as? SecretKey ?: throw InvalidSession()
        val cipher = Cipher.getInstance(TRANSFORMATION)
        try {
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, data, offset + 1, ivSize))
        } catch (_: KeyPermanentlyInvalidatedException) {
            throw InvalidSession()
        }
        if (offset != 0) cipher.updateAAD(byteArrayOf(FORMAT_VERSION))
        val plaintext = try {
            cipher.doFinal(data, start, data.size - start)
        } catch (_: AEADBadTagException) {
            throw InvalidSession()
        }
        return try {
            Json { ignoreUnknownKeys = offset == 0 }.decodeFromString<Session>(plaintext.decodeToString())
                .also { if (it.login.isBlank()) throw InvalidSession() }
        } catch (_: SerializationException) {
            throw InvalidSession()
        } finally {
            plaintext.fill(0)
        }
    }

    private suspend fun <T> authStorage(action: () -> T): T = withContext(Dispatchers.IO) {
        synchronized(LOCK) {
            try {
                action()
            } catch (error: CancellationException) {
                throw error
            } catch (error: AuthSessionLost) {
                throw error
            } catch (_: Exception) {
                throw AuthStorageUnavailable()
            }
        }
    }

    private class InvalidSession : Exception()

    private companion object {
        val LOCK = Any()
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
        const val SCHEDULE = "schedule"
    }
}
