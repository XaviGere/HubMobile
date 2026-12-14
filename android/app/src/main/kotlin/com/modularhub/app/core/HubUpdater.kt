package com.modularhub.app.core

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

class HubUpdateException(message: String) : Exception(message)

data class HubUpdateInfo(
    val available: Boolean,
    val currentBuild: Long,
    val latestBuild: Long,
    val sizeBytes: Long,
    val publishedAt: String,
) {
    fun toMap(): Map<String, Any?> {
        return mapOf(
            "available" to available,
            "currentBuild" to currentBuild,
            "latestBuild" to latestBuild,
            "sizeBytes" to sizeBytes,
            "publishedAt" to publishedAt,
        )
    }
}

class HubUpdater(private val context: Context) {
    private data class PublishedUpdate(
        val build: Long,
        val versionName: String,
        val sha256: String,
        val sizeBytes: Long,
        val commit: String,
        val publishedAt: String,
    )

    fun checkForUpdate(): HubUpdateInfo {
        val published = fetchPublishedUpdate()
        val currentBuild = installedVersionCode()
        return HubUpdateInfo(
            available = published.build > currentBuild,
            currentBuild = currentBuild,
            latestBuild = published.build,
            sizeBytes = published.sizeBytes,
            publishedAt = published.publishedAt,
        )
    }

