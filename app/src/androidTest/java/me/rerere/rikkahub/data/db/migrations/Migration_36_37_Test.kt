package me.rerere.rikkahub.data.db.migrations

import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import me.rerere.rikkahub.data.db.AppDatabase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class Migration_36_37_Test {
    @get:Rule val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(), AppDatabase::class.java, emptyList(),
        FrameworkSQLiteOpenHelperFactory(),
    )

    @Test fun preservesConversationsWithoutInventingHistoricalUsage() {
        val name = "migration-36-37-test"
        helper.createDatabase(name, 36).use { db ->
            db.execSQL("INSERT INTO ConversationEntity (id, assistant_id, title, nodes, create_at, update_at) " +
                "VALUES ('a', 'b', 'preserved', '[]', 1000, 1000)")
        }
        helper.runMigrationsAndValidate(name, 37, true, Migration_36_37).use { db ->
            Migration_36_37.migrate(db)
            db.query("SELECT title, (SELECT COUNT(*) FROM bot_usage_record) FROM ConversationEntity").use {
                assertTrue(it.moveToFirst())
                assertEquals("preserved", it.getString(0))
                assertEquals(0, it.getInt(1))
            }
        }
    }
}
