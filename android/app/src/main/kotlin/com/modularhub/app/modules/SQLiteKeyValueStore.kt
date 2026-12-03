package com.modularhub.app.modules

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase

class SQLiteKeyValueStore(context: Context) : KeyValueStore, ModuleDataCleaner {
    private val database = HubDatabase.get(context)

    @Synchronized
    override fun get(moduleId: String, key: String): Any? {
        KeyValueCodec.validateKey(key)
        database.readableDatabase.rawQuery(
            "SELECT value_json FROM ${HubDatabase.TABLE_KV} WHERE module_id = ? AND \"key\" = ?",
            arrayOf(moduleId, key),
        ).use { cursor ->
            if (!cursor.moveToFirst()) return null
            return KeyValueCodec.decode(cursor.getString(0))
        }
    }

    @Synchronized
    override fun set(moduleId: String, key: String, value: Any?) {
        KeyValueCodec.validateKey(key)
        val values = ContentValues().apply {
            put("module_id", moduleId)
            put("key", key)
            put("value_json", KeyValueCodec.encode(value))
            put("updated_at", System.currentTimeMillis())
        }
        database.writableDatabase.insertWithOnConflict(
            HubDatabase.TABLE_KV,
            null,
            values,
            SQLiteDatabase.CONFLICT_REPLACE,
        )
    }

    @Synchronized
    override fun delete(moduleId: String, key: String): Boolean {
        KeyValueCodec.validateKey(key)
        return database.writableDatabase.delete(
            HubDatabase.TABLE_KV,
            "module_id = ? AND \"key\" = ?",
            arrayOf(moduleId, key),
        ) > 0
    }

    @Synchronized
    override fun listKeys(moduleId: String): List<String> {
        val keys = mutableListOf<String>()
        database.readableDatabase.rawQuery(
            "SELECT \"key\" FROM ${HubDatabase.TABLE_KV} WHERE module_id = ? ORDER BY \"key\"",
            arrayOf(moduleId),
        ).use { cursor ->
            while (cursor.moveToNext()) {
                keys.add(cursor.getString(0))
            }
        }
        return keys
    }

    @Synchronized
    override fun clearModule(moduleId: String) {
        database.writableDatabase.delete(
            HubDatabase.TABLE_KV,
            "module_id = ?",
            arrayOf(moduleId),
        )
    }

    override fun clearModuleData(moduleId: String) {
        clearModule(moduleId)
    }
}
