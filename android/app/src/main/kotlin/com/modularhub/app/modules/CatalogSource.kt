package com.modularhub.app.modules

import org.json.JSONObject
import java.io.InputStream

data class CatalogPackage(
    val id: String,
    val name: String,
    val type: String,
    val version: String,
    val description: String,
    val sizeBytes: Long,
    val sha256: String,
    val file: String,
    val preinstall: Boolean,
)

data class ModuleCatalog(val packages: List<CatalogPackage>) {
    fun find(packageId: String): CatalogPackage? = packages.firstOrNull { it.id == packageId }
}

interface CatalogSource {
    fun loadCatalog(): ModuleCatalog
    fun openPackage(entry: CatalogPackage): InputStream
}

object CatalogParser {
    private val sha256Regex = Regex("^[0-9a-fA-F]{64}$")

    fun parse(catalogJson: String): ModuleCatalog {
        val root = try {
            JSONObject(catalogJson)
        } catch (e: Exception) {
            throw ModuleValidationException("catalog.json no es JSON válido", e)
        }
        val rawPackages = root.optJSONArray("packages")
            ?: throw ModuleValidationException("catalog.json no contiene packages")
        val packages = mutableListOf<CatalogPackage>()
        val seenIds = mutableSetOf<String>()
        for (index in 0 until rawPackages.length()) {
            val item = rawPackages.optJSONObject(index)
                ?: throw ModuleValidationException("catalog.packages[$index] debe ser un objeto")
            val entry = parsePackage(item, index)
            if (!seenIds.add(entry.id)) {
                throw ModuleValidationException("catalog.json contiene el id duplicado '${entry.id}'")
            }
            packages.add(entry)
        }
        return ModuleCatalog(packages)
    }

    private fun parsePackage(item: JSONObject, index: Int): CatalogPackage {
        val context = "catalog.packages[$index]"
        val id = requiredString(item, "id", context)
        ManifestValidator.validateModuleId(id)
        val type = requiredString(item, "type", context)
        if (type !in setOf("app", "script")) {
            throw ModuleValidationException("$context.type debe ser 'app' o 'script'")
        }
        val sha256 = requiredString(item, "sha256", context)
        if (!sha256Regex.matches(sha256)) {
            throw ModuleValidationException("$context.sha256 debe ser hexadecimal de 64 caracteres")
        }
        val sizeBytes = item.optLong("size_bytes", -1L)
        if (sizeBytes < 0) {
            throw ModuleValidationException("$context.size_bytes debe ser un entero no negativo")
        }
        val file = requiredString(item, "file", context)
        PackagePathValidator.requireValid(file)
        val preinstall = if (!item.has("preinstall") || item.isNull("preinstall")) {
            false
        } else {
            item.opt("preinstall") as? Boolean
                ?: throw ModuleValidationException("$context.preinstall debe ser booleano")
        }
        return CatalogPackage(
            id = id,
            name = requiredString(item, "name", context),
            type = type,
            version = requiredString(item, "version", context),
            description = requiredString(item, "description", context),
            sizeBytes = sizeBytes,
            sha256 = sha256.lowercase(),
            file = file,
            preinstall = preinstall,
        )
    }

    private fun requiredString(item: JSONObject, key: String, context: String): String {
        val value = item.opt(key) as? String
        if (value.isNullOrBlank()) {
            throw ModuleValidationException("$context.$key debe ser un string no vacío")
        }
        return value
    }
}
