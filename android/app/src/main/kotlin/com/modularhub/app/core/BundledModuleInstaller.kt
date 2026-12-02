package com.modularhub.app.core

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

class BundledModuleInstaller(private val context: Context) {
    data class PreparedScript(
        val moduleId: String,
        val scriptPath: String,
        val permissions: Set<String>,
    )

    fun prepareScript(moduleId: String): PreparedScript {
        validateModuleId(moduleId)
        val assetRoot = "modules/$moduleId"
        val targetDir = File(context.filesDir, "modules/$moduleId")
        val bundledManifestJson = readAssetText("$assetRoot/manifest.json")
        val installedManifestFile = File(targetDir, "manifest.json")
        val installedManifestJson = if (installedManifestFile.isFile) {
            runCatching { installedManifestFile.readText() }.getOrNull()
        } else {
            null
        }
        if (BundledModuleUpdatePolicy.shouldReplaceInstalledModule(installedManifestJson, bundledManifestJson)) {
            if (targetDir.exists() && !targetDir.deleteRecursively()) {
                throw IOException("No se pudo reemplazar el módulo $moduleId")
            }
            copyAssetTree(assetRoot, targetDir)
        }
        if (!targetDir.isDirectory) {
            throw IOException("El módulo $moduleId no es un directorio válido")
        }

        val manifestFile = File(targetDir, "manifest.json")
        if (!manifestFile.isFile) {
            throw IOException("El módulo $moduleId no tiene manifest.json")
        }
        val manifest = JSONObject(manifestFile.readText())
        if (manifest.getString("id") != moduleId) {
            throw SecurityException("El id del manifiesto no coincide con el módulo solicitado")
        }
        if (manifest.getString("type") != "script") {
            throw IllegalArgumentException("El módulo $moduleId no es un script")
        }
        val entrypoint = manifest.getString("entrypoint")
        val permissions = readPermissions(manifest)
        val script = resolveScriptInsideModule(moduleId, entrypoint)
        return PreparedScript(moduleId, script.absolutePath, permissions)
    }

    private fun readPermissions(manifest: JSONObject): Set<String> {
        val array = manifest.optJSONArray("permissions") ?: return emptySet()
        val permissions = mutableSetOf<String>()
        for (index in 0 until array.length()) {
            val value = array.get(index)
            if (value !is String) {
                throw SecurityException("Los permisos del manifiesto deben ser strings")
            }
            permissions.add(value)
        }
        return permissions
    }

    private fun resolveScriptInsideModule(moduleId: String, entrypoint: String): File {
        val modulesRoot = File(context.filesDir, "modules").canonicalFile
        val moduleDir = File(modulesRoot, moduleId).canonicalFile
        val rootPrefix = modulesRoot.path + File.separator
        if (!moduleDir.path.startsWith(rootPrefix)) {
            throw SecurityException("El directorio del módulo sale del sandbox")
        }
        val modulePrefix = moduleDir.path + File.separator
        val script = File(moduleDir, entrypoint).canonicalFile
        if (!script.path.startsWith(modulePrefix)) {
            throw SecurityException("El entrypoint sale del sandbox del módulo")
        }
        if (!script.isFile) {
            throw IOException("No existe el entrypoint $entrypoint del módulo $moduleId")
        }
        return script
    }

    private fun readAssetText(assetPath: String): String {
        return context.assets.open(assetPath).bufferedReader().use { it.readText() }
    }

    private fun copyAssetTree(assetPath: String, target: File) {
        val children = context.assets.list(assetPath)
        if (children == null || children.isEmpty()) {
            val parent = target.parentFile
            if (parent != null && !parent.exists() && !parent.mkdirs()) {
                throw IOException("No se pudo crear ${parent.path}")
            }
            context.assets.open(assetPath).use { input ->
                FileOutputStream(target).use { output ->
                    input.copyTo(output)
                }
            }
            return
        }
        if (!target.exists() && !target.mkdirs()) {
            throw IOException("No se pudo crear ${target.path}")
        }
        for (child in children) {
            copyAssetTree("$assetPath/$child", File(target, child))
        }
    }

    private fun validateModuleId(moduleId: String) {
        if (!MODULE_ID_REGEX.matches(moduleId) || moduleId.contains("__")) {
            throw IllegalArgumentException("moduleId inválido: $moduleId")
        }
    }

    private companion object {
        val MODULE_ID_REGEX = Regex("^[a-z][a-z0-9_]{1,23}$")
    }
}
