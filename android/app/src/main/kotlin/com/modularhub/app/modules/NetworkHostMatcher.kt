package com.modularhub.app.modules

object NetworkHostMatcher {
    private const val MAX_HOST_LENGTH = 253
    private const val MAX_LABEL_LENGTH = 63

    fun isValidPattern(pattern: String): Boolean {
        if (pattern.isBlank() || pattern.length > MAX_HOST_LENGTH + 2) return false
        if (pattern.startsWith("*.")) {
            return isValidHostname(pattern.substring(2))
        }
        if (pattern.contains('*')) return false
        return isValidHostname(pattern)
    }

    fun isRequestAllowed(patterns: List<String>, scheme: String?, host: String?): Boolean {
        return scheme?.lowercase() == "https" && matches(patterns, host)
    }

    fun matches(patterns: List<String>, host: String?): Boolean {
        val normalizedHost = normalizeHost(host) ?: return false
        for (pattern in patterns) {
            val normalizedPattern = pattern.lowercase()
            if (normalizedPattern.startsWith("*.")) {
                val suffix = normalizedPattern.substring(2)
                if (normalizedHost.endsWith(".$suffix")) return true
            } else if (normalizedHost == normalizedPattern) {
                return true
            }
        }
        return false
    }

    private fun normalizeHost(host: String?): String? {
        val normalized = host?.trim()?.trimEnd('.')?.lowercase().orEmpty()
        return normalized.takeIf { it.isNotEmpty() }
    }

    private fun isValidHostname(hostname: String): Boolean {
        if (hostname.isBlank() || hostname.length > MAX_HOST_LENGTH) return false
        if (hostname.startsWith('.') || hostname.endsWith('.')) return false
        if (hostname.any { it.isWhitespace() || it in "/\\?#@:" }) return false
        val labels = hostname.split('.')
        if (labels.any { it.isEmpty() || it.length > MAX_LABEL_LENGTH }) return false
        return labels.all { label ->
            label.all { it.isLetterOrDigit() || it == '-' } &&
                !label.startsWith('-') &&
                !label.endsWith('-')
        }
    }
}
