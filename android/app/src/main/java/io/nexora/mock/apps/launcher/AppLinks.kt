package io.nexora.mock.apps.launcher

/**
 * Only explicit, user-initiated http(s) launches are permitted. This helper performs no network
 * access itself; it only validates that a stored URL is safe to hand to an external browser.
 */
internal fun safeWebUrl(value: String): Boolean = runCatching {
    if (value.length > 2048 || value.any { it.code < 32 }) return@runCatching false
    // java.net.URI accepts a stray trailing colon; require an authority with a strict host:port.
    val uri = java.net.URI(value)
    if (uri.scheme !in listOf("http", "https")) return@runCatching false
    if (uri.userInfo != null) return@runCatching false
    val host = uri.host
    if (host.isNullOrBlank()) return@runCatching false
    // Reject hostnames with whitespace or backslashes that could be reinterpreted by a browser.
    if (host.any { it.isWhitespace() || it == '\\' }) return@runCatching false
    val port = uri.port
    if (port != -1 && port !in 1..65535) return@runCatching false
    // A trailing colon with no digits parses as port -1; catch it explicitly.
    val authority = uri.rawAuthority ?: return@runCatching false
    if (authority.endsWith(":")) return@runCatching false
    if (authority.any { it.isWhitespace() || it == '\\' }) return@runCatching false
    true
}.getOrDefault(false)
