package com.cellcon.app.ui.navigation

object NavRoutes {
    const val AUTH = "auth"
    const val TIMELINE = "timeline"
    const val DEVICES = "devices"
    const val SETTINGS = "settings"
    const val THREAD = "thread/{normalizedKey}"

    fun thread(normalizedKey: String): String = "thread/${java.net.URLEncoder.encode(normalizedKey, "UTF-8")}"
}
