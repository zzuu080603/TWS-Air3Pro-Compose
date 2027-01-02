package com.asny374.twsair3pro.ui

internal data class FindDeadline(val mac: String, val target: Int, val expiresAt: Long) {
    fun remaining(device: String, now: Long): Long? =
        if (mac.isNotBlank() && mac.equals(device, ignoreCase = true)) (expiresAt - now).coerceAtLeast(0L) else null
}
