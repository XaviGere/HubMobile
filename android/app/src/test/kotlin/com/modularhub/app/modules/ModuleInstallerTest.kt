package com.modularhub.app.modules

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ModuleInstallerTest {
    @get:Rule
    val temp = TemporaryFolder()

    private class TestCatalogSource(
        private val entry: CatalogPackage,
        private val zipBytes: ByteArray,
    ) : CatalogSource {
        override fun loadCatalog(): ModuleCatalog = ModuleCatalog(listOf(entry))
        override fun openPackage(entry: CatalogPackage) = ByteArrayInputStream(zipBytes)
    }

    private class RecordingDataCleaner : ModuleDataCleaner {
        val clearedModuleIds = mutableListOf<String>()

        override fun clearModuleData(moduleId: String) {
            clearedModuleIds.add(moduleId)
        }
    }

    private class RecordingFirstBootStore : FirstBootStateStore {
        var completed = false

        override fun isFirstBootCompleted(): Boolean = completed

        override fun markFirstBootCompleted() {
            completed = true
        }
    }

    private data class Fixture(
        val installer: ModuleInstaller,
        val registry: InMemoryModuleRegistry,
        val filesDir: File,
        val dataCleaner: RecordingDataCleaner,
    )

    @Test
    fun `valid package installs files and registry row`() {
        val zipBytes = validZip()
        val fixture = fixture(zipBytes)

        val installed = fixture.installer.install("heartbeat")

        assertEquals("heartbeat", installed.id)
        assertEquals("script", installed.type)
        assertEquals("0.2.0", installed.version)
        assertTrue(File(fixture.filesDir, "modules/heartbeat/src/main.py").isFile)
        assertNotNull(fixture.registry.get("heartbeat"))

        val prepared = fixture.installer.prepareScript("heartbeat")
        assertTrue(prepared.scriptPath.endsWith("src" + File.separator + "main.py"))
        assertEquals(setOf("kv_storage"), prepared.permissions)
    }

    @Test
    fun `wrong sha does not extract or touch installed state`() {
        val zipBytes = validZip()
        val actual = Hashing.sha256Hex(zipBytes)
        val wrong = (if (actual.startsWith("0")) "1" else "0") + actual.drop(1)
        val fixture = fixture(zipBytes, sha256 = wrong)

        assertThrows(Exception::class.java) { fixture.installer.install("heartbeat") }

        assertNull(fixture.registry.get("heartbeat"))
        assertFalse(File(fixture.filesDir, "modules/heartbeat").exists())
    }

    @Test
    fun `zip slip entries are rejected`() {
        for (invalidName in listOf("../x", "/abs", "a\\b")) {
            val zipBytes = zipOf(
                linkedMapOf(
                    invalidName to bytes("bad"),
                    "manifest.json" to bytes(manifestJson()),
                    "src/main.py" to bytes("print('ok')"),
                ),
            )
            val fixture = fixture(zipBytes)

            assertThrows(Exception::class.java) { fixture.installer.install("heartbeat") }
            assertNull(fixture.registry.get("heartbeat"))
            assertFalse(File(fixture.filesDir, "modules/heartbeat").exists())
        }
    }

    @Test
    fun `symlink entries are rejected`() {
        val zipBytes = markFirstEntryAsSymlink(
            zipOf(
                linkedMapOf(
                    "link" to bytes("target"),
                    "manifest.json" to bytes(manifestJson()),
                    "src/main.py" to bytes("print('ok')"),
                ),
            ),
        )
        val fixture = fixture(zipBytes)

        val error = assertThrows(Exception::class.java) { fixture.installer.install("heartbeat") }

        assertTrue(error.message.orEmpty().contains("symlink"))
        assertNull(fixture.registry.get("heartbeat"))
    }

    @Test
    fun `uncompressed size limit is enforced with real bytes`() {
        val big = ByteArray(1024 * 1024)
        val entries = linkedMapOf<String, ByteArray>()
        entries["src/big.bin"] = big
        entries["manifest.json"] = bytes(manifestJson())
        entries["src/main.py"] = bytes("print('ok')")
        val zipBytes = zipOf(entries, repeatBigEntryTimes = 51)
        val fixture = fixture(zipBytes)

        assertThrows(Exception::class.java) { fixture.installer.install("heartbeat") }

        assertNull(fixture.registry.get("heartbeat"))
        assertFalse(File(fixture.filesDir, "modules/heartbeat").exists())
    }

    @Test
    fun `entry count limit is enforced`() {
        val entries = linkedMapOf<String, ByteArray>()
        for (index in 0..500) {
            entries["src/f$index.txt"] = bytes("x")
        }
        entries["manifest.json"] = bytes(manifestJson())
        entries["src/main.py"] = bytes("print('ok')")
        val fixture = fixture(zipOf(entries))

        assertThrows(Exception::class.java) { fixture.installer.install("heartbeat") }
        assertNull(fixture.registry.get("heartbeat"))
    }

    @Test
    fun `invalid manifests are rejected`() {
        val invalidManifests = listOf(
            manifestJson(id = "1bad"),
            manifestJson(id = "other"),
            manifestJson(permissions = "[\"does_not_exist\"]"),
            manifestJson(entrypoint = "main.py"),
        )
        for (manifest in invalidManifests) {
            val zipBytes = zipOf(
                linkedMapOf(
                    "manifest.json" to bytes(manifest),
                    "src/main.py" to bytes("print('ok')"),
                ),
            )
            val fixture = fixture(zipBytes)

            assertThrows(Exception::class.java) { fixture.installer.install("heartbeat") }
            assertNull(fixture.registry.get("heartbeat"))
            assertFalse(File(fixture.filesDir, "modules/heartbeat").exists())
        }
    }

    @Test
    fun `roadmap permissions are accepted and marked unsupported`() {
        val packageRoot = temp.newFolder("package-root")
        File(packageRoot, "src").mkdirs()
        File(packageRoot, "src/main.py").writeText("print('ok')")
        val manifest = ManifestValidator.validate(
            manifestJson(permissions = "[\"kv_storage\", \"widgets\"]"),
            packageRoot,
            "heartbeat",
        )

        assertEquals(setOf("kv_storage", "widgets"), manifest.permissions)
        assertEquals(setOf("widgets"), manifest.unsupportedPermissions)
    }

    @Test
    fun `background manifest field is optional and boolean`() {
        val packageRoot = temp.newFolder("package-root-background")
        File(packageRoot, "src").mkdirs()
        File(packageRoot, "src/main.py").writeText("print('ok')")
        val enabledJson = manifestJson().replace(
            "\"preinstall\": true",
            "\"preinstall\": true, \"background\": true",
        )
        val invalidJson = manifestJson().replace(
            "\"preinstall\": true",
            "\"preinstall\": true, \"background\": \"yes\"",
        )

        val enabled = ManifestValidator.validate(enabledJson, packageRoot, "heartbeat")
        val missing = ManifestValidator.validate(manifestJson(), packageRoot, "heartbeat")

        assertTrue(enabled.background)
        assertFalse(missing.background)
        assertThrows(ModuleValidationException::class.java) {
            ManifestValidator.validate(invalidJson, packageRoot, "heartbeat")
        }
    }

    @Test
    fun `network hosts are validated and propagated`() {
        val packageRoot = temp.newFolder("package-root-network-hosts")
        File(packageRoot, "src").mkdirs()
        File(packageRoot, "src/main.py").writeText("print('ok')")
        val validJson = manifestJson().replace(
            "\"preinstall\": true",
            "\"preinstall\": true, \"network_hosts\": [\"tile.openstreetmap.org\", \"*.example.org\"]",
        )

        val manifest = ManifestValidator.validate(validJson, packageRoot, "heartbeat")

        assertEquals(listOf("tile.openstreetmap.org", "*.example.org"), manifest.networkHosts)

        val invalidHosts = listOf(
            "\"https://tile.openstreetmap.org\"",
            "\"tile.openstreetmap.org:443\"",
            "\"*openstreetmap.org\"",
            "\"bad host.org\"",
        )
        for (invalidHost in invalidHosts) {
            val invalidJson = manifestJson().replace(
                "\"preinstall\": true",
                "\"preinstall\": true, \"network_hosts\": [$invalidHost]",
            )
            assertThrows(ModuleValidationException::class.java) {
                ManifestValidator.validate(invalidJson, packageRoot, "heartbeat")
            }
        }

        val tooMany = (1..21).joinToString(",") { "\"h$it.example.org\"" }
        val tooManyJson = manifestJson().replace(
            "\"preinstall\": true",
            "\"preinstall\": true, \"network_hosts\": [$tooMany]",
        )
        assertThrows(ModuleValidationException::class.java) {
            ManifestValidator.validate(tooManyJson, packageRoot, "heartbeat")
        }
    }

    @Test
    fun `preinstall installs only on first boot`() {
        val zipBytes = validZip()
        val fixture = fixture(zipBytes)
        val firstBoot = RecordingFirstBootStore()

        val first = fixture.installer.installPreinstallsIfEmpty(firstBoot)
        assertEquals(1, first.size)
        assertTrue(firstBoot.completed)
        val second = fixture.installer.installPreinstallsIfEmpty(firstBoot)
        assertTrue(second.isEmpty())
    }

    @Test
    fun `preinstalls do not return after uninstalling everything`() {
        val zipBytes = validZip()
        val fixture = fixture(zipBytes)
        val firstBoot = RecordingFirstBootStore()

        assertEquals(1, fixture.installer.installPreinstallsIfEmpty(firstBoot).size)
        fixture.installer.uninstall("heartbeat")

        assertFalse(fixture.registry.anyInstalled())
        assertTrue(fixture.installer.installPreinstallsIfEmpty(firstBoot).isEmpty())
    }

    @Test
    fun `existing modules mark first boot without reinstalling preinstalls`() {
        val zipBytes = validZip()
        val fixture = fixture(zipBytes)
        val firstBoot = RecordingFirstBootStore()
        fixture.registry.upsert(
            InstalledModule(
                id = "heartbeat",
                type = "script",
                version = "0.1.0",
                sha256 = "a".repeat(64),
                manifestJson = manifestJson(),
                installedAt = 1L,
            ),
        )

        val installed = fixture.installer.installPreinstallsIfEmpty(firstBoot)

        assertTrue(installed.isEmpty())
        assertTrue(firstBoot.completed)
        assertEquals("0.1.0", fixture.registry.get("heartbeat")?.version)
    }

    @Test
    fun `uninstall keeps module data by default and deletes it when requested`() {
        val zipBytes = validZip()
        val fixture = fixture(zipBytes)

        fixture.installer.install("heartbeat")
        fixture.installer.uninstall("heartbeat")
        assertTrue(fixture.dataCleaner.clearedModuleIds.isEmpty())

        fixture.installer.install("heartbeat")
        fixture.installer.uninstall("heartbeat", deleteData = true)
        assertEquals(listOf("heartbeat"), fixture.dataCleaner.clearedModuleIds)
    }

    private fun fixture(zipBytes: ByteArray, sha256: String = Hashing.sha256Hex(zipBytes)): Fixture {
        val filesDir = temp.newFolder("files-${System.nanoTime()}")
        val entry = CatalogPackage(
            id = "heartbeat",
            name = "Heartbeat",
            type = "script",
            version = "0.2.0",
            description = "test",
            sizeBytes = zipBytes.size.toLong(),
            sha256 = sha256,
            file = "packages/heartbeat-0.2.0.zip",
            preinstall = true,
        )
        val registry = InMemoryModuleRegistry()
        val dataCleaner = RecordingDataCleaner()
        return Fixture(
            ModuleInstaller(
                filesDir,
                TestCatalogSource(entry, zipBytes),
                registry,
                dataCleaner = dataCleaner,
            ),
            registry,
            filesDir,
            dataCleaner,
        )
    }

    private fun validZip(): ByteArray {
        return zipOf(
            linkedMapOf(
                "manifest.json" to bytes(manifestJson()),
                "icon.png" to bytes("png"),
                "src/main.py" to bytes("print('ok')"),
            ),
        )
    }

    private fun manifestJson(
        id: String = "heartbeat",
        permissions: String = "[\"kv_storage\"]",
        entrypoint: String = "src/main.py",
    ): String {
        return """
            {
              "id": "$id",
              "name": "Heartbeat",
              "type": "script",
              "version": "0.2.0",
              "description": "test",
              "entrypoint": "$entrypoint",
              "permissions": $permissions,
              "preinstall": true
            }
        """.trimIndent()
    }

    private fun bytes(value: String): ByteArray = value.toByteArray(Charsets.UTF_8)

    private fun zipOf(entries: Map<String, ByteArray>, repeatBigEntryTimes: Int = 1): ByteArray {
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            for ((name, data) in entries) {
                zip.putNextEntry(ZipEntry(name))
                if (name == "src/big.bin" && repeatBigEntryTimes > 1) {
                    repeat(repeatBigEntryTimes) { zip.write(data) }
                } else {
                    zip.write(data)
                }
                zip.closeEntry()
            }
        }
        return output.toByteArray()
    }

    private fun markFirstEntryAsSymlink(zipBytes: ByteArray): ByteArray {
        val copy = zipBytes.copyOf()
        val signature = byteArrayOf(0x50, 0x4B, 0x01, 0x02)
        for (index in 0 until copy.size - signature.size) {
            if (copy[index] == signature[0] && copy[index + 1] == signature[1] &&
                copy[index + 2] == signature[2] && copy[index + 3] == signature[3]
            ) {
                copy[index + 5] = 3
                copy[index + 38] = 0x00
                copy[index + 39] = 0x00
                copy[index + 40] = 0xFF.toByte()
                copy[index + 41] = 0xA1.toByte()
                return copy
            }
        }
        throw AssertionError("No se encontró el directorio central del zip de prueba")
    }
}
