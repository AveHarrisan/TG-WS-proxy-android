package com.aveharrisan.tgwsproxy

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import com.aveharrisan.tgwsproxy.core.Log
import javax.net.ssl.HttpsURLConnection

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        ConnectionHistory.processStarted(this)
        LogFile.init(this)
        Settings.init(this)
        Experimental.init(this)
        Updater.loadPrefs(this)
        Updater.onAppStart(this)
        UpdateNotifications.createChannel(this)
        TileAdder.init(this)
        ProxyState.attachLog()
        // На Android системный верификатор имён — полноценный, подключаем его вторым рубежом.
        com.aveharrisan.tgwsproxy.core.Net.hostnameVerifier = { host, session ->
            HttpsURLConnection.getDefaultHostnameVerifier().verify(host, session)
        }
        com.aveharrisan.tgwsproxy.core.Net.watchPeer = { socket ->
            if (Build.VERSION.SDK_INT >= 29) runCatching { watchPeer(socket) }.getOrNull() else null
        }
        // В JDK интервалы keepalive задаются через jdk.net, на Android его нет — ставим напрямую через setsockopt.
        com.aveharrisan.tgwsproxy.core.Net.keepAliveTuner = { socket, idle, interval, count ->
            ParcelFileDescriptor.fromSocket(socket).use { pfd ->
                val fd = pfd.fileDescriptor
                Os.setsockoptInt(fd, OsConstants.IPPROTO_TCP, TCP_KEEPIDLE, idle)
                Os.setsockoptInt(fd, OsConstants.IPPROTO_TCP, TCP_KEEPINTVL, interval)
                Os.setsockoptInt(fd, OsConstants.IPPROTO_TCP, TCP_KEEPCNT, count)
            }
        }
        Log.minLevel = if (Settings.current.verbose) com.aveharrisan.tgwsproxy.core.Level.DEBUG else com.aveharrisan.tgwsproxy.core.Level.INFO
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, getString(R.string.channel_name), NotificationManager.IMPORTANCE_LOW).apply {
                    description = getString(R.string.channel_desc)
                    setShowBadge(false)
                }
            )
            // Тихий канал: без значка в строке состояния, уведомление свёрнуто внизу шторки.
            // Совсем без уведомления Android не даёт держать прокси в фоне.
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_SILENT, getString(R.string.channel_silent_name), NotificationManager.IMPORTANCE_MIN).apply {
                    description = getString(R.string.channel_silent_desc)
                    setShowBadge(false)
                }
            )
        }
    }

    companion object {
        const val CHANNEL_ID = "proxy"
        const val CHANNEL_SILENT = "proxy_silent"

        // Номера опций TCP из linux/tcp.h: в OsConstants их нет.
        private const val TCP_KEEPIDLE = 4
        private const val TCP_KEEPINTVL = 5
        private const val TCP_KEEPCNT = 6

        /** Приложение на экране: окно подтверждения установки можно показать сразу, а не уведомлением. */
        @Volatile var inForeground = false
    }
}

/** Linux сообщает о FIN даже при непрочитанных данных в сокете. */
private fun watchPeer(socket: java.net.Socket): com.aveharrisan.tgwsproxy.core.Net.PeerWatch {
    val pfd = ParcelFileDescriptor.fromSocket(socket)
    val readHangup = 0x2000 // POLLRDHUP из Linux UAPI
    val pollFd = android.system.StructPollfd().apply {
        fd = pfd.fileDescriptor
        events = readHangup.toShort()
    }
    val fds = arrayOf(pollFd)
    val mask = readHangup or OsConstants.POLLERR or OsConstants.POLLHUP or OsConstants.POLLNVAL
    return object : com.aveharrisan.tgwsproxy.core.Net.PeerWatch {
        override fun disconnected(): Boolean = try {
            Os.poll(fds, 0) > 0 && (pollFd.revents.toInt() and mask) != 0
        } catch (_: android.system.ErrnoException) {
            socket.isClosed
        }

        override fun close() { runCatching { pfd.close() } }
    }
}
