package com.modularhub.app.modules

/** Validación común de rutas relativas dentro de paquetes y catálogos. */
object PackagePathValidator {
    private val windowsDriveAbsolute = Regex("^[A-Za-z]:($|/)")

    fun invalidReason(path: String, allowTrailingSlash: Boolean = false): String? {
        if (path.isEmpty()) return "la ruta está vacía"
        if (path.startsWith("/") || windowsDriveAbsolute.matches(path)) return "ruta absoluta"
        if (path.any { it == '\\' || it.isISOControl() }) return "caracteres inválidos"

        val normalizedForParts = if (allowTrailingSlash) path.removeSuffix("/") else path
        if (normalizedForParts.isEmpty()) return "la ruta está vacía"
        val parts = normalizedForParts.split('/')
        if (parts.any { it.isEmpty() }) return "segmentos vacíos"
        if (parts.any { it == ".." }) return "contiene '..'"
        if (parts.any { it == "." }) return "contiene '.'"
        return null
    }

    fun requireValid(path: String, allowTrailingSlash: Boolean = false) {
        val reason = invalidReason(path, allowTrailingSlash)
        if (reason != null) {
            throw ModuleValidationException("Ruta de paquete inválida '$path': $reason")
        }
    }
}

class ModuleValidationException(message: String, cause: Throwable? = null) : Exception(message, cause)

class ModuleInstallException(message: String, cause: Throwable? = null) : Exception(message, cause)
