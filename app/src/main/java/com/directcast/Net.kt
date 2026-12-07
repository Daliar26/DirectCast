package com.directcast

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import java.io.DataOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.NoRouteToHostException
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.text.SimpleDateFormat
import java.util.Collections
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Параметры протокола. Телефон и проектор должны быть одной версии приложения. */
object Proto {
    const val STREAM_PORT = 5000      // TCP: видео и звук
    const val DISCOVERY_PORT = 5001   // UDP: проектор слушает вопрос «где ты?»
    const val ANNOUNCE_PORT = 5002    // UDP: телефон слушает ответ/сигнал «я здесь»
    const val MAGIC = 0x44435354      // "DCST"
    const val VERSION = 3

    const val TYPE_CONFIG = 0         // SPS/PPS
    const val TYPE_KEY = 1            // ключевой кадр
    const val TYPE_DELTA = 2          // обычный кадр
    const val TYPE_PING = 3           // keep-alive
    const val TYPE_AUDIO = 4          // PCM 16 бит, стерео
    const val TYPE_STATS = 5          // диагностическая статистика передатчика

    const val ACK_OK = 1
    const val ACK_BAD_VERSION = 2

    const val AUDIO_RATE = 48000
    const val AUDIO_CHANNELS = 2

    const val QUERY = "DIRECTCAST?"
    const val REPLY = "DIRECTCAST!"
}

/** Журнал событий, который показывается на экране (на проекторе нет logcat). */
object AppLog {
    private val lines = java.util.ArrayDeque<String>()

    @Synchronized
    fun add(msg: String) {
        val time = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        lines.addLast("$time  $msg")
        while (lines.size > 80) lines.removeFirst()
    }

    @Synchronized
    fun text(last: Int = 20): String = lines.toList().takeLast(last).joinToString("\n")
}

data class LocalAddr(val ifName: String, val ip: String, val prefix: Int, val broadcast: String?)

data class FoundReceiver(val ip: String, val name: String, val port: Int)

object NetUtil {
    // Мобильный интернет, туннели и служебные интерфейсы — не локальная сеть
    private val skipPrefixes = listOf("rmnet", "ccmni", "dummy", "tun", "p2p", "v4-", "clat", "ifb", "sit", "ip6")

    fun localAddresses(): List<LocalAddr> {
        val out = ArrayList<LocalAddr>()
        val ifs = try { NetworkInterface.getNetworkInterfaces() } catch (_: Exception) { null } ?: return out
        for (nif in Collections.list(ifs)) {
            try {
                val name = nif.name ?: continue
                if (!nif.isUp || nif.isLoopback) continue
                if (skipPrefixes.any { name.startsWith(it) }) continue
                for (ia in nif.interfaceAddresses) {
                    val a = ia.address
                    if (a is Inet4Address && !a.isLoopbackAddress && !a.isLinkLocalAddress) {
                        val host = a.hostAddress ?: continue
                        out.add(LocalAddr(name, host, ia.networkPrefixLength.toInt(), ia.broadcast?.hostAddress))
                    }
                }
            } catch (_: Exception) {
            }
        }
        return out
    }

    fun describe(): String {
        val a = localAddresses()
        return if (a.isEmpty()) "нет подключения к Wi‑Fi / точке доступа"
        else a.joinToString("\n") { "• ${it.ip}/${it.prefix}  (${it.ifName})" }
    }

    fun ipToInt(ip: String): Int {
        val p = ip.split('.')
        return (p[0].toInt() shl 24) or (p[1].toInt() shl 16) or (p[2].toInt() shl 8) or p[3].toInt()
    }

    fun intToIp(v: Int): String = "${(v ushr 24) and 255}.${(v ushr 16) and 255}.${(v ushr 8) and 255}.${v and 255}"

    /** Адреса подсети для опроса: своя /24 (или вся подсеть, если она не шире /20), без собственного адреса. */
    fun hostsOf(a: LocalAddr): List<String> {
        val ip = ipToInt(a.ip)
        val prefix = if (a.prefix in 20..23) a.prefix else 24
        val mask = -1 shl (32 - prefix)
        val network = ip and mask
        val count = 1 shl (32 - prefix)
        val out = ArrayList<String>(count)
        for (i in 1 until count - 1) {
            val h = network + i
            if (h != ip) out.add(intToIp(h))
        }
        return out
    }

