package me.rerere.rikkahub.data.db

import android.database.sqlite.SQLiteException
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import me.rerere.rikkahub.AppStartupGate
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Corrupt database main files must be preserved by both live (gated) and staged open paths. */
@RunWith(AndroidJUnit4::class)
class SQLiteConfigurationCorruptionTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val dbName = "sqlite-configuration-corruption-test"
    private lateinit var dbFile: File

    @Before
    fun setUp() {
        context.deleteDatabase(dbName)
        dbFile = context.getDatabasePath(dbName)
        dbFile.parentFile?.mkdirs()
        dbFile.writeText("not a sqlite database")
        // The default AndroidX/requery onCorruption deletes the main database file and its
        // companion files. SQLite itself may remove stale -wal/-shm sidecars when a failed open
        // closes its pager, so the invariant under test is preservation of the main file.
        File(dbFile.path + "-wal").writeText("dummy wal")
        File(dbFile.path + "-shm").writeText("dummy shm")
        File(dbFile.path + "-journal").writeText("dummy journal")
    }

    @After
    fun tearDown() {
        AppStartupGate.resetForTest()
        context.deleteDatabase(dbName)
        for (suffix in listOf("-wal", "-shm", "-journal")) {
            File(dbFile.path + suffix).delete()
        }
    }

    @Test
    fun stagedValidationFactoryPreservesCorruptFile() {
        AppStartupGate.resetForTest()
        assertCorruptOpenKeepsFiles(awaitStartupGate = false)
    }

    @Test
    fun liveGatedFactoryPreservesCorruptFile() {
        AppStartupGate.resetForTest()
        AppStartupGate.armStartup()
        AppStartupGate.markReady()
        assertCorruptOpenKeepsFiles(awaitStartupGate = true)
    }

    private fun assertCorruptOpenKeepsFiles(awaitStartupGate: Boolean) {
        val helper = SQLiteConfiguration.openHelperFactory(context, awaitStartupGate)
            .create(
                SupportSQLiteOpenHelper.Configuration.builder(context)
                    .name(dbName)
                    .callback(object : SupportSQLiteOpenHelper.Callback(1) {
                        override fun onCreate(db: SupportSQLiteDatabase) = Unit
                        override fun onUpgrade(
                            db: SupportSQLiteDatabase,
                            oldVersion: Int,
                            newVersion: Int,
                        ) = Unit
                    })
                    .build()
            )
        val failure = try {
            helper.writableDatabase
            fail("corrupt database open must fail closed instead of succeeding")
        } catch (e: SQLiteException) {
            e
        } finally {
            runCatching { helper.close() }
        }
        assertTrue(
            "corrupt open must report a SQLite database failure, got: ${failure.message}",
            failure.message.orEmpty().contains("not a database", ignoreCase = true),
        )
        assertTrue("corrupt database main file must be preserved", dbFile.isFile)
        assertEquals("not a sqlite database", dbFile.readText())
    }
}
