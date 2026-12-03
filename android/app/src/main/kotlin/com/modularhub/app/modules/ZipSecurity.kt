package com.modularhub.app.modules

import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.zip.ZipInputStream

class ZipSecurityException(message: String) : IOException(message)

object ZipSecurity {
    const val MAX_ENTRIES = 500
    const val MAX_UNCOMPRESSED_BYTES = 50L * 1024L * 1024L

    private const val EOCD_SIGNATURE = 0x06054b50L
    private const val CENTRAL_SIGNATURE = 0x02014b50L
    private const val EOCD_MIN_LEN = 22
    private const val EOCD_MAX_SCAN = EOCD_MIN_LEN + 65_535
    private const val UNIX_VERSION_MADE_BY = 3
    private const val UNIX_FILE_TYPE_MASK = 0xF000
    private const val UNIX_SYMLINK_TYPE = 0xA000
    private const val ENCRYPTED_FLAG = 0x1

    fun extract(zipBytes: ByteArray, destination: File) {
        assertCentralDirectorySafe(zipBytes)
        val root = destination.canonicalFile
        if (!root.exists() && !root.mkdirs()) {
            throw IOException("No se pudo crear el staging ${root.path}")
        }

        var entryCount = 0
        var totalBytes = 0L
        val seenNames = mutableSetOf<String>()
        ZipInputStream(ByteArrayInputStream(zipBytes)).use { input ->
            val buffer = ByteArray(16 * 1024)
            while (true) {
                val entry = input.nextEntry ?: break
                entryCount++
                if (entryCount > MAX_ENTRIES) {
                    throw ZipSecurityException("El paquete supera el máximo de $MAX_ENTRIES entradas")
                }
                val name = entry.name
                if (!seenNames.add(name)) {
                    throw ZipSecurityException("Entrada duplicada en el zip: $name")
                }
                PackagePathValidator.requireValid(name, allowTrailingSlash = entry.isDirectory)
                val target = resolveInside(root, name)

                if (entry.isDirectory) {
                    if (!target.isDirectory && !target.mkdirs()) {
                        throw IOException("No se pudo crear el directorio ${target.path}")
                    }
                } else {
                    val parent = target.parentFile
                    if (parent != null && !parent.isDirectory && !parent.mkdirs()) {
                        throw IOException("No se pudo crear el directorio ${parent.path}")
                    }
                    FileOutputStream(target).use { output ->
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            totalBytes += read
                            if (totalBytes > MAX_UNCOMPRESSED_BYTES) {
                                throw ZipSecurityException("El paquete supera el máximo descomprimido de 50 MB")
                            }
                            output.write(buffer, 0, read)
                        }
                    }
                }
                input.closeEntry()
            }
        }
    }

    private fun resolveInside(root: File, name: String): File {
        val target = File(root, name.replace('/', File.separatorChar)).canonicalFile
        val prefix = root.path + File.separator
        if (!target.path.startsWith(prefix)) {
            throw ZipSecurityException("La entrada sale del staging: $name")
        }
        return target
    }

    private data class CentralEntry(
        val name: String,
        val versionMadeBy: Int,
        val flags: Int,
        val externalAttributes: Long,
    ) {
        fun isSymlink(): Boolean {
            val hostSystem = (versionMadeBy ushr 8) and 0xFF
            if (hostSystem != UNIX_VERSION_MADE_BY) return false
            val unixMode = ((externalAttributes ushr 16) and 0xFFFF).toInt()
            return (unixMode and UNIX_FILE_TYPE_MASK) == UNIX_SYMLINK_TYPE
        }
    }

    private fun assertCentralDirectorySafe(zipBytes: ByteArray) {
        val entries = readCentralDirectory(zipBytes)
        if (entries.size > MAX_ENTRIES) {
            throw ZipSecurityException("El paquete supera el máximo de $MAX_ENTRIES entradas")
        }
        if (entries.any { (it.flags and ENCRYPTED_FLAG) != 0 }) {
            throw ZipSecurityException("Los paquetes cifrados no están soportados")
        }
        val symlink = entries.firstOrNull { it.isSymlink() }
        if (symlink != null) {
            throw ZipSecurityException("El paquete contiene un symlink: ${symlink.name}")
        }
    }

    private fun readCentralDirectory(bytes: ByteArray): List<CentralEntry> {
        if (bytes.size < EOCD_MIN_LEN) {
            throw ZipSecurityException("Zip inválido: falta el directorio central")
        }
        val scanStart = maxOf(0, bytes.size - EOCD_MAX_SCAN)
        var eocdOffset = -1
        for (offset in bytes.size - EOCD_MIN_LEN downTo scanStart) {
            if (u32(bytes, offset) == EOCD_SIGNATURE) {
                val commentLength = u16(bytes, offset + 20)
                if (offset + EOCD_MIN_LEN + commentLength == bytes.size) {
                    eocdOffset = offset
                    break
                }
            }
        }
        if (eocdOffset < 0) {
            throw ZipSecurityException("Zip inválido: no se encontró EOCD")
        }

        val diskNumber = u16(bytes, eocdOffset + 4)
        val centralDisk = u16(bytes, eocdOffset + 6)
        if (diskNumber != 0 || centralDisk != 0) {
            throw ZipSecurityException("Zips multi-disco no están soportados")
        }
        val totalEntries = u16(bytes, eocdOffset + 10)
        val centralSize = u32(bytes, eocdOffset + 12)
        val centralOffset = u32(bytes, eocdOffset + 16)
        if (centralOffset > Int.MAX_VALUE || centralSize > Int.MAX_VALUE) {
            throw ZipSecurityException("Zip64 no está soportado")
        }
        val centralEnd = centralOffset + centralSize
        if (centralEnd > bytes.size.toLong()) {
            throw ZipSecurityException("Zip inválido: directorio central truncado")
        }

        val result = mutableListOf<CentralEntry>()
        var offset = centralOffset.toInt()
        repeat(totalEntries) {
            if (offset + 46 > bytes.size || u32(bytes, offset) != CENTRAL_SIGNATURE) {
                throw ZipSecurityException("Zip inválido: entrada de directorio central corrupta")
            }
            val versionMadeBy = u16(bytes, offset + 4)
            val flags = u16(bytes, offset + 8)
            val nameLength = u16(bytes, offset + 28)
            val extraLength = u16(bytes, offset + 30)
            val commentLength = u16(bytes, offset + 32)
            val externalAttributes = u32(bytes, offset + 38)
            val nameStart = offset + 46
            val recordEnd = nameStart + nameLength + extraLength + commentLength
            if (recordEnd > bytes.size) {
                throw ZipSecurityException("Zip inválido: nombre de entrada truncado")
            }
            val name = String(bytes, nameStart, nameLength, Charsets.UTF_8)
            result.add(CentralEntry(name, versionMadeBy, flags, externalAttributes))
            offset = recordEnd
        }
        return result
    }

    private fun u16(bytes: ByteArray, offset: Int): Int {
        return (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8)
    }

    private fun u32(bytes: ByteArray, offset: Int): Long {
        return (bytes[offset].toLong() and 0xFF) or
            ((bytes[offset + 1].toLong() and 0xFF) shl 8) or
            ((bytes[offset + 2].toLong() and 0xFF) shl 16) or
            ((bytes[offset + 3].toLong() and 0xFF) shl 24)
    }
}
