package com.aveharrisan.tgwsproxy

import android.content.Context
import android.content.SharedPreferences
import com.aveharrisan.tgwsproxy.core.DcIpParser
import com.aveharrisan.tgwsproxy.core.Domains
import com.aveharrisan.tgwsproxy.core.ProxyConfig
import com.aveharrisan.tgwsproxy.core.Rnd
import com.aveharrisan.tgwsproxy.core.WsPool
import com.aveharrisan.tgwsproxy.core.toHex
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Настройки приложения в том виде, в каком их видит пользователь (текстом). */
data class AppSettings(
    val port: Int = 1443,
    val secret: String = "",
    val dcIps: String = "2:149.154.167.220\n4:149.154.167.220",
    val cfProxy: Boolean = true,
    val cfDomains: String = "",
    val cfWorkerDomains: String = "",
    /** Медиа через CF-прокси одним соединением HTTP/2. */
    val cfH2: Boolean = true,
    val poolSize: Int = 4,
    val autoMediaRoute: Boolean = true,
    val autoRecovery: Boolean = true,
    /** Через сколько секунд заменять готовые подключения пула свежими. */
    val poolMaxAge: Int = WsPool.DEFAULT_MAX_AGE_SEC,
    val noSecure: Boolean = true,
    val cfAutoPort: Boolean = false,
    val allowLan: Boolean = false,
    val fakeTlsDomain: String = "",
    val verbose: Boolean = false,
    val autostart: Boolean = false,
    val wakeLock: Boolean = true,
    /** Уведомление «Прокси работает» со значком в строке состояния. Выключено — тихое, свёрнутое. */
    val showNotification: Boolean = true,
) {
    fun toConfig(): ProxyConfig = ProxyConfig(
        host = if (allowLan) "0.0.0.0" else "127.0.0.1",
        port = port,
        secret = secret,
        dcRedirects = DcIpParser.parse(dcIps.lines()),
        poolSize = poolSize,
        autoMediaRoute = autoMediaRoute,
        autoRecovery = autoRecovery,
        poolMaxAgeSec = poolMaxAge,
        fallbackCfProxy = cfProxy,
        cfProxyUserDomains = Domains.coerceList(cfDomains),
        cfProxyWorkerDomains = Domains.coerceList(cfWorkerDomains),
        cfProxyH2Media = cfH2,
        disableSecure = noSecure,
        cfAutoPort = cfAutoPort,
        fakeTlsDomain = fakeTlsDomain.trim(),
    ).also { it.validate() }

    /** Ссылка для Telegram на этом же устройстве. */
    fun localLink(): String = toConfigOrNull()?.copy(host = "127.0.0.1")?.link() ?: ""

    fun toConfigOrNull(): ProxyConfig? = runCatching { toConfig() }.getOrNull()
}

object Settings {
    private lateinit var prefs: SharedPreferences
    private val _flow = MutableStateFlow(AppSettings())
    val flow: StateFlow<AppSettings> = _flow
    val current: AppSettings get() = _flow.value

    fun init(ctx: Context) {
        prefs = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)
        // Однократно включаем рабочий режим CF и для обновлений со старых версий.
        // После этого ручной выбор пользователя сохраняется между запусками.
        if (!prefs.getBoolean("plainCfDefaultApplied", false)) {
            prefs.edit().putBoolean("noSecure", true)
                .putBoolean("plainCfDefaultApplied", true).apply()
        }
        val d = AppSettings()
        if (!prefs.contains("autoMediaRoute")) {
            val migration = prefs.edit().putBoolean("autoMediaRoute", true)
            if (prefs.getInt("poolSize", d.poolSize) == 0) migration.putInt("poolSize", d.poolSize)
            migration.apply()
        }
        var secret = prefs.getString("secret", null)
        if (secret.isNullOrBlank()) {
            secret = Rnd.bytes(16).toHex()
            prefs.edit().putString("secret", secret).apply()
        }
        _flow.value = AppSettings(
            port = prefs.getInt("port", d.port),
            secret = secret,
            dcIps = prefs.getString("dcIps", d.dcIps)!!,
            cfProxy = prefs.getBoolean("cfProxy", d.cfProxy),
            cfH2 = prefs.getBoolean("cfH2", d.cfH2),
            cfDomains = prefs.getString("cfDomains", d.cfDomains)!!,
            cfWorkerDomains = prefs.getString("cfWorkerDomains", d.cfWorkerDomains)!!,
            poolSize = prefs.getInt("poolSize", d.poolSize),
            autoMediaRoute = prefs.getBoolean("autoMediaRoute", d.autoMediaRoute),
            autoRecovery = prefs.getBoolean("autoRecovery", d.autoRecovery),
            poolMaxAge = prefs.getInt("poolMaxAge", d.poolMaxAge),
            noSecure = prefs.getBoolean("noSecure", d.noSecure),
            cfAutoPort = prefs.getBoolean("cfAutoPort", d.cfAutoPort),
            allowLan = prefs.getBoolean("allowLan", d.allowLan),
            fakeTlsDomain = prefs.getString("fakeTlsDomain", d.fakeTlsDomain)!!,
            verbose = prefs.getBoolean("verbose", d.verbose),
            autostart = prefs.getBoolean("autostart", d.autostart),
            wakeLock = prefs.getBoolean("wakeLock", d.wakeLock),
            showNotification = prefs.getBoolean("showNotification", d.showNotification),
        )
    }

    fun save(s: AppSettings) {
        prefs.edit()
            .putInt("port", s.port)
            .putString("secret", s.secret)
            .putString("dcIps", s.dcIps)
            .putBoolean("cfProxy", s.cfProxy)
            .putBoolean("cfH2", s.cfH2)
            .putString("cfDomains", s.cfDomains)
            .putString("cfWorkerDomains", s.cfWorkerDomains)
            .putInt("poolSize", s.poolSize)
            .putBoolean("autoMediaRoute", s.autoMediaRoute)
            .putBoolean("autoRecovery", s.autoRecovery)
            .putInt("poolMaxAge", s.poolMaxAge)
            .putBoolean("noSecure", s.noSecure)
            .putBoolean("cfAutoPort", s.cfAutoPort)
            .putBoolean("allowLan", s.allowLan)
            .putString("fakeTlsDomain", s.fakeTlsDomain)
            .putBoolean("verbose", s.verbose)
            .putBoolean("autostart", s.autostart)
            .putBoolean("wakeLock", s.wakeLock)
            .putBoolean("showNotification", s.showNotification)
            .apply()
        _flow.value = s
    }

    fun newSecret(): String = Rnd.bytes(16).toHex()
}
