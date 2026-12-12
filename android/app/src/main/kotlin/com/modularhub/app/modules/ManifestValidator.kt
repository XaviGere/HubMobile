package com.modularhub.app.modules

import org.json.JSONObject
import java.io.File

data class ValidatedManifest(
    val id: String,
    val name: String,
    val type: String,
    val version: String,
    val description: String,
    val entrypoint: String,
    val permissions: Set<String>,
    val unsupportedPermissions: Set<String>,
    val background: Boolean,
    val networkHosts: List<String>,
    val manifestJson: String,
)

object ManifestValidator {
    private val moduleIdRegex = Regex("^[a-z][a-z0-9_]{1,23}$")
    private val mcpToolNameRegex = Regex("^[a-z][a-z0-9_]{1,31}$")

    val supportedPermissions = setOf(
        "gps",
        "kv_storage",
        "mqtt",
        "invoke_scripts",
        "notifications",
        "bus",
        "network",
    )
    val roadmapPermissions = setOf(
        "ui_automation",
        "headless_browser",
        "local_ai",
        "widgets",
    )
    val knownPermissions = supportedPermissions + roadmapPermissions

    fun validateModuleId(moduleId: String) {
        if (!moduleIdRegex.matches(moduleId) || moduleId.contains("__")) {
            throw ModuleValidationException("id de módulo inválido: '$moduleId'")
        }
    }

    fun validate(manifestJson: String, packageRoot: File, expectedId: String): ValidatedManifest {
        val manifest = try {
            JSONObject(manifestJson)
        } catch (e: Exception) {
            throw ModuleValidationException("manifest.json no es JSON válido", e)
        }

        val id = requiredString(manifest, "id")
        validateModuleId(id)
        if (id != expectedId) {
            throw ModuleValidationException("el id del manifiesto '$id' no coincide con el catálogo '$expectedId'")
        }

        val type = requiredString(manifest, "type")
        if (type !in setOf("app", "script")) {
            throw ModuleValidationException("type debe ser 'app' o 'script'")
        }
        val version = requiredString(manifest, "version")
        val entrypoint = requiredString(manifest, "entrypoint")
        validateEntrypoint(entrypoint, packageRoot)

        val permissions = readPermissions(manifest)
        val unknown = permissions - knownPermissions
        if (unknown.isNotEmpty()) {
            throw ModuleValidationException("permisos desconocidos: ${unknown.sorted().joinToString(",")}")
        }

        validateMcpTools(manifest)
        validatePreinstall(manifest)
        val background = readOptionalBoolean(manifest, "background")
        val networkHosts = readNetworkHosts(manifest)

        return ValidatedManifest(
            id = id,
            name = requiredString(manifest, "name"),
            type = type,
            version = version,
            description = requiredString(manifest, "description"),
            entrypoint = entrypoint,
            permissions = permissions,
            unsupportedPermissions = permissions intersect roadmapPermissions,
            background = background,
            networkHosts = networkHosts,
            manifestJson = manifestJson,
        )
    }

    private fun validateEntrypoint(entrypoint: String, packageRoot: File) {
        PackagePathValidator.requireValid(entrypoint)
        val parts = entrypoint.split('/')
        if (parts.size < 2 || parts.first() != "src") {
            throw ModuleValidationException("entrypoint debe estar dentro de src/")
        }
        val rootCanonical = packageRoot.canonicalFile
        val candidate = File(rootCanonical, entrypoint.replace('/', File.separatorChar)).canonicalFile
        val prefix = rootCanonical.path + File.separator
        if (!candidate.path.startsWith(prefix)) {
            throw ModuleValidationException("entrypoint sale del sandbox del paquete")
        }
        if (!candidate.isFile) {
            throw ModuleValidationException("entrypoint no existe en el paquete: $entrypoint")
        }
    }

    private fun readPermissions(manifest: JSONObject): Set<String> {
        if (!manifest.has("permissions") || manifest.isNull("permissions")) return emptySet()
        val array = manifest.optJSONArray("permissions")
            ?: throw ModuleValidationException("permissions debe ser una lista")
        val permissions = mutableSetOf<String>()
        for (index in 0 until array.length()) {
            val permission = array.opt(index) as? String
                ?: throw ModuleValidationException("permissions[$index] debe ser un string")
            permissions.add(permission)
        }
        return permissions
    }

    private fun readNetworkHosts(manifest: JSONObject): List<String> {
        if (!manifest.has("network_hosts") || manifest.isNull("network_hosts")) return emptyList()
        val array = manifest.optJSONArray("network_hosts")
            ?: throw ModuleValidationException("network_hosts debe ser una lista")
        if (array.length() > 20) {
            throw ModuleValidationException("network_hosts admite un máximo de 20 hosts")
        }
        val hosts = mutableListOf<String>()
        for (index in 0 until array.length()) {
            val host = array.opt(index) as? String
                ?: throw ModuleValidationException("network_hosts[$index] debe ser un string")
            val normalized = host.trim().lowercase()
            if (!NetworkHostMatcher.isValidPattern(normalized)) {
                throw ModuleValidationException("network_hosts[$index] no es un hostname válido")
            }
            if (normalized !in hosts) hosts.add(normalized)
        }
        return hosts
    }

    private fun validateMcpTools(manifest: JSONObject) {
        if (!manifest.has("mcp_tools") || manifest.isNull("mcp_tools")) return
        val tools = manifest.optJSONArray("mcp_tools")
            ?: throw ModuleValidationException("mcp_tools debe ser una lista")
        for (index in 0 until tools.length()) {
            val tool = tools.optJSONObject(index)
                ?: throw ModuleValidationException("mcp_tools[$index] debe ser un objeto")
            val name = tool.opt("name") as? String
            if (name == null || !mcpToolNameRegex.matches(name) || name.contains("__")) {
                throw ModuleValidationException("mcp_tools[$index].name inválido")
            }
        }
    }

    private fun validatePreinstall(manifest: JSONObject) {
        if (!manifest.has("preinstall") || manifest.isNull("preinstall")) return
        if (manifest.opt("preinstall") !is Boolean) {
            throw ModuleValidationException("preinstall debe ser booleano")
        }
    }

    private fun readOptionalBoolean(manifest: JSONObject, key: String): Boolean {
        if (!manifest.has(key) || manifest.isNull(key)) return false
        return manifest.opt(key) as? Boolean
            ?: throw ModuleValidationException("$key debe ser booleano")
    }

    private fun requiredString(manifest: JSONObject, key: String): String {
        val value = manifest.opt(key) as? String
        if (value.isNullOrBlank()) {
            throw ModuleValidationException("manifest.$key debe ser un string no vacío")
        }
        return value
    }
}
