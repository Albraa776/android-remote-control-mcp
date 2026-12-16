package com.danielealbano.androidremotecontrolmcp.utils

import android.net.InetAddresses
import android.os.Build
import java.net.InetAddress

/**
 * Android 9 (API 28) compatible numeric-IP helpers.
 *
 * `android.net.InetAddresses` was added in API 29. The fallbacks here parse only IP literals and never perform a
 * DNS lookup, which is important because these helpers are used on untrusted values (HTTP headers, intent extras).
 */
object IpAddressUtils {
    private val IPV4_LITERAL = Regex("""^\d{1,3}(\.\d{1,3}){3}$""")
    private val IPV6_LITERAL = Regex("""^[0-9a-fA-F:.]+(%[A-Za-z0-9_.-]+)?$""")

    fun isNumericAddress(value: String): Boolean = parseNumericAddress(value) != null

    fun parseNumericAddress(value: String): InetAddress? {
        if (value.isEmpty()) return null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return runCatching { InetAddresses.parseNumericAddress(value) }.getOrNull()
        }
        val host = value.substringBefore('%').removeSurrounding("[", "]")
        val numeric = IPV4_LITERAL.matches(host) || (host.contains(':') && IPV6_LITERAL.matches(host))
        if (!numeric) return null
        return runCatching { InetAddress.getByName(host) }.getOrNull()
    }
}
