package com.fleet.dpc.feature.enrollment

/**
 * Normalizes the secret supplied to bootstrap without Android or network
 * dependencies.
 */
internal object EnrollmentCredential {
    /**
     * Accepts a bare token, a percent-encoded token, or a full enroll link.
     *
     * Decodes only `%XX`: `+` is part of standard base64 secrets and must not
     * become a space.
     */
    fun normalize(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return trimmed

        val fromLink = trimmed.substringAfter("enroll_secret=", missingDelimiterValue = "")
            .substringBefore('&')
            .substringBefore('#')
        if (fromLink.isNotBlank() && trimmed.contains("://")) {
            return percentDecode(fromLink.trim())
        }
        return percentDecode(trimmed)
    }

    private fun percentDecode(value: String): String {
        if (!value.contains('%')) return value
        val out = StringBuilder(value.length)
        var i = 0
        while (i < value.length) {
            val c = value[i]
            if (c == '%' && i + 2 < value.length) {
                val code = value.substring(i + 1, i + 3).toIntOrNull(16)
                if (code != null) {
                    out.append(code.toChar())
                    i += 3
                    continue
                }
            }
            out.append(c)
            i++
        }
        return out.toString()
    }
}
