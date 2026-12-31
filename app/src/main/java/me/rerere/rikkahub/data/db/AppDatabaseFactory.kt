package me.rerere.rikkahub.data.db

import android.content.Context
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import me.rerere.rikkahub.data.db.fts.SimpleDictManager
import me.rerere.rikkahub.data.db.migrations.Migration_6_7
import me.rerere.rikkahub.data.db.migrations.Migration_11_12
import me.rerere.rikkahub.data.db.migrations.Migration_13_14
import me.rerere.rikkahub.data.db.migrations.Migration_14_15
import me.rerere.rikkahub.data.db.migrations.Migration_15_16
import me.rerere.rikkahub.data.db.migrations.Migration_23_24
import me.rerere.rikkahub.data.db.migrations.Migration_28_29
import me.rerere.rikkahub.data.db.migrations.Migration_29_32
import me.rerere.rikkahub.data.db.migrations.Migration_30_32
import me.rerere.rikkahub.data.db.migrations.Migration_31_32
import me.rerere.rikkahub.data.db.migrations.Migration_32_33
import me.rerere.rikkahub.data.db.migrations.Migration_33_34
import me.rerere.rikkahub.data.db.migrations.Migration_34_35
import me.rerere.rikkahub.data.db.migrations.Migration_35_36
import me.rerere.rikkahub.data.db.migrations.Migration_36_37

/** Registered manual Room migrations, shared with staged backup validation and JVM tests. */
internal val APP_DATABASE_MIGRATIONS: Array<Migration> = arrayOf(
    Migration_6_7,
    Migration_11_12,
    Migration_13_14,
    Migration_14_15,
    Migration_15_16,
    Migration_23_24,
    Migration_28_29,
    Migration_29_32,
    Migration_30_32,
    Migration_31_32,
    Migration_32_33,
    Migration_33_34,
    Migration_34_35,
    Migration_35_36,
    Migration_36_37,
)

/** Shared schema, migrations and extensions for the app and staged backup validation. */
internal object AppDatabaseFactory {
    fun create(
        context: Context,
        name: String = SQLiteConfiguration.DATABASE_NAME,
        awaitStartupGate: Boolean = true,
    ): AppDatabase =
        Room.databaseBuilder(context, AppDatabase::class.java, name)
            .setJournalMode(RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
            .addMigrations(*APP_DATABASE_MIGRATIONS)
            .addCallback(object : RoomDatabase.Callback() {
                override fun onOpen(db: SupportSQLiteDatabase) {
                    // Both steps below are best-effort FTS setup: a failure here (missing dict
                    // assets, FTS5 module unavailable, native lib not loaded yet) must degrade
                    // search, not crash every single app launch by throwing out of onOpen and
                    // failing the whole database open.
                    try {
                        val dictDir = SimpleDictManager.extractDict(context)
                        val cursor = db.query("SELECT jieba_dict(?)", arrayOf(dictDir.absolutePath))
                        cursor.use {
                            if (it.moveToFirst()) {
                                val result = it.getString(0)
                                val success = result?.trimEnd('/') == dictDir.absolutePath.trimEnd('/')
                                if (!success) {
                                    android.util.Log.e(
                                        "DataSourceModule",
                                        "jieba_dict failed: $result, path=${dictDir.absolutePath}"
                                    )
                                }
                            }
                        }
                    } catch (e: Exception) {
                        android.util.Log.e("DataSourceModule", "onOpen: jieba_dict setup failed", e)
                    }

                    try {
                        db.execSQL(me.rerere.rikkahub.data.db.fts.MESSAGE_FTS_CREATE_SQL.trimIndent())
                        db.execSQL(me.rerere.rikkahub.data.db.fts.MEMORY_FTS_CREATE_SQL.trimIndent())
                    } catch (e: Exception) {
                        android.util.Log.e("DataSourceModule", "onOpen: search fts table creation failed", e)
                    }
                }
            })
            .openHelperFactory(SQLiteConfiguration.openHelperFactory(context, awaitStartupGate))
            .build()
}
