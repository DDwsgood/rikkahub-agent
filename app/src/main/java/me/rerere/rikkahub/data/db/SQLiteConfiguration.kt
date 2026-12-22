package me.rerere.rikkahub.data.db

import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import io.requery.android.database.sqlite.RequerySQLiteOpenHelperFactory
import io.requery.android.database.sqlite.SQLiteCustomExtension
import io.requery.android.database.sqlite.SQLiteDatabaseConfiguration
import me.rerere.rikkahub.AppStartupGate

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
     */
    fun openHelperFactory(
        context: Context,
        awaitStartupGate: Boolean = true,
    ): SupportSQLiteOpenHelper.Factory {
        val delegate = RequerySQLiteOpenHelperFactory(
            listOf(RequerySQLiteOpenHelperFactory.ConfigurationOptions { configure(context, it) })
        )
        if (!awaitStartupGate) return delegate
        return object : SupportSQLiteOpenHelper.Factory {
            override fun create(
                configuration: SupportSQLiteOpenHelper.Configuration
            ): SupportSQLiteOpenHelper {
                val helper = delegate.create(configuration)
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