    fun downloadAndInstall(): Map<String, Any?> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !context.packageManager.canRequestPackageInstalls()
        ) {
            openUnknownSourcesSettings()
            return mapOf(
                "status" to "unknown_sources_required",
                "message" to "Android requiere permitir instalaciones de orígenes desconocidos para actualizar el Hub.",
            )
        }

        val published = fetchPublishedUpdate()
        val currentBuild = installedVersionCode()
        if (published.build <= currentBuild) {
            return mapOf(
                "status" to "no_update",
                "message" to "El Hub ya está actualizado.",
            )
        }

        val apkFile = downloadVerifiedApk(published)
        installApk(apkFile)
        apkFile.delete()
        CoreEventCenter.emitUpdateState("installing", "Instalación iniciada")
        return mapOf(
            "status" to "installing",
            "message" to "Descarga verificada. Confirmá la instalación cuando Android lo solicite.",
        )
    }

    fun cleanCachedUpdates() {
        val updatesDir = updatesDir()
        val files = updatesDir.listFiles() ?: return
        for (file in files) {
            if (file.isFile && (file.name.endsWith(".apk") || file.name.endsWith(".download"))) {
                if (!file.delete()) {
                    Log.w(TAG, "No se pudo borrar el APK viejo ${file.name}")
                }
            }
        }
    }

    private fun fetchPublishedUpdate(): PublishedUpdate {
        val connection = openHttpsGet(VERSION_JSON_URL)
        val bytes = try {
            connection.inputStream.use { readLimited(it, MAX_VERSION_JSON_BYTES) }
        } finally {
            connection.disconnect()
        }
        if (bytes.size > MAX_VERSION_JSON_BYTES) {
            throw HubUpdateException("version.json supera el máximo permitido de 64 KB")
        }
        val root = try {
            JSONObject(String(bytes, Charsets.UTF_8))
        } catch (e: Exception) {
            throw HubUpdateException("version.json no es JSON válido")
        }
        return validateVersionJson(root)
    }

    private fun validateVersionJson(root: JSONObject): PublishedUpdate {
        val build = (root.opt("build") as? Number)?.toLong()
            ?: throw HubUpdateException("version.json inválido: build debe ser un entero positivo")
        if (build <= 0L || build > Int.MAX_VALUE) {
            throw HubUpdateException("version.json inválido: build debe ser un entero positivo")
        }
        val versionName = root.opt("version_name") as? String
        if (versionName.isNullOrBlank()) {
            throw HubUpdateException("version.json inválido: version_name es obligatorio")
        }
        val sha256 = root.opt("sha256") as? String
        if (sha256 == null || !SHA256_REGEX.matches(sha256)) {
            throw HubUpdateException("version.json inválido: sha256 debe tener 64 hex")
        }
        val sizeBytes = (root.opt("size_bytes") as? Number)?.toLong()
            ?: throw HubUpdateException("version.json inválido: size_bytes debe ser positivo")
        if (sizeBytes <= 0L || sizeBytes >= MAX_APK_BYTES) {
            throw HubUpdateException("version.json inválido: size_bytes fuera de rango")
        }
        val commit = root.opt("commit") as? String
        if (commit.isNullOrBlank()) {
            throw HubUpdateException("version.json inválido: commit es obligatorio")
        }
        val publishedAt = root.opt("published_at") as? String
        if (publishedAt.isNullOrBlank()) {
            throw HubUpdateException("version.json inválido: published_at es obligatorio")
        }
        return PublishedUpdate(
            build = build,
            versionName = versionName,
            sha256 = sha256.lowercase(),
            sizeBytes = sizeBytes,
            commit = commit,
            publishedAt = publishedAt,
        )
    }

    private fun downloadVerifiedApk(published: PublishedUpdate): File {
        val updates = updatesDir()
        if (!updates.isDirectory && !updates.mkdirs()) {
            throw IOException("No se pudo crear el directorio de actualizaciones")
        }
        val target = File(updates, "hub-update-${published.build}.apk")
        val temporary = File(updates, "hub-update-${published.build}.download")
        temporary.delete()

        val digest = MessageDigest.getInstance("SHA-256")
        var downloaded = 0L
        var lastEmittedBytes = -1L
        var lastEmitAt = 0L
        val connection = openHttpsGet(APK_URL)
        try {
            connection.inputStream.use { input ->
                temporary.outputStream().buffered().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        if (read == 0) continue
                        downloaded += read
                        if (downloaded > published.sizeBytes) {
                            throw HubUpdateException("La descarga supera el tamaño publicado")
                        }
                        digest.update(buffer, 0, read)
                        output.write(buffer, 0, read)
                        val now = System.currentTimeMillis()
                        if (downloaded != lastEmittedBytes && now - lastEmitAt >= 200L) {
                            CoreEventCenter.emitUpdateProgress(downloaded, published.sizeBytes)
                            lastEmittedBytes = downloaded
                            lastEmitAt = now
                        }
                    }
                }
            }
        } catch (e: Exception) {
            temporary.delete()
            throw e
        } finally {
            connection.disconnect()
        }

        CoreEventCenter.emitUpdateProgress(downloaded, published.sizeBytes)
        if (downloaded != published.sizeBytes) {
            temporary.delete()
            throw HubUpdateException("La descarga quedó incompleta; reintentá en unos minutos")
        }
        val actualSha256 = digest.digest().joinToString("") { "%02x".format(it) }
        if (!actualSha256.equals(published.sha256, ignoreCase = true)) {
            temporary.delete()
            throw HubUpdateException("El APK descargado no coincide con el publicado; reintentá en unos minutos")
        }
        target.delete()
        if (!temporary.renameTo(target)) {
            temporary.delete()
            throw IOException("No se pudo guardar el APK verificado")
        }
        return target
    }

    private fun installApk(apkFile: File) {
        val packageInstaller = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        val sessionId = packageInstaller.createSession(params)
        val session = packageInstaller.openSession(sessionId)
        try {
            session.openWrite("modular-hub-update.apk", 0L, apkFile.length()).use { output ->
                FileInputStream(apkFile).use { input ->
                    input.copyTo(output, 64 * 1024)
                }
                session.fsync(output)
            }
            val statusIntent = Intent(context, HubUpdateInstallReceiver::class.java).apply {
                action = ACTION_INSTALL_STATUS
                `package` = context.packageName
            }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
            val pendingIntent = PendingIntent.getBroadcast(context, REQUEST_INSTALL_STATUS, statusIntent, flags)
            session.commit(pendingIntent.intentSender)
        } finally {
            session.close()
        }
    }

    private fun installedVersionCode(): Long {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            info.versionCode.toLong()
        }
    }

    private fun openUnknownSourcesSettings() {
        val intent = Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:${context.packageName}"),
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    }

    private fun updatesDir(): File = File(context.cacheDir, "updates")

    private fun openHttpsGet(url: String): HttpURLConnection {
        var current = URL(url)
        repeat(MAX_REDIRECTS + 1) { redirectIndex ->
            if (!current.protocol.equals("https", ignoreCase = true)) {
                throw HubUpdateException("Sólo se permiten descargas https")
            }
            val connection = current.openConnection() as HttpURLConnection
            connection.instanceFollowRedirects = false
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            connection.setRequestProperty("User-Agent", "ModularHub-Updater")
            val code = connection.responseCode
            if (code in 200..299) {
                return connection
            }
            if (code !in REDIRECT_CODES || redirectIndex == MAX_REDIRECTS) {
                val error = IOException("Descarga HTTP $code")
                connection.disconnect()
                throw error
            }
            val location = connection.getHeaderField("Location")
            connection.disconnect()
            if (location.isNullOrBlank()) {
                throw IOException("Redirección HTTP $code sin Location")
            }
            current = URL(current, location)
            if (!current.protocol.equals("https", ignoreCase = true)) {
                throw HubUpdateException("Redirección bloqueada: destino no https")
            }
        }
        throw IOException("Demasiadas redirecciones")
    }

    private fun readLimited(input: InputStream, maxBytes: Int): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        var total = 0
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            if (total > maxBytes) {
                throw HubUpdateException("version.json supera el máximo permitido de 64 KB")
            }
            output.write(buffer, 0, read)
        }
        return output.toByteArray()
    }

    companion object {
        private const val TAG = "HubUpdater"
        private const val VERSION_JSON_URL = "https://github.com/XaviGere/HubMobile/releases/download/latest-dev/version.json"
        private const val APK_URL = "https://github.com/XaviGere/HubMobile/releases/download/latest-dev/modular-hub-dev.apk"
        private const val MAX_VERSION_JSON_BYTES = 64 * 1024
        private const val MAX_APK_BYTES = 300L * 1024L * 1024L
        private const val CONNECT_TIMEOUT_MS = 10_000
        private const val READ_TIMEOUT_MS = 15_000
        private const val MAX_REDIRECTS = 4
        private const val REQUEST_INSTALL_STATUS = 4301
        private val SHA256_REGEX = Regex("^[0-9a-fA-F]{64}$")
        private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
        const val ACTION_INSTALL_STATUS = "com.modularhub.app.action.HUB_UPDATE_INSTALL_STATUS"
    }
}

class HubUpdateInstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != HubUpdater.ACTION_INSTALL_STATUS) return
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirmation = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_INSTALL_INTENT, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_INSTALL_INTENT)
                }
                if (confirmation != null) {
                    confirmation.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    try {
                        context.startActivity(confirmation)
                    } catch (e: Exception) {
                        Log.e(TAG, "No se pudo abrir la confirmación de instalación", e)
                        CoreEventCenter.emitUpdateState("error", "No se pudo abrir la confirmación de instalación")
                    }
                }
            }
            PackageInstaller.STATUS_SUCCESS -> {
                CoreEventCenter.emitUpdateState("installed", "Hub actualizado")
            }
            PackageInstaller.STATUS_FAILURE_CONFLICT,
            PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> {
                CoreEventCenter.emitUpdateState(
                    "error",
                    "El APK nuevo está firmado con otra clave. Desinstalá el Hub una vez e instalá el nuevo a mano (exportá antes tus datos)",
                )
            }
            else -> {
                val detail = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty()
                val message = if (detail.isBlank()) {
                    "Android no pudo instalar la actualización (estado $status)"
                } else {
                    "Android no pudo instalar la actualización: $detail"
                }
                CoreEventCenter.emitUpdateState("error", message)
            }
        }
    }

    private companion object {
        const val TAG = "HubUpdateInstall"
        const val EXTRA_INSTALL_INTENT = "android.content.pm.extra.INTENT"
    }
}
