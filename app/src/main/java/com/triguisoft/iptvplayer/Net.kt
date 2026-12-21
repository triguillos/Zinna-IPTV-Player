package com.triguisoft.iptvplayer

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities as Caps

object Net {
    private fun caps(c: Context): Caps? {
        val cm = c.getSystemService(ConnectivityManager::class.java)
        return cm.activeNetwork?.let { cm.getNetworkCapabilities(it) }
    }
    fun online(c: Context) = caps(c)?.hasCapability(Caps.NET_CAPABILITY_INTERNET) == true
    fun wifi(c: Context) = caps(c)?.let {
        it.hasCapability(Caps.NET_CAPABILITY_INTERNET) &&
            (it.hasTransport(Caps.TRANSPORT_WIFI) || it.hasTransport(Caps.TRANSPORT_ETHERNET))
    } == true

    /** WiFi que Android marca como de uso medido: casi siempre, un móvil compartiendo datos. */
    fun metered(c: Context) = caps(c)?.hasCapability(Caps.NET_CAPABILITY_NOT_METERED) == false

    private fun prefs(c: Context) = c.getSharedPreferences("red", Context.MODE_PRIVATE)
    private fun handle(c: Context) = c.getSystemService(ConnectivityManager::class.java).activeNetwork?.networkHandle ?: 0L

    /** El permiso vale solo para la conexión actual: al cambiar de WiFi se vuelve a preguntar. */
    fun allowMetered(c: Context) = prefs(c).edit().putLong("permitida", handle(c)).apply()
    fun canDownload(c: Context) = wifi(c) && (!metered(c) || prefs(c).getLong("permitida", -1) == handle(c))
}
