package com.modularhub.app.modules

import android.content.ContentValues
import android.content.Context

class SQLiteModuleRegistry(context: Context) : ModuleRegistry {
    private val database = HubDatabase.get(context)

    @Synchronized
    override fun upsert(module: InstalledModule) {
        val values = ContentValues().apply {
            put("id", module.id)
            put("type", module.type)
            put("version", module.version)
            put("sha256", module.sha256)
            put("manifest_json", module.manifestJson)
            put("installed_at", module.installedAt)
        }
        database.writableDatabase.insertWithOnConflict(
            HubDatabase.TABLE_INSTALLED_MODULES,
            null,
            values,
            android.database.sqlite.SQLiteDatabase.CONFLICT_REPLACE,
        )
    }

    @Synchronized
    override fun get(moduleId: String): InstalledModule? {
        database.readableDatabase.rawQuery(
            "SELECT id, type, version, sha256, manifest_json, installed_at FROM ${HubDatabase.TABLE_INSTALLED_MODULES} WHERE id = ?",
            arrayOf(moduleId),
        ).use { cursor ->
            if (!cursor.moveToFirst()) return null
            return cursorToModule(cursor)
        }
    }

    @Synchronized
    override fun list(): List<InstalledModule> {
        val result = mutableListOf<InstalledModule>()
        database.readableDatabase.rawQuery(
            "SELECT id, type, version, sha256, manifest_json, installed_at FROM ${HubDatabase.TABLE_INSTALLED_MODULES} ORDER BY id",
            emptyArray(),
        ).use { cursor ->
            while (cursor.moveToNext()) {
                result.add(cursorToModule(cursor))
            }
        }
        return result
    }

    @Synchronized
    override fun remove(moduleId: String): Boolean {
        return database.writableDatabase.delete(
            HubDatabase.TABLE_INSTALLED_MODULES,
            "id = ?",
            arrayOf(moduleId),
        ) > 0
    }

    @Synchronized
    override fun anyInstalled(): Boolean {
        database.readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM ${HubDatabase.TABLE_INSTALLED_MODULES}",
            emptyArray(),
        ).use { cursor ->
            return cursor.moveToFirst() && cursor.getLong(0) > 0
        }
    }

    private fun cursorToModule(cursor: android.database.Cursor): InstalledModule {
        return InstalledModule(
            id = cursor.getString(0),
            type = cursor.getString(1),
            version = cursor.getString(2),
            sha256 = cursor.getString(3),
            manifestJson = cursor.getString(4),
            installedAt = cursor.getLong(5),
        )
    }
}
