package com.modularhub.app.modules

data class InstalledModule(
    val id: String,
    val type: String,
    val version: String,
    val sha256: String,
    val manifestJson: String,
    val installedAt: Long,
)

interface ModuleRegistry {
    fun upsert(module: InstalledModule)
    fun get(moduleId: String): InstalledModule?
    fun list(): List<InstalledModule>
    fun remove(moduleId: String): Boolean
    fun anyInstalled(): Boolean
}

class InMemoryModuleRegistry : ModuleRegistry {
    private val modules = mutableMapOf<String, InstalledModule>()

    @Synchronized
    override fun upsert(module: InstalledModule) {
        modules[module.id] = module
    }

    @Synchronized
    override fun get(moduleId: String): InstalledModule? = modules[moduleId]

    @Synchronized
    override fun list(): List<InstalledModule> = modules.values.sortedBy { it.id }

    @Synchronized
    override fun remove(moduleId: String): Boolean = modules.remove(moduleId) != null

    @Synchronized
    override fun anyInstalled(): Boolean = modules.isNotEmpty()
}
