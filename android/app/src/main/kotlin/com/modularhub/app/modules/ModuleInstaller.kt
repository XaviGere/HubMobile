package com.modularhub.app.modules

import java.io.File
import java.io.IOException

interface ModuleProcessController {
    fun stopModuleProcesses(moduleId: String)
}

interface ModuleDataCleaner {
    fun clearModuleData(moduleId: String)
}

interface FirstBootStateStore {
    fun isFirstBootCompleted(): Boolean
    fun markFirstBootCompleted()
}

data class PreparedScript(
    val moduleId: String,
    val scriptPath: String,
    val permissions: Set<String>,
)

data class PreparedMiniApp(
    val moduleId: String,
    val name: String,
    val moduleDir: String,
    val entrypoint: String,
    val permissions: Set<String>,
    val background: Boolean,
    val networkHosts: List<String>,
)

data class CatalogPackageState(
    val entry: CatalogPackage,
    val installed: InstalledModule?,
) {
    val shaVerified: Boolean
        get() = installed?.sha256 == entry.sha256
}

class ModuleInstaller(
    private val filesDir: File,
    private val catalogSource: CatalogSource,
    private val registry: ModuleRegistry,
    private val processController: ModuleProcessController? = null,
    private val dataCleaner: ModuleDataCleaner? = null,
) {
    @Synchronized
    fun install(packageId: String): InstalledModule {
        ManifestValidator.validateModuleId(packageId)
        val entry = catalogSource.loadCatalog().find(packageId)
            ?: throw ModuleInstallException("El paquete '$packageId' no existe en el catálogo")

        val zipBytes = catalogSource.openPackage(entry).use { it.readBytes() }
        val actualSha256 = Hashing.sha256Hex(zipBytes)
        if (!actualSha256.equals(entry.sha256, ignoreCase = true)) {
            throw ModuleInstallException(
                "SHA-256 inválido para '$packageId': esperado ${entry.sha256}, obtenido $actualSha256",
            )
        }

        val stagingRoot = File(filesDir, STAGING_DIR_NAME)
        val staging = File(stagingRoot, "$packageId-${System.nanoTime()}")
        if (!staging.mkdirs()) {
            throw IOException("No se pudo crear el staging ${staging.path}")
        }

        try {
            ZipSecurity.extract(zipBytes, staging)
            val manifestFile = File(staging, "manifest.json")
            if (!manifestFile.isFile) {
                throw ModuleValidationException("El paquete no contiene manifest.json")
            }
            val manifest = ManifestValidator.validate(
                manifestFile.readText(Charsets.UTF_8),
                staging,
                entry.id,
            )
            val record = InstalledModule(
                id = manifest.id,
                type = manifest.type,
                version = manifest.version,
                sha256 = entry.sha256.lowercase(),
                manifestJson = manifest.manifestJson,
                installedAt = System.currentTimeMillis(),
            )
            val target = moduleDirFor(manifest.id)
            replaceAndRegister(staging, target, record)
            return record
        } finally {
            if (staging.exists()) {
                staging.deleteRecursively()
            }
        }
    }

    @Synchronized
    fun installPreinstallsIfEmpty(firstBootStore: FirstBootStateStore): List<InstalledModule> {
        if (firstBootStore.isFirstBootCompleted()) return emptyList()
        if (registry.anyInstalled()) {
            firstBootStore.markFirstBootCompleted()
            return emptyList()
        }
        val installed = mutableListOf<InstalledModule>()
        for (entry in catalogSource.loadCatalog().packages.filter { it.preinstall }) {
            installed.add(install(entry.id))
        }
        firstBootStore.markFirstBootCompleted()
        return installed
    }

    fun listCatalog(): List<CatalogPackageState> {
        val installedById = registry.list().associateBy { it.id }
        return catalogSource.loadCatalog().packages.map { entry ->
            CatalogPackageState(entry, installedById[entry.id])
        }
    }

    @Synchronized
    fun uninstall(moduleId: String, deleteData: Boolean = false) {
        ManifestValidator.validateModuleId(moduleId)
        processController?.stopModuleProcesses(moduleId)
        val target = resolveExistingModuleDir(moduleId)
        if (target.exists() && !target.deleteRecursively()) {
            throw IOException("No se pudo borrar el módulo '$moduleId'")
        }
        registry.remove(moduleId)
        if (deleteData) {
            dataCleaner?.clearModuleData(moduleId)
        }
    }

    fun clearData(moduleId: String) {
        ManifestValidator.validateModuleId(moduleId)
        val cleaner = dataCleaner
            ?: throw IllegalStateException("El KV Store no está configurado para limpiar datos")
        cleaner.clearModuleData(moduleId)
    }

    fun prepareScript(moduleId: String): PreparedScript {
        val prepared = prepareInstalledModule(moduleId, "script")
        return PreparedScript(moduleId, prepared.entrypointFile.absolutePath, prepared.manifest.permissions)
    }

    fun prepareMiniApp(moduleId: String): PreparedMiniApp {
        val prepared = prepareInstalledModule(moduleId, "app")
        return PreparedMiniApp(
            moduleId = moduleId,
            name = prepared.manifest.name,
            moduleDir = prepared.moduleDir.absolutePath,
            entrypoint = prepared.manifest.entrypoint,
            permissions = prepared.manifest.permissions,
            background = prepared.manifest.background,
            networkHosts = prepared.manifest.networkHosts,
        )
    }

    private fun prepareInstalledModule(moduleId: String, expectedType: String): PreparedModuleEntrypoint {
        ManifestValidator.validateModuleId(moduleId)
        val installed = registry.get(moduleId)
            ?: throw ModuleInstallException("El módulo '$moduleId' no está instalado")
        if (installed.type != expectedType) {
            throw ModuleInstallException("El módulo '$moduleId' no es de tipo $expectedType")
        }
        val moduleDir = resolveExistingModuleDir(moduleId)
        if (!moduleDir.isDirectory) {
            throw ModuleInstallException("El módulo '$moduleId' no tiene archivos instalados")
        }
        val manifest = ManifestValidator.validate(installed.manifestJson, moduleDir, moduleId)
        val entrypointFile = resolveEntrypointFile(moduleDir, manifest.entrypoint)
        return PreparedModuleEntrypoint(moduleDir, manifest, entrypointFile)
    }

    private fun replaceAndRegister(staging: File, target: File, record: InstalledModule) {
        val parent = target.parentFile
        if (parent != null && !parent.isDirectory && !parent.mkdirs()) {
            throw IOException("No se pudo crear ${parent.path}")
        }
        var backup: File? = null
        var moved = false
        try {
            if (target.exists()) {
                backup = File(parent, ".${record.id}.backup-${System.nanoTime()}")
                if (!target.renameTo(backup)) {
                    throw IOException("No se pudo mover la versión previa de '${record.id}' a backup")
                }
            }
            if (!staging.renameTo(target)) {
                throw IOException("No se pudo instalar '${record.id}' de forma atómica")
            }
            moved = true
            registry.upsert(record)
            backup?.deleteRecursively()
        } catch (e: Exception) {
            if (moved) {
                target.deleteRecursively()
            }
            if (backup != null && backup.exists() && !target.exists()) {
                backup.renameTo(target)
            }
            throw e
        }
    }

    private data class PreparedModuleEntrypoint(
        val moduleDir: File,
        val manifest: ValidatedManifest,
        val entrypointFile: File,
    )

    private fun moduleDirFor(moduleId: String): File {
        return File(File(filesDir, MODULES_DIR_NAME), moduleId)
    }

    private fun resolveExistingModuleDir(moduleId: String): File {
        val modulesRoot = File(filesDir, MODULES_DIR_NAME).canonicalFile
        val moduleDir = File(modulesRoot, moduleId).canonicalFile
        val rootPrefix = modulesRoot.path + File.separator
        if (!moduleDir.path.startsWith(rootPrefix)) {
            throw ModuleValidationException("El directorio del módulo sale del sandbox")
        }
        return moduleDir
    }

    private fun resolveEntrypointFile(moduleDir: File, entrypoint: String): File {
        val rootCanonical = moduleDir.canonicalFile
        val script = File(rootCanonical, entrypoint.replace('/', File.separatorChar)).canonicalFile
        val modulePrefix = rootCanonical.path + File.separator
        if (!script.path.startsWith(modulePrefix)) {
            throw ModuleValidationException("El entrypoint sale del sandbox del módulo")
        }
        if (!script.isFile) {
            throw ModuleInstallException("No existe el entrypoint $entrypoint")
        }
        return script
    }

    private companion object {
        const val MODULES_DIR_NAME = "modules"
        const val STAGING_DIR_NAME = ".module-staging"
    }
}
