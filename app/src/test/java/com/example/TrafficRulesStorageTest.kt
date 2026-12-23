package com.example

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.LuxyVpnDatabase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class TrafficRulesStorageTest {
    private val context get() = ApplicationProvider.getApplicationContext<Application>()

    @Test
    fun freshSchemaContainsTheRestoreJournalAndNoRoutingRulesTable() {
        val db = Room.inMemoryDatabaseBuilder(context, LuxyVpnDatabase::class.java).build()
        try {
            val sqlite = db.openHelper.writableDatabase
            assertEquals(12, sqlite.version)
            sqlite.query("SELECT name FROM sqlite_master WHERE type = 'table'").use { cursor ->
                val tables = buildSet { while (cursor.moveToNext()) add(cursor.getString(0)) }
                assertTrue("pending_restore_settings" in tables)
                assertFalse("routing_rules" in tables)
            }
        } finally {
            db.close()
        }
    }

    @Test
    @SQLiteMode(SQLiteMode.Mode.NATIVE)
    fun incompatibleSchemaIsRejectedWithoutErasingItsData() {
        val file = context.getDatabasePath("luxyvpn.db")
        file.parentFile?.mkdirs()
        SQLiteDatabase.openOrCreateDatabase(file, null).use {
            it.execSQL("CREATE TABLE library_fixture (id TEXT NOT NULL)")
            it.execSQL("INSERT INTO library_fixture VALUES ('untouched')")
            it.version = 11
        }
        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use {
            assertEquals(11, it.version)
        }
        val db = LuxyVpnDatabase.buildDatabase(context)
        try {
            val failure = assertThrows(IllegalStateException::class.java) { db.openHelper.writableDatabase }
            assertTrue(failure.message.orEmpty().contains("from 11 to 12"))
        } finally {
            db.close()
        }
        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use { sqlite ->
            assertEquals(11, sqlite.version)
            sqlite.rawQuery("SELECT id FROM library_fixture", null).use { row ->
                assertTrue(row.moveToFirst())
                assertEquals("untouched", row.getString(0))
            }
        }
    }
}
