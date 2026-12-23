package com.example.core

import android.app.Application
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.LuxyVpnDatabase
import com.example.data.local.ServerProfileEntity
import com.example.data.local.SettingsDataStore
import com.example.data.local.StabilityEventEntity
import com.example.data.model.LogCategory
import com.example.data.model.LogLevel
import com.example.data.repository.LuxyVpnRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class AppLogRetentionTest {
    @Test fun startupAndConcurrentWritesKeepLatest300RowsAndClearBothStores() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val db = Room.inMemoryDatabaseBuilder(context, LuxyVpnDatabase::class.java).build()
        try {
            val repository = LuxyVpnRepository(db, SettingsDataStore(context))
            val profile = ServerProfileEntity(name = "Personal remark", uuidOrPassword = "local-secret")
            repository.useActiveLogProfile { profile }
            db.withTransaction {
                repeat(305) { index ->
                    db.stabilityEventDao().insert(StabilityEventEntity(
                        timestamp = 9999L - index, level = "INFO", category = "TUNNEL", message = "old row $index"
                    ))
                }
            }
            repository.ensureMigrated()
            assertEquals(300, db.rawCount())
            val kept = repository.stabilityEventsFlow.first()
            assertEquals("old row 304", kept.first().message)
            assertEquals("old row 5", kept.last().message)

            val jobs = List(4) { worker ->
                launch(Dispatchers.IO) {
                    repeat(80) { entry ->
                        repository.logEvent(LogLevel.INFO, LogCategory.TUNNEL, "event $worker/$entry Personal remark local-secret")
                    }
                }
            }
            jobs.forEach { it.join() }
            assertEquals(300, db.rawCount())
            val rows = repository.stabilityEventsFlow.first().asReversed()
            assertTrue(rows.all { it.message.endsWith(" <redacted> <redacted>") })
            assertFalse(rows.any { it.message.contains(profile.name) || it.message.contains(profile.uuidOrPassword) })
            assertEquals(300, rows.map { it.message }.toSet().size)
            assertEquals(rows.takeLast(250).map { it.message }, repository.appLogs.entries.value.map { it.message })

            repository.clearEvents()
            assertEquals(0, db.rawCount())
            assertTrue(repository.appLogs.entries.value.isEmpty())
        } finally {
            db.close()
        }
    }

    private suspend fun LuxyVpnDatabase.rawCount(): Int = withContext(Dispatchers.IO) {
        openHelper.readableDatabase.query("SELECT COUNT(*) FROM stability_events").use {
            check(it.moveToFirst())
            it.getInt(0)
        }
    }
}
