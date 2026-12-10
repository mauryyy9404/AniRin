package com.anirin.diagnostics

import java.net.URI

/** Central privacy boundary for every diagnostic sink and exported report. */
internal object DiagnosticRedactor {
    private const val REDACTED = "<redacted>"

    private val urlPattern = Regex("(?i)\\b(?:https?|wss?)://[^\\s\\]})>,\"']+")
    private val bearerPattern = Regex("(?i)\\bBearer\\s+[A-Za-z0-9._~+\\-/]+=*")
    private val basicPattern = Regex("(?i)\\bBasic\\s+[A-Za-z0-9+/]+=*")
    private val oauthCallbackPattern = Regex("(?i)\\b(?:anirin://|com\\.anirin://auth/simkl|discord-[0-9]+:/)[^\\s\\]})>,\"']+")
    private val diagnosticCode = Regex("(?:[A-Z][A-Z0-9]{1,12}-[0-9]{2,3}|[1-5][0-9]{2})")
    private val emailPattern = Regex("(?i)\\b[A-Z0-9._%+-]+@[A-Z0-9.-]+\\.[A-Z]{2,}\\b")
    private val jwtPattern = Regex("\\beyJ[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}\\b")
    private val sensitiveAssignment = Regex(
        pattern = "(?i)([\\\"']?)(authorization|cookie|set-cookie|access[_-]?token|refresh[_-]?token|token|" +
            "password|passwd|secret|api[_-]?key|x-api-key|client[_-]?secret|id[_-]?token|" +
            "oauth[_-]?state|code|session[_-]?(?:id|token)?|query|title|slug|url|uri|referer|mediaId|data|body)\\1" +
            "\\s*([=:])\\s*(\\\"[^\\\"]*\\\"|'[^']*'|[^\\s,;}]+)",
    )
    private val sensitiveKeys = Regex(
        "(?i)^(authorization|cookie|set-cookie|access[_-]?token|refresh[_-]?token|token|" +
            "password|passwd|secret|api[_-]?key|x-api-key|client[_-]?secret|id[_-]?token|" +
            "oauth[_-]?state|code|session[_-]?(?:id|token)?|query|title|slug|url|uri|referer|mediaId|data|body)$",
    )

    fun redactText(value: String): String {
        var redacted = value
        redacted = urlPattern.replace(redacted) { match -> redactUrl(match.value) }
        redacted = oauthCallbackPattern.replace(redacted, "<redacted-oauth-callback>")
        redacted = bearerPattern.replace(redacted, "Bearer $REDACTED")
        redacted = basicPattern.replace(redacted, "Basic $REDACTED")
        redacted = jwtPattern.replace(redacted, REDACTED)
        redacted = emailPattern.replace(redacted, "<redacted-email>")
        redacted = sensitiveAssignment.replace(redacted) { match ->
            val keyQuote = match.groupValues[1]
            val value = match.groupValues[4]
            val valueQuote = value.firstOrNull()?.takeIf { it == '\'' || it == '\"' }?.toString().orEmpty()
            if (match.groupValues[2].equals("code", true) && diagnosticCode.matches(value.trim('\'', '"'))) {
                match.value
            } else {
                "$keyQuote${match.groupValues[2]}$keyQuote${match.groupValues[3]}$valueQuote$REDACTED$valueQuote"
            }
        }
        return redacted
    }

    fun redactAttributes(attributes: Map<String, Any?>): Map<String, String> = attributes
        .mapValues { (key, value) ->
            if (key.equals("code", true) && diagnosticCode.matches(value?.toString().orEmpty())) {
                value.toString()
            } else if (sensitiveKeys.matches(key)) REDACTED else redactText(value?.toString() ?: "null")
        }

    fun redact(event: DiagnosticEvent): DiagnosticEvent = event.copy(
        message = event.message?.let(::redactText),
        attributes = redactAttributes(event.attributes),
        exception = event.exception?.let { exception ->
            exception.copy(
                message = exception.message?.let(::redactText),
                stackTrace = redactText(exception.stackTrace),
            )
        },
    )

    fun redactUrl(raw: String): String = runCatching {
        val uri = URI(raw)
        val scheme = uri.scheme?.lowercase()
        if (scheme != "http" && scheme != "https" && scheme != "ws" && scheme != "wss") {
            return@runCatching "<redacted-url>"
        }
        val host = uri.host ?: return@runCatching "<redacted-url>"
        val port = if (uri.port >= 0) ":${uri.port}" else ""
        "$scheme://$host$port/<redacted>"
    }.getOrDefault("<redacted-url>")
}
