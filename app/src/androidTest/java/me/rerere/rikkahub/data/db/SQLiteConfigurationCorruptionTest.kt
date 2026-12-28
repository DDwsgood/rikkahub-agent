package me.rerere.rikkahub.data.db

import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import me.rerere.rikkahub.AppStartupGate
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Corrupt database files must be preserved by both live (gated) and staged open paths. */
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
        // The default AndroidX/requery onCorruption also deletes companion files.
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
        try {
            runCatching { helper.writableDatabase }
        } finally {
            runCatching { helper.close() }
        }
        assertTrue("corrupt database file must be preserved", dbFile.isFile)
        assertTrue("corrupt database WAL must be preserved", File(dbFile.path + "-wal").isFile)
        assertTrue("corrupt database SHM must be preserved", File(dbFile.path + "-shm").isFile)
        assertTrue("corrupt database journal must be preserved", File(dbFile.path + "-journal").isFile)
    }
}
