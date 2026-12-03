package com.modularhub.app.modules

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

class HubDatabase private constructor(context: Context) : SQLiteOpenHelper(context, DB_NAME, null, DB_VERSION) {
    override fun onCreate(db: SQLiteDatabase) {
        createInstalledModulesTable(db)
        createKvTable(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            createKvTable(db)
        }
    }

    companion object {
        const val DB_NAME = "hub_core.db"
        const val DB_VERSION = 2
        const val TABLE_INSTALLED_MODULES = "installed_modules"
        const val TABLE_KV = "kv"

        @Volatile
        private var instance: HubDatabase? = null

        fun get(context: Context): HubDatabase {
            return instance ?: synchronized(this) {
                instance ?: HubDatabase(context.applicationContext).also { instance = it }
            }
        }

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

        fun createKvTable(db: SQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS $TABLE_KV (
                    module_id TEXT NOT NULL,
                    "key" TEXT NOT NULL,
                    value_json TEXT NOT NULL,
                    updated_at INTEGER NOT NULL,
                    PRIMARY KEY (module_id, "key")
                )
                """.trimIndent(),
            )
        }
    }
}
