package me.rerere.rikkahub.data.db

import me.rerere.rikkahub.data.db.migrations.Migration_35_36
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM coverage for the production manual migration registry used by [AppDatabaseFactory].
 * The instrumented Migration_35_36_Test verifies the actual SQLite migration; this test pins
 * registration and version metadata so a schema bump cannot ship without wiring 35 -> 36.
 */
class AppDatabaseFactoryMigrationsTest {

    @Test
    fun `registers the v35 to v36 message node index migration`() {
        val registered = APP_DATABASE_MIGRATIONS.singleOrNull { it.startVersion == 35 && it.endVersion == 36 }
        assertNotNull("v35 -> v36 migration must be registered", registered)
        assertEquals(36, registered!!.endVersion)
    }

    @Test
    fun `registers exactly one migration starting at v35`() {
        assertEquals(1, APP_DATABASE_MIGRATIONS.count { it.startVersion == 35 })
    }

    @Test
    fun `migration object versions match the registered 35 to 36 step`() {
        assertEquals(35, Migration_35_36.startVersion)
        assertEquals(36, Migration_35_36.endVersion)
    }

    @Test
    fun `every registered migration steps forward`() {
        APP_DATABASE_MIGRATIONS.forEach { migration ->
            assertTrue(
                "migration ${migration.javaClass.name} must advance the schema version",
                migration.endVersion > migration.startVersion,
            )
        }
    }
}
