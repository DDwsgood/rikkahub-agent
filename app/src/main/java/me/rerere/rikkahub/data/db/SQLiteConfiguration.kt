package me.rerere.rikkahub.data.db

import android.content.Context
import android.util.Log
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import io.requery.android.database.sqlite.RequerySQLiteOpenHelperFactory
import io.requery.android.database.sqlite.SQLiteCustomExtension
import io.requery.android.database.sqlite.SQLiteDatabaseConfiguration
import me.rerere.rikkahub.AppStartupGate

private const val TAG = "SQLiteConfiguration"

/** Use the same SQLite extensions for the live database and backup validation. */
internal object SQLiteConfiguration {
    const val DATABASE_NAME = "rikka_hub"

    fun configure(context: Context, configuration: SQLiteDatabaseConfiguration): SQLiteDatabaseConfiguration {
        configuration.customExtensions.add(
            SQLiteCustomExtension(context.applicationInfo.nativeLibraryDir + "/libsimple", null)
        )
        return configuration
    }

    /**
     * [awaitStartupGate] wraps live DB open so a pending backup restore (which replaces the
     * database file) completes before Room opens it. Staged backup validation passes false:
     * it runs inside the restore itself and must never wait on its own gate.
     *
     * Both paths wrap the callback with [KeepFilesOnCorruptionCallback]: requery's default
     * `onCorruption` deletes the database and its sidecars on any SQLITE_CORRUPT, including
     * FTS5 inverted-index corruption, which would silently wipe all user data on next open.
     */
    fun openHelperFactory(
        context: Context,
        awaitStartupGate: Boolean = true,
    ): SupportSQLiteOpenHelper.Factory {
        val requery = RequerySQLiteOpenHelperFactory(
            listOf(RequerySQLiteOpenHelperFactory.ConfigurationOptions { configure(context, it) })
        )
        val keepFiles = KeepFilesOnCorruptionFactory(requery)
        if (!awaitStartupGate) return keepFiles
        return object : SupportSQLiteOpenHelper.Factory {
            override fun create(
                configuration: SupportSQLiteOpenHelper.Configuration
            ): SupportSQLiteOpenHelper {
                val helper = keepFiles.create(configuration)
                return object : SupportSQLiteOpenHelper by helper {
                    override val writableDatabase: SupportSQLiteDatabase
                        get() {
                            AppStartupGate.awaitReadyBlocking()
                            return helper.writableDatabase
                        }

                    override val readableDatabase: SupportSQLiteDatabase
                        get() {
                            AppStartupGate.awaitReadyBlocking()
                            return helper.readableDatabase
                        }
                }
            }
        }
    }
}

/**
 * Wraps the open-helper callback so corruption never triggers the default database deletion.
 * The original SQLiteDatabaseCorruptException still propagates to the caller; the app can
 * fail into Safe Mode with the files intact instead of reopening an empty database.
 */
private class KeepFilesOnCorruptionFactory(
    private val delegate: SupportSQLiteOpenHelper.Factory,
) : SupportSQLiteOpenHelper.Factory {
    override fun create(configuration: SupportSQLiteOpenHelper.Configuration): SupportSQLiteOpenHelper =
        delegate.create(
            SupportSQLiteOpenHelper.Configuration(
                context = configuration.context,
                name = configuration.name,
                callback = KeepFilesOnCorruptionCallback(configuration.callback),
                useNoBackupDirectory = configuration.useNoBackupDirectory,
                allowDataLossOnRecovery = configuration.allowDataLossOnRecovery,
            )
        )
}

private class KeepFilesOnCorruptionCallback(
    private val delegate: SupportSQLiteOpenHelper.Callback,
) : SupportSQLiteOpenHelper.Callback(delegate.version) {
    override fun onConfigure(db: SupportSQLiteDatabase) = delegate.onConfigure(db)

    override fun onCreate(db: SupportSQLiteDatabase) = delegate.onCreate(db)

    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) =
        delegate.onUpgrade(db, oldVersion, newVersion)

    override fun onDowngrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) =
        delegate.onDowngrade(db, oldVersion, newVersion)

    override fun onOpen(db: SupportSQLiteDatabase) = delegate.onOpen(db)

    override fun onCorruption(db: SupportSQLiteDatabase) {
        // Log only: do not close the connection or delete the database/sidecars. The caller
        // receives the corruption exception and can classify/repair derived indexes or fail.
        Log.e(
            TAG,
            "onCorruption: database reported corrupt; preserving files: " +
                runCatching { db.path }.getOrNull(),
        )
    }
}
