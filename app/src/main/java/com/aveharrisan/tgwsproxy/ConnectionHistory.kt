package com.aveharrisan.tgwsproxy

import android.content.Context
import android.net.NetworkCapabilities
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Отдельная история событий, которые важно сохранить при переполнении подробного журнала. */
internal object ConnectionHistory {
    private const val LIMIT = 32
    private const val EVENTS = "events"

    @Volatile
    var processStartedAt = 0L
        private set

    fun processStarted(ctx: Context) {
        processStartedAt = System.currentTimeMillis()
        record(ctx, "Запуск процесса", processStartedAt)
    }

    @Synchronized
    fun record(ctx: Context, event: String, at: Long = System.currentTimeMillis()) {
        val history = (recent(ctx) + "${formatTime(at)} — $event").takeLast(LIMIT)
        prefs(ctx).edit().putString(EVENTS, history.joinToString("\n")).apply()
    }

    fun recent(ctx: Context): List<String> =
        prefs(ctx).getString(EVENTS, null)?.lines().orEmpty()

    fun formatTime(at: Long): String =
        if (at == 0L) "—" else SimpleDateFormat("dd.MM.yyyy HH:mm:ss Z", Locale.US).format(Date(at))

    fun describe(caps: NetworkCapabilities?): String {
        if (caps == null) return "нет подключения или неизвестно"
        val transports = buildList {
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) add("Wi-Fi")
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) add("мобильная")
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) add("VPN")
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) add("Ethernet")
        }
        return transports.ifEmpty { listOf("другая") }.joinToString(" + ")
    }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("connection_history", Context.MODE_PRIVATE)
}
