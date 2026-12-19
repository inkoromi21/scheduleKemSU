package ru.schedulekemsu.app

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Before
import java.io.File
import java.security.KeyStore

internal const val MONDAY = 21004
internal const val PERIOD = "weeks:201,202,203,204"
internal val group = Choice(11, "ТЕСТ-11", ScheduleKind.GROUP)
internal val teacher = Choice(11, "Лектор Альфа", ScheduleKind.TEACHER)

internal fun SQLiteDatabase.rows(query: String): List<List<String?>> = rawQuery(query, null).use { cursor ->
    buildList {
        while (cursor.moveToNext()) add((0 until cursor.columnCount).map { cursor.getString(it) })
    }
}

internal fun SQLiteDatabase.scalar(query: String) = rows(query).single().single()

// Fixed SQL, independent of the current application's create/upgrade paths.
// These assets contain no quoted semicolons or trigger bodies.
internal fun SQLiteDatabase.loadAsset(name: String) {
    val assets = InstrumentationRegistry.getInstrumentation().context.assets
    assets.open("storage/$name.sql").bufferedReader().use { reader ->
        reader.readText().split(';').map(String::trim).filter(String::isNotEmpty).forEach { execSQL(it) }
    }
}

internal fun createV7(file: File) {
    check(!file.exists())
    file.parentFile!!.mkdirs()
    SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
        db.setForeignKeyConstraintsEnabled(true)
        db.beginTransaction()
        try {
            db.loadAsset("v7-schema")
            db.loadAsset("v7-data")
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }
}

internal abstract class StorageFixture {
    protected val context: Context
        get() = InstrumentationRegistry.getInstrumentation().targetContext.also {
            check(it.packageName == "ru.schedulekemsu.app.storagecheck") { "Requires the isolated storageCheck APK" }
        }

    private val helpers = mutableListOf<UniversityScheduleDb>()
    private val accounts = mutableListOf<LocalData>()

    protected fun database() = UniversityScheduleDb(context).also(helpers::add)
    protected fun accountStore() = LocalData(context).also(accounts::add)
    protected fun accountStore(factory: () -> UniversityStorage) = LocalData(context, factory).also(accounts::add)

    protected fun closeStores() {
        accounts.forEach { it.close() }
        accounts.clear()
        helpers.forEach { it.close() }
        helpers.clear()
    }

    @Before
    fun resetStorage() {
        val ctx = context
        for (name in listOf(UNIVERSITY_SCHEDULE_DB, "frozen-v7.db")) {
            if (ctx.getDatabasePath(name).exists()) check(ctx.deleteDatabase(name))
        }
        for (name in listOf("schedule", "schedule-cache", "account-data", "subgroup-preferences",
            "app-appearance", "network_limits_v1")) {
            check(ctx.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit())
        }
        for (name in listOf("eios-session.bin", "eios-session.tmp", "account-logout.pending",
            "account-schedules.bin", "account-schedules.tmp")) {
            File(ctx.noBackupFilesDir, name).let { check(!it.exists() || it.delete()) }
        }
        File(ctx.cacheDir, "storage-test.tmp").delete()
        val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        for (alias in listOf("eios-session-v2", "eios-session")) {
            if (keys.containsAlias(alias)) keys.deleteEntry(alias)
        }
    }

    @After
    fun releaseStorage() {
        closeStores()
        resetStorage()
    }
}
