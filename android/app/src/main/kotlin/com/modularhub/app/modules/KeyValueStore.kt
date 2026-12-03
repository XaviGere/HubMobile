package com.modularhub.app.modules

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

class KeyValueValidationException(message: String) : Exception(message)

object KeyValueCodec {
    const val MAX_KEY_LENGTH = 128
    const val MAX_VALUE_BYTES = 256 * 1024

    fun validateKey(key: String) {
        if (key.isEmpty() || key.length > MAX_KEY_LENGTH) {
            throw KeyValueValidationException("key debe tener entre 1 y $MAX_KEY_LENGTH caracteres")
        }
    }

    fun encode(value: Any?): String {
        val encoded = when (value) {
            null, JSONObject.NULL -> "null"
            is String -> JSONObject.quote(value)
            is Boolean -> value.toString()
            is Int, is Long, is Double, is Float -> {
                val number = value as Number
                if (number is Double && (!number.isFinite() || number.isNaN())) {
                    throw KeyValueValidationException("value debe ser JSON válido")
                }
                if (number is Float && (!number.isFinite() || number.isNaN())) {
                    throw KeyValueValidationException("value debe ser JSON válido")
                }
                number.toString()
            }
            is JSONObject, is JSONArray -> value.toString()
            else -> throw KeyValueValidationException("value debe ser un valor JSON")
        }
        if (encoded.toByteArray(Charsets.UTF_8).size > MAX_VALUE_BYTES) {
            throw KeyValueValidationException("value serializado supera 256 KB")
        }
        return encoded
    }

    fun decode(encoded: String): Any? {
        val value = JSONTokener(encoded).nextValue()
        return if (value === JSONObject.NULL) null else value
    }
}

interface KeyValueStore {
    fun get(moduleId: String, key: String): Any?
    fun set(moduleId: String, key: String, value: Any?)
    fun delete(moduleId: String, key: String): Boolean
    fun listKeys(moduleId: String): List<String>
    fun clearModule(moduleId: String)
}

class InMemoryKeyValueStore : KeyValueStore {
    private val values = mutableMapOf<String, MutableMap<String, String>>()

    @Synchronized
    override fun get(moduleId: String, key: String): Any? {
        KeyValueCodec.validateKey(key)
        return values[moduleId]?.get(key)?.let { KeyValueCodec.decode(it) }
    }

    @Synchronized
    override fun set(moduleId: String, key: String, value: Any?) {
        KeyValueCodec.validateKey(key)
        values.getOrPut(moduleId) { mutableMapOf() }[key] = KeyValueCodec.encode(value)
    }

    @Synchronized
    override fun delete(moduleId: String, key: String): Boolean {
        KeyValueCodec.validateKey(key)
        return values[moduleId]?.remove(key) != null
    }

    @Synchronized
    override fun listKeys(moduleId: String): List<String> {
        return values[moduleId]?.keys?.sorted().orEmpty()
    }

    @Synchronized
    override fun clearModule(moduleId: String) {
        values.remove(moduleId)
    }
}