    @Suppress("DEPRECATION")
    fun gatewayOf(ctx: Context): String? = try {
        val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val g = wm.dhcpInfo?.gateway ?: 0
        if (g == 0) null else "${g and 255}.${(g shr 8) and 255}.${(g shr 16) and 255}.${(g shr 24) and 255}"
    } catch (_: Exception) {
        null
    }

    /**
     * Куда слать сигналы «где ты?» и «я здесь»: широковещательные адреса и шлюз.
     * Если телефон раздаёт точку доступа, шлюзом для проектора является сам телефон —
     * так сигнал доходит даже там, где широковещание фильтруется.
     */
    fun signalTargets(ctx: Context, a: LocalAddr): List<String> {
        val base = a.ip.substringBeforeLast('.')
        val set = LinkedHashSet<String>()
        set.add("255.255.255.255")
        a.broadcast?.let { set.add(it) }
        set.add("$base.255")
        gatewayOf(ctx)?.let { set.add(it) }
        set.add("$base.1")
        set.remove(a.ip)
        return set.toList()
    }

    /**
     * Приводит введённый адрес к виду 10.145.157.100: понимает запятую, пробел и «/» вместо точки,
     * а если введены только последние цифры («100» или «157.100») — достраивает начало из своей сети.
     */
    fun completeIp(raw: String): String {
        val s = raw.trim().replace(',', '.').replace(' ', '.').replace('/', '.')
            .replace(Regex("\\.+"), ".").trim('.')
        if (s.isEmpty()) return ""
        val parts = s.split('.')
        if (parts.size in 1..3 && parts.all { it.isNotEmpty() && it.length <= 3 && it.all { c -> c.isDigit() } }) {
            val own = localAddresses().firstOrNull() ?: return s
            val base = own.ip.split('.')
            return (base.take(4 - parts.size) + parts).joinToString(".")
        }
        return s
    }

    private val ipRegex = Regex("^(25[0-5]|2[0-4]\\d|1?\\d?\\d)(\\.(25[0-5]|2[0-4]\\d|1?\\d?\\d)){3}$")

    fun validIp(s: String): Boolean = ipRegex.matches(s)

    private fun sameSubnet(a: InetAddress, b: InetAddress, prefix: Int): Boolean {
        val x = a.address
        val y = b.address
        if (x.size != y.size || prefix <= 0) return false
        var bits = prefix
        var i = 0
        while (bits > 0 && i < x.size) {
            val mask = if (bits >= 8) 0xFF else (0xFF shl (8 - bits)) and 0xFF
            if ((x[i].toInt() and mask) != (y[i].toInt() and mask)) return false
            bits -= 8
            i++
        }
        return true
    }

