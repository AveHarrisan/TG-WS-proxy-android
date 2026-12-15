package com.aveharrisan.tgwsproxy

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.PowerManager
import androidx.core.content.ContextCompat
import com.aveharrisan.tgwsproxy.core.Diagnostics
import com.aveharrisan.tgwsproxy.core.IssueReport
import com.aveharrisan.tgwsproxy.core.Stats
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Отчёт для разбора проблемы: устройство, настройки без секрета, проверка связи и журнал. */
class BugReport(val head: String, val log: List<String>, val file: File, private val issueHead: String = head) {
    val fullText: String get() = file.readText()

    fun issueLink(): IssueReport.Link = IssueReport.issueUrl(Updater.REPO, issueTitle(), issueHead, log)

    companion object {
        private const val LOG_LINES = 3000

        /** Видимая подсказка в начале задачи: сюда человек пишет, что случилось. */
        const val PROBLEM_PLACEHOLDER = "✏️ Опишите проблему здесь: что делали, что ожидали и что пошло не так."

        /** Не пустой заголовок: сразу видно версию и телефон. */
        fun issueTitle() = "Проблема: ${BuildConfig.VERSION_NAME}, ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}"

        /** Падение из прошлой версии к текущей проблеме не относится — показываем только своё. */
        private fun currentCrash(): String? =
            LogFile.lastCrash()?.takeIf { it.lineSequence().firstOrNull()?.contains("версия ${BuildConfig.VERSION_NAME},") == true }

        /** Долго: проверка связи ждёт ответа до нескольких секунд. Звать не с главного потока. */
        fun collect(ctx: Context, withProbe: Boolean = true, onStep: (String) -> Unit = {}): BugReport {
            onStep("Проверяем связь…")
            val cfg = Settings.current.toConfigOrNull()
            val probe = if (cfg == null || !withProbe) emptyList() else runCatching { Diagnostics.run(cfg, timeoutMs = 5000) }.getOrDefault(emptyList())

            onStep("Собираем журнал…")
            val s = Settings.current
            val cfMode = when {
                !s.cfProxy -> "выключен"
                s.noSecure -> "80"
                s.cfAutoPort -> "443, при тайм-ауте 80"
                else -> "443"
            }
            val cm = ctx.getSystemService(ConnectivityManager::class.java)
            val caps = cm?.getNetworkCapabilities(cm.activeNetwork)
            val processStart = ConnectionHistory.formatTime(ConnectionHistory.processStartedAt)
            val serviceStart = ConnectionHistory.formatTime(ProxyState.startedAt.value)
            val history = ConnectionHistory.recent(ctx)
            val head = IssueReport.mask(buildString {
                appendLine("### Что случилось")
                appendLine(PROBLEM_PLACEHOLDER)
                appendLine()
                appendLine("### Устройство")
                appendLine("- Приложение: ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})${if (BuildConfig.DEBUG) ", отладочная сборка" else ""}")
                appendLine("- Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), ${Build.MANUFACTURER} ${Build.MODEL}")
                appendLine("- Сеть: ${ConnectionHistory.describe(caps)}")
                appendLine("- VPN для приложения: ${caps?.let { yesNo(it.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) } ?: "неизвестно"}")
                appendLine("- Уведомления: ${yesNo(notifOk(ctx))}, экономия батареи отключена: ${yesNo(batteryOk(ctx))}, кнопка в шторке: ${yesNo(TileAdder.added.value)}")
                appendLine()
                appendLine("### Прокси")
                appendLine("- Состояние: ${ProxyState.status.value}${ProxyState.error.value?.let { " — $it" } ?: ""}")
                appendLine("- Статистика: ${Stats.summary()}")
                appendLine("- Порт ${s.port}, DC→IP: ${s.dcIps.lines().filter { it.isNotBlank() }.joinToString(", ")}")
                appendLine("- CF-прокси: ${yesNo(s.cfProxy)}, свои домены: ${if (s.cfDomains.isBlank()) "нет" else "есть"}, Worker: ${if (s.cfWorkerDomains.isBlank()) "нет" else "есть"}, режим порта: $cfMode, HTTP/2 для медиа активен: ${yesNo(cfg?.h2Enabled == true)}")
                appendLine("- Пул ${s.poolSize}, замена через ${s.poolMaxAge} с, без TLS: ${yesNo(s.noSecure)}, доступ из сети: ${yesNo(s.allowLan)}, Fake TLS: ${yesNo(s.fakeTlsDomain.isNotBlank())}, автозапуск: ${yesNo(s.autostart)}")
                appendLine("- Автомаршрут для медиа: ${yesNo(s.autoMediaRoute && s.cfProxy && s.poolSize > 0)}")
                appendLine("- Автовосстановление соединения: ${yesNo(s.autoRecovery)}")
                appendLine("- Запуск процесса: $processStart")
                appendLine("- Последний запуск службы прокси: $serviceStart")
                val x = Experimental.current
                appendLine("- Эксперимент: пул засыпает: ${yesNo(x.poolSleep)}, тихое уведомление: ${yesNo(x.quietNotification)}, Wi-Fi с энергосбережением: ${yesNo(x.wifiPowerSave)}, держать простаивающие: ${yesNo(x.tcpKeepalive)}, не засыпать: ${yesNo(s.wakeLock)}")
                if (history.isNotEmpty()) {
                    appendLine()
                    appendLine("### Запуски и сеть")
                    history.forEach { appendLine("- $it") }
                }
                if (probe.isNotEmpty()) {
                    appendLine()
                    appendLine("### Проверка связи")
                    probe.forEach { appendLine("- ${if (it.ok) "✅" else "❌"} ${it.method} · ${it.target} — ${if (it.ok) "${it.ms} мс${it.detail.takeIf { detail -> detail.startsWith("порт ") }?.let { detail -> ", $detail" }.orEmpty()}" else it.detail}") }
                }
                currentCrash()?.let {
                    appendLine()
                    appendLine("### Последнее падение")
                    appendLine("```")
                    appendLine(it.lines().take(25).joinToString("\n"))
                    appendLine("```")
                }
            })
            val x = Experimental.current
            val issueHead = IssueReport.mask(buildString {
                appendLine("### Что случилось")
                appendLine(PROBLEM_PLACEHOLDER)
                appendLine()
                appendLine("### Устройство")
                appendLine("- Приложение: ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
                appendLine("- Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), ${Build.MANUFACTURER} ${Build.MODEL}, сеть: ${ConnectionHistory.describe(caps)}")
                appendLine("- Уведомления: ${yesNo(notifOk(ctx))}, без экономии батареи: ${yesNo(batteryOk(ctx))}, кнопка в шторке: ${yesNo(TileAdder.added.value)}")
                appendLine()
                appendLine("### Прокси")
                appendLine("- ${ProxyState.status.value}${ProxyState.error.value?.let { " — $it" } ?: ""}; ${Stats.summary()}")
                appendLine("- Порт ${s.port}, DC→IP: ${s.dcIps.lines().filter { it.isNotBlank() }.joinToString(", ")}; CF: $cfMode, HTTP/2: ${yesNo(cfg?.h2Enabled == true)}, пул ${s.poolSize}, автозапуск: ${yesNo(s.autostart)}, не засыпать: ${yesNo(s.wakeLock)}")
                if (x.any) appendLine("- Эксперимент: пул засыпает: ${yesNo(x.poolSleep)}, тихое уведомление: ${yesNo(x.quietNotification)}, Wi-Fi: ${yesNo(x.wifiPowerSave)}, держать простаивающие: ${yesNo(x.tcpKeepalive)}")
                if (probe.isNotEmpty()) {
                    appendLine()
                    appendLine("### Проверка связи")
                    IssueReport.probeSummary(probe).forEach { appendLine("- $it") }
                }
                currentCrash()?.let {
                    appendLine()
                    appendLine("### Падение")
                    appendLine("```")
                    appendLine(it.lines().take(8).joinToString("\n"))
                    appendLine("```")
                }
                appendLine()
                appendLine("_Полный отчёт с журналом — файлом: «Сообщить о проблеме» → «Отправить файлом»._")
            })
            val log = LogFile.tail(LOG_LINES).map(IssueReport::mask)

            val dir = File(ctx.cacheDir, "reports").apply { mkdirs() }
            dir.listFiles()?.forEach { it.delete() }
            val stamp = SimpleDateFormat("yyyy-MM-dd_HH-mm", Locale.US).format(Date())
            val file = File(dir, "tg-ws-proxy-report_$stamp.txt")
            file.writeText(head + "\n### Журнал\n" + log.joinToString("\n") + "\n")
            return BugReport(head, log, file, issueHead)
        }

        private fun yesNo(b: Boolean) = if (b) "да" else "нет"

        private fun notifOk(ctx: Context) = Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

        private fun batteryOk(ctx: Context) =
            (ctx.getSystemService(Context.POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(ctx.packageName)

    }
}
