package com.modularhub.app.modules

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

class HubDatabase(context: Context) : SQLiteOpenHelper(context, DB_NAME, null, DB_VERSION) {
    override fun onCreate(db: SQLiteDatabase) {
        createInstalledModulesTable(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // La versión 1 sólo contiene installed_modules; las migraciones se agregan por versión.
    }

    companion object {
        const val DB_NAME = "hub_core.db"
        const val DB_VERSION = 1
        const val TABLE_INSTALLED_MODULES = "installed_modules"

        fun createInstalledModulesTable(db: SQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS $TABLE_INSTALLED_MODULES (
                    id TEXT PRIMARY KEY NOT NULL,
                    type TEXT NOT NULL,
                    version TEXT NOT NULL,
                    sha256 TEXT NOT NULL,
                    manifest_json TEXT NOT NULL,
                    installed_at INTEGER NOT NULL
                )
                """.trimIndent(),
            )
        }
    }
}