    /**
     * Находит сеть Wi‑Fi/Ethernet, в которой лежит адрес [ip].
     *
     * Это важно: если у Wi‑Fi нет интернета, Android по умолчанию гонит трафик приложений
     * через мобильную сеть, и адреса вида 192.168.x.x становятся недостижимы. Привязка
     * сокета к «своей» сети решает проблему. Для точки доступа самого телефона отдельной
     * сети нет — там работает обычная маршрутизация (вернётся null).
     */
    @Suppress("DEPRECATION")
    fun networkFor(ctx: Context, ip: String): Network? {
        return try {
            if (!validIp(ip)) return null
            val target = InetAddress.getByName(ip)
            val cm = ctx.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            for (n in cm.allNetworks) {
                val caps = cm.getNetworkCapabilities(n)
                if (caps != null &&
                    (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ||
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN))
                ) continue
                val lp = cm.getLinkProperties(n) ?: continue
                for (la in lp.linkAddresses) {
                    val addr = la.address
                    if (addr is Inet4Address && sameSubnet(addr, target, la.prefixLength)) return n
                }
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    fun bind(ctx: Context, ip: String, s: Socket) {
        try { networkFor(ctx, ip)?.bindSocket(s) } catch (_: Exception) {}
    }

    fun bind(ctx: Context, ip: String, s: DatagramSocket) {
        try { networkFor(ctx, ip)?.bindSocket(s) } catch (_: Exception) {}
    }

    /** TCP-подключение к [host] через правильную сеть. [onCreated] позволяет заранее запомнить сокет, чтобы его можно было закрыть. */
    fun connect(ctx: Context, host: String, port: Int, timeoutMs: Int, onCreated: (Socket) -> Unit = {}): Socket {
        val s = Socket()
        onCreated(s)
        try {
            bind(ctx, host, s)
            s.connect(InetSocketAddress(host, port), timeoutMs)
            return s
        } catch (e: Exception) {
            try { s.close() } catch (_: Exception) {}
            throw e
        }
    }

    /**
     * Полная проверка связи: TCP-подключение и рукопожатие приложения.
     * Возвращает null, если всё хорошо, иначе понятный текст проблемы.
     */
    fun probe(ctx: Context, host: String): String? {
        return try {
            val s = connect(ctx, host, Proto.STREAM_PORT, 4000)
            try {
                s.soTimeout = 4000
                val out = DataOutputStream(s.getOutputStream())
                out.writeInt(Proto.MAGIC)
                out.writeInt(Proto.VERSION)
                out.writeInt(0)   // 0x0 — признак проверки связи, видео не начинается
                out.writeInt(0)
                out.flush()
                when (s.getInputStream().read()) {
                    Proto.ACK_OK -> null
                    Proto.ACK_BAD_VERSION ->
                        "на проекторе другая версия DirectCast — установите один и тот же APK на оба устройства"
                    else -> "порт открыт, но это не DirectCast (или приложение на проекторе старой версии)"
                }
            } finally {
                try { s.close() } catch (_: Exception) {}
            }
        } catch (e: Exception) {
            explain(e, host)
        }
    }

    /** Человеческое объяснение сетевой ошибки. */
    fun explain(e: Throwable, host: String): String {
        val msg = e.message ?: e.javaClass.simpleName
        return when {
            e is SecurityException ->
                "Android не разрешил захват экрана ($msg)"
            msg.contains("ECONNREFUSED") ->
                "проектор $host отклонил соединение: приложение не слушает порт ${Proto.STREAM_PORT}. " +
                    "На проекторе откройте DirectCast → «Приёмник» и оставьте этот экран открытым."
            msg.contains("ENETUNREACH") || msg.contains("EHOSTUNREACH") || e is NoRouteToHostException ->
                "нет маршрута до $host. Телефон и проектор должны быть в одной сети " +
                    "(проектор подключён к точке доступа телефона). Отключите VPN, если он включён."
            e is SocketTimeoutException || msg.contains("ETIMEDOUT") ->
                "нет ответа от $host. Проверьте IP, что оба устройства в одной сети, " +
                    "что на проекторе открыт «Приёмник» и что в роутере не включена изоляция клиентов."
            e is UnknownHostException ->
                "неверный адрес $host"
            else -> msg
        }
    }
}

/**
 * Поиск проектора в обе стороны:
 *  • слушает сигнал «я здесь», который проектор сам рассылает по сети (порт 5002);
 *  • сам спрашивает «где ты?» — широковещательно, шлюзу и каждому адресу подсети (порт 5001);
 *  • если по UDP тишина — проверяет TCP-порт проектора на каждом адресе подсети.
 * Работает, пока открыт экран «Передатчик», и показывает проектор, как только он появился.
 */
class DiscoverySession(
    private val ctx: Context,
    private val onFound: (FoundReceiver) -> Unit,
    private val onStatus: (String) -> Unit
) {
    @Volatile private var running = false
    @Volatile private var listener: DatagramSocket? = null
    private val found = HashSet<String>()

    fun start() {
        if (running) return
        running = true
        thread(name = "DC-listen", isDaemon = true) { listenLoop() }
        thread(name = "DC-probe", isDaemon = true) { probeLoop() }
    }

    fun stop() {
        running = false
        try { listener?.close() } catch (_: Exception) {}
    }

    private fun foundCount(): Int = synchronized(found) { found.size }

    private fun alreadyFound(ip: String): Boolean = synchronized(found) { ip in found }

    private fun report(f: FoundReceiver, how: String) {
        val isNew = synchronized(found) { found.add(f.ip) }
        if (isNew) {
            onStatus("Найден проектор ${f.name} (${f.ip}) — $how")
            onFound(f)
        }
    }

    private fun listenLoop() {
        try {
            val s = DatagramSocket(null)
            s.reuseAddress = true
            s.bind(InetSocketAddress(Proto.ANNOUNCE_PORT))
            s.broadcast = true
            listener = s
            if (!running) { s.close(); return }
            val buf = ByteArray(512)
            while (running) {
                val p = DatagramPacket(buf, buf.size)
                s.receive(p)
                val text = String(p.data, 0, p.length)
                if (!text.startsWith(Proto.REPLY)) continue
                val ip = p.address.hostAddress ?: continue
                val parts = text.split("|")
                val name = parts.getOrNull(1)?.ifBlank { null } ?: "Проектор"
                val port = parts.getOrNull(2)?.toIntOrNull() ?: Proto.STREAM_PORT
                report(FoundReceiver(ip, name, port), "по сигналу проектора")
            }
        } catch (e: Exception) {
            if (running) onStatus("Приём сигналов проектора недоступен (${e.message}); ищу опросом сети")
        }
    }

    private fun probeLoop() {
        var round = 0
        var lastTcp = 0L
        var toldNothing = false
        while (running) {
            val addrs = NetUtil.localAddresses()
            if (addrs.isEmpty()) {
                if (round % 5 == 0) onStatus("Нет подключения к Wi‑Fi / точке доступа телефона")
            } else {
                var sent = 0
                for (a in addrs) {
                    if (!running) return
                    sent += sendQueries(a, round % 3 == 0)
                }
                if (round == 0) {
                    onStatus("Ищу проектор в сетях: " + addrs.joinToString { "${it.ip}/${it.prefix}" } +
                        " (отправлено запросов: $sent)")
                }
                val now = System.currentTimeMillis()
                if (foundCount() == 0 && round >= 1 && now - lastTcp > 10_000) {
                    lastTcp = now
                    tcpScan(addrs)
                }
                if (round == 5 && foundCount() == 0 && !toldNothing) {
                    toldNothing = true
                    onStatus("Проектор не отвечает. Проверьте, что он в той же сети и на нём открыт «Приёмник», " +
                        "или введите его IP вручную.")
                }
            }
            round++
            var waited = 0
            while (running && waited < 2000) {
                try { Thread.sleep(100) } catch (_: InterruptedException) { return }
                waited += 100
            }
        }
    }

    /** Отправляет «где ты?» на широковещательные адреса и (при [full]) каждому адресу подсети. */
    private fun sendQueries(a: LocalAddr, full: Boolean): Int {
        val sock = try { DatagramSocket() } catch (_: Exception) { return 0 }
        var n = 0
        try {
            NetUtil.bind(ctx, a.ip, sock)
            sock.broadcast = true
            val query = Proto.QUERY.toByteArray()
            fun sendTo(ip: String) {
                try {
                    sock.send(DatagramPacket(query, query.size, InetAddress.getByName(ip), Proto.DISCOVERY_PORT))
                    n++
                } catch (_: Exception) {
                }
            }
            for (t in NetUtil.signalTargets(ctx, a)) sendTo(t)
            if (full) for (h in NetUtil.hostsOf(a)) sendTo(h)
        } catch (_: Exception) {
        } finally {
            try { sock.close() } catch (_: Exception) {}
        }
        return n
    }

    /** Запасной путь: ищет проектор по открытому TCP-порту на каждом адресе /24. */
    private fun tcpScan(addrs: List<LocalAddr>) {
        val pool = Executors.newFixedThreadPool(48)
        for (a in addrs) {
            for (h in NetUtil.hostsOf(a.copy(prefix = 24))) {
                pool.execute { if (running && !alreadyFound(h)) tcpProbe(h) }
            }
        }
        pool.shutdown()
        try { pool.awaitTermination(25, TimeUnit.SECONDS) } catch (_: InterruptedException) {}
        pool.shutdownNow()
    }

    private fun tcpProbe(ip: String) {
        var s: Socket? = null
        try {
            s = NetUtil.connect(ctx, ip, Proto.STREAM_PORT, 400)
            s.soTimeout = 1000
            val out = DataOutputStream(s.getOutputStream())
            out.writeInt(Proto.MAGIC)
            out.writeInt(Proto.VERSION)
            out.writeInt(0)
            out.writeInt(0)
            out.flush()
            when (s.getInputStream().read()) {
                Proto.ACK_OK -> report(FoundReceiver(ip, "Проектор", Proto.STREAM_PORT), "по открытому порту")
                Proto.ACK_BAD_VERSION -> onStatus("На $ip стоит DirectCast другой версии — обновите приложение на проекторе")
            }
        } catch (_: Exception) {
        } finally {
            try { s?.close() } catch (_: Exception) {}
        }
    }
}
