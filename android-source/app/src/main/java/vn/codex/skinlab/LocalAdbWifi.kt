package vn.codex.skinlab

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.util.Log
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import java.io.Closeable
import java.io.EOFException
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.ConnectException
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.NoRouteToHostException
import java.net.SocketException
import java.security.GeneralSecurityException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLException

internal class LocalAdbWifi(
    private val context: Context,
    private val status: (String) -> Unit,
) : Closeable {
    private val nsd = context.getSystemService(NsdManager::class.java)
    private val notifications = context.getSystemService(NotificationManager::class.java)
    private val work = Executors.newSingleThreadExecutor()
    private val manager by lazy { Connection(context.applicationContext) }
    private val pairing = AtomicBoolean(false)
    private var discovery: NsdManager.DiscoveryListener? = null
    private data class PairEndpoint(val service: String, val host: String, val port: Int)
    @Volatile private var pairingEndpoint: PairEndpoint? = null
    @Volatile private var connected = false
    @Volatile var ldPlayerMode = false
        private set
    @Volatile private var closed = false
    init {
        AdbPairReplyReceiver.handler = { code -> pair(code) }
    }

    fun discoverPairing() {
        if (closed || pairing.get()) return
        if (Build.VERSION.SDK_INT < 30) {
            status("Gỡ lỗi không dây cần Android 11 trở lên.")
            return
        }
        val notificationReady = showPairNotification(
            if (pairingEndpoint != null) "Đã thấy phiên ghép đôi. Bấm Nhập mã."
            else "Mở Ghép nối thiết bị bằng mã trong cài đặt Android, rồi bấm Nhập mã ở đây."
        )
        status(when {
            !notificationReady -> "Thông báo ADB WiFi đang bị chặn. Hãy bật thông báo hoặc nhập mã và cổng trong SenceLab."
            pairingEndpoint != null -> "Đã thấy phiên ghép đôi. Mở thông báo SenceLab để nhập mã."
            else -> "Đã gửi thông báo. Đang dò phiên ghép đôi trên thiết bị…"
        })
        if (discovery != null) return
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(type: String) = Unit
            override fun onDiscoveryStopped(type: String) = Unit
            override fun onStartDiscoveryFailed(type: String, code: Int) {
                discovery = null
                status("Không dò được dịch vụ ghép đôi. Hãy thử lại.")
            }
            override fun onStopDiscoveryFailed(type: String, code: Int) = Unit
            override fun onServiceLost(service: NsdServiceInfo) {
                if (pairingEndpoint?.service == service.serviceName) pairingEndpoint = null
            }
            @Suppress("DEPRECATION")
            override fun onServiceFound(service: NsdServiceInfo) {
                if (closed) return
                runCatching { nsd.resolveService(service, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(info: NsdServiceInfo, code: Int) = Unit
                    override fun onServiceResolved(info: NsdServiceInfo) {
                        val host = info.host ?: return
                        if (closed || !isLocal(host) || info.port !in 1..65535) return
                        pairingEndpoint = PairEndpoint(info.serviceName, host.hostAddress ?: return, info.port)
                        if (!pairing.get()) status("Đã tìm thấy phiên ghép đôi. Nhập mã từ thông báo hoặc trong SenceLab.")
                    }
                }) }
            }
        }
        discovery = listener
        runCatching { nsd.discoverServices("_adb-tls-pairing._tcp.", NsdManager.PROTOCOL_DNS_SD, listener) }
            .onFailure {
                discovery = null
                status("Không khởi động được dò ADB WiFi.")
            }
    }

    private fun isLocal(address: InetAddress?): Boolean =
        address != null && (address.isLoopbackAddress ||
            runCatching { NetworkInterface.getByInetAddress(address) != null }.getOrDefault(false))

    fun pair(code: String, manualPort: String = "", autoConnect: Boolean = false) {
        if (closed || pairing.get()) return
        if (Build.VERSION.SDK_INT < 30) {
            status("Gỡ lỗi không dây cần Android 11 trở lên.")
            return
        }
        val discovered = pairingEndpoint
        val port = manualPort.toIntOrNull()
        val problem = when {
            !code.matches(Regex("[0-9]{6}")) -> "Nhập mã ghép nối gồm 6 chữ số."
            manualPort.isNotEmpty() && (port == null || port !in 1..65535) -> "Nhập cổng hiện trong cửa sổ Ghép nối thiết bị bằng mã."
            port == null && discovered == null -> "Chưa dò được phiên ghép đôi. Giữ cửa sổ ghép nối mở và nhập mã cùng cổng trong SenceLab."
            else -> null
        }
        if (problem != null) {
            status(problem)
            showPairNotification(problem)
            return
        }
        val endpoint = when {
            port == null -> checkNotNull(discovered)
            discovered?.port == port -> discovered
            else -> PairEndpoint("", loopback, port)
        }
        if (!pairing.compareAndSet(false, true)) return
        showPairNotification("Đang ghép đôi ADB WiFi…", false)
        status("Đang ghép đôi ADB WiFi…")
        work.execute {
            val result = runCatching {
                val paired = try {
                    manager.pair(endpoint.host, endpoint.port, code)
                } catch (failure: IOException) {
                    if (endpoint.host == loopback || (failure !is ConnectException && failure !is NoRouteToHostException)) throw failure
                    manager.pair(loopback, endpoint.port, code)
                }
                if (!paired) throw IOException("Could not exchange peer info.")
            }
            if (result.isSuccess && pairingEndpoint == endpoint) pairingEndpoint = null
            val message = result.exceptionOrNull()?.let(::pairingFailure)
                ?: "Đã ghép đôi. Quay lại SenceLab rồi bấm Bắt đầu."
            if (!closed) {
                status(message)
                showPairNotification(message, result.isFailure)
            }
            pairing.set(false)
            if (result.isSuccess && autoConnect && !closed) connect()
        }
    }

    private fun pairingFailure(failure: Throwable): String {
        Log.w("SenceLabAdb", "Pairing failed (${failure.javaClass.simpleName})")
        return when {
            failure is SSLException || failure is GeneralSecurityException || failure is LinkageError || failure is AdbIdentityException ->
                "Không tạo được phiên bảo mật ADB WiFi (${failure.javaClass.simpleName})."
            failure is SocketException || failure is EOFException ->
                "Cổng ghép đôi đã đóng hoặc không phản hồi. Mở lại cửa sổ ghép nối trên Android và dùng mã, cổng mới."
            failure.message == "Could not exchange peer info." ->
                "Android từ chối xác thực. Kiểm tra mã thuộc đúng cửa sổ ghép nối đang mở."
            else -> "Không hoàn tất được ghép đôi (${failure.javaClass.simpleName}). Mở lại cửa sổ ghép nối và thử lại."
        }
    }

    fun connect() {
        if (closed || Build.VERSION.SDK_INT < 30) return
        val switchMode = ldPlayerMode
        ldPlayerMode = false
        work.execute {
            if (switchMode && manager.isConnected) { manager.disconnect(); connected = false }
            status("Đang kết nối ADB WiFi…")
            connected = runCatching {
                (manager.isConnected || manager.connect(loopback, connectionPort())) && manager.isConnected
            }.getOrDefault(false)
            val message = when {
                !connected -> "Chưa kết nối được. Bật Gỡ lỗi không dây và ghép đôi lại nếu cần."
                canWrite() -> "Shizuku đã kết nối và có quyền ghi tệp map."
                else -> "Shizuku đã kết nối, nhưng Android chưa cho ghi tệp map."
            }
            status(message)
            showPairNotification(if (connected) "$message Chạm để mở SenceLab." else message, !connected)
        }
    }

    fun connectLdPlayer() {
        if (closed) return
        val switchMode = !ldPlayerMode
        ldPlayerMode = true
        work.execute {
            if (switchMode && manager.isConnected) { manager.disconnect(); connected = false }
            status("Đang kết nối ADB LDPlayer…")
            connected = runCatching {
                (manager.isConnected || manager.connect(loopback, 5555)) && manager.isConnected
            }.getOrDefault(false)
            status(when {
                !connected -> "Chưa kết nối được LDPlayer. Bật ADB debugging: Open local connection trong cài đặt giả lập rồi thử lại."
                canWrite() -> "ADB LDPlayer đã kết nối và có quyền ghi tệp map."
                else -> "ADB LDPlayer đã kết nối, nhưng chưa có quyền ghi tệp map."
            })
        }
    }

    @Suppress("DEPRECATION")
    private fun connectionPort(): Int {
        val ready = CountDownLatch(1)
        val port = AtomicInteger()
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(type: String) = Unit
            override fun onDiscoveryStopped(type: String) = Unit
            override fun onStartDiscoveryFailed(type: String, code: Int) = ready.countDown()
            override fun onStopDiscoveryFailed(type: String, code: Int) = Unit
            override fun onServiceLost(info: NsdServiceInfo) = Unit
            override fun onServiceFound(info: NsdServiceInfo) {
                runCatching { nsd.resolveService(info, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(info: NsdServiceInfo, code: Int) = Unit
                    override fun onServiceResolved(info: NsdServiceInfo) {
                        if (isLocal(info.host)) {
                            port.set(info.port)
                            ready.countDown()
                        }
                    }
                }) }
            }
        }
        nsd.discoverServices("_adb-tls-connect._tcp.", NsdManager.PROTOCOL_DNS_SD, listener)
        try {
            check(ready.await(7, TimeUnit.SECONDS) && port.get() > 0) { "Không tìm thấy cổng ADB WiFi của máy này." }
            return port.get()
        } finally {
            runCatching { nsd.stopServiceDiscovery(listener) }
        }
    }

    fun notificationsAllowed(): Boolean = notifications.areNotificationsEnabled() &&
        (Build.VERSION.SDK_INT < 33 || context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) &&
        notifications.getNotificationChannel(channel)?.importance != NotificationManager.IMPORTANCE_NONE

    fun isConnected(): Boolean = connected && manager.isConnected

    private val wire: AdbWire by lazy { AdbWire { service ->
        check(isConnected()) { "Hãy kết nối lại ADB WiFi." }
        val stream = manager.openStream(service)
        object : AdbChannel {
            override val output = stream.openOutputStream()
            override val input = object : InputStream() {
                override fun read(): Int { val byte = ByteArray(1); return if (read(byte, 0, 1) < 0) -1 else byte[0].toInt() and 255 }
                override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                    if (length == 0) return 0
                    return try { stream.read(bytes, offset, length) } catch (failure: IOException) {
                        if (stream.isClosed && failure.message?.startsWith("Stream closed") == true) -1 else throw failure
                    }
                }
            }
            override fun close() { runCatching { stream.close() } }
        }
    } }

    fun resourceStore(basePath: String = GAME_FILES): ResourceStore {
        check(isConnected()) { "Hãy kết nối ADB trước." }
        fun full(relative: String): String {
            require(relative.split('/').none { it == ".." || it == "." } && !relative.startsWith('/') && relative.none { it.isISOControl() })
            return "$basePath/$relative"
        }
        fun quoted(relative: String) = "'" + full(relative).replace("'", "'\\''") + "'"
        fun checked(script: String): String {
            val result = wire.command(script)
            check(result.exitCode == 0) { "ADB chưa thực hiện được thao tác tài nguyên: "+result.output.take(300) }
            return result.output
        }
        return object : ResourceStore {
            override fun list(path: String): List<Pair<String, Boolean>> = checked("ls -1p "+quoted(path)).lineSequence().filter { it.isNotEmpty() }.map { it.trimEnd('/') to it.endsWith('/') }.toList()
            override fun exists(path: String) = wire.command("[ -e "+quoted(path)+" ]").exitCode == 0
            override fun mkdir(path: String) { checked("mkdir -p "+quoted(path)) }
            override fun read(path: String): InputStream = wire.receive(full(path))
            override fun write(path: String, input: InputStream) {
                mkdir(path.substringBeforeLast('/', ""))
                wire.send(full(path), input)
            }
            override fun rename(from: String, to: String) { checked("[ ! -e "+quoted(to)+" ] && mv "+quoted(from)+" "+quoted(to)) }
            override fun delete(path: String) { require(path.isNotEmpty()); checked("rm -rf "+quoted(path)) }
        }
    }

    fun disableDebugging() {
        val result = wire.command(DEBUG_SHUTDOWN_COMMAND)
        check(result.exitCode == 0) { "ADB chưa gửi được yêu cầu tắt gỡ lỗi." }
    }

    fun disconnect() {
        connected = false
        pairingEndpoint = null
        work.execute { runCatching { manager.disconnect() } }
    }

    /**
     * Resource archives can contain thousands of files.  Sending each extracted file over
     * wireless ADB is slow enough for the connection to time out (and leaves a partial
     * Resources directory behind).  Transfer one archive, then let the device's shell
     * validate and unpack it locally, just as the Shizuku service does.
     */
    @Synchronized fun fixData(file: File, onProgress: (Long, Long, Int) -> Unit = { _, _, _ -> }) =
        fixFolder(file, "Extra", "2022.V3", onProgress)

    @Synchronized fun fixResources(file: File, onProgress: (Long, Long, Int) -> Unit = { _, _, _ -> }) =
        fixFolder(file, "Resources", "1.64.1", onProgress)

    private fun fixFolder(file: File, rootFolder: String, requiredVersion: String, onProgress: (Long, Long, Int) -> Unit) {
        check(isConnected()) { "Hãy kết nối lại ADB WiFi." }
        val token = UUID.randomUUID().toString().replace("-", "")
        val archive = "$GAME_FILES/.sencelab-resources-$token.zip"
        fun quote(value: String) = "'" + value.replace("'", "'\\''") + "'"
        val qArchive = quote(archive)
        val qParent = quote(GAME_FILES)
        val hasPrefix = java.util.zip.ZipFile(file).use { zip ->
            zip.entries().asSequence().any { entry ->
                val name = entry.name.replace('\\', '/').trimStart('/')
                name.startsWith("$rootFolder/", ignoreCase = true)
            }
        }
        val extractTarget = if (hasPrefix) GAME_FILES else "$GAME_FILES/$rootFolder"
        val qExtractTarget = quote(extractTarget)
        try {
            // 1. Đổi tên thư mục cũ thành <rootFolder>1 (hoặc 2...) trước khi đẩy & giải nén
            val renameScript = """
                set -e
                parent=$qParent
                mkdir -p "${'$'}parent"
                if [ -e "${'$'}parent/$rootFolder" ]; then
                    backup_index=1
                    while [ -e "${'$'}parent/$rootFolder${'$'}backup_index" ]; do backup_index=${'$'}((backup_index + 1)); done
                    mv "${'$'}parent/$rootFolder" "${'$'}parent/$rootFolder${'$'}backup_index"
                fi
            """.trimIndent()
            val renameResult = wire.command(renameScript)
            check(renameResult.exitCode == 0) { "ADB chưa đổi tên được thư mục $rootFolder: ${renameResult.output.take(300)}" }

            // 2. Đẩy file zip lên thiết bị
            val total = file.length().coerceAtLeast(1L)
            var sent = 0L
            var lastUpdate = 0L
            onProgress(0L, total, 0)
            file.inputStream().use { raw ->
                val tracked = object : FilterInputStream(raw) {
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        val n = super.read(b, off, len)
                        if (n > 0) {
                            sent += n
                            val now = android.os.SystemClock.elapsedRealtime()
                            if (now - lastUpdate >= 150) {
                                lastUpdate = now
                                onProgress(sent, total, ((sent * 100) / total).toInt().coerceIn(0, 99))
                            }
                        }
                        return n
                    }
                }
                wire.send(archive, tracked)
            }
            onProgress(total, total, 100)

            // 3. Giải nén trực tiếp file zip vào thư mục đích và xóa file zip
            val extractScript = """
                set -e
                archive=$qArchive
                parent=$qParent
                target=$qExtractTarget
                cleanup() { rm -f "${'$'}archive"; }
                trap cleanup EXIT
                mkdir -p "${'$'}target"
                unzip -o "${'$'}archive" -d "${'$'}target" >/dev/null
                [ -d "${'$'}parent/$rootFolder/$requiredVersion" ]
            """.trimIndent()
            val result = wire.command(extractScript)
            check(result.exitCode == 0) { "ADB chưa giải nén xong $rootFolder: ${result.output.take(300)}" }
        } finally {
            runCatching { wire.command("rm -f $qArchive") }
        }
    }
    @Synchronized fun canWrite(): Boolean = isConnected() && runCatching { probeResourceWrite(resourceStore(), LDPLAYER_MAP_RELATIVE) }.getOrDefault(false)
    fun mapExists(): Boolean = resourceStore().exists(LDPLAYER_MAP_RELATIVE)
    fun removeMap() { val store = resourceStore(); if (store.exists(LDPLAYER_MAP_RELATIVE)) store.delete(LDPLAYER_MAP_RELATIVE); check(!store.exists(LDPLAYER_MAP_RELATIVE)) }

    fun readMap(): InputStream = resourceStore().read(LDPLAYER_MAP_RELATIVE)

    @Synchronized fun writeMap(file: File) {
        check(isConnected()) { "Hãy kết nối ADB WiFi." }
        file.inputStream().use { resourceStore().write(LDPLAYER_MAP_RELATIVE, it) }
    }

    private fun showPairNotification(message: String, replyEnabled: Boolean = true): Boolean {
        if (closed || (Build.VERSION.SDK_INT >= 33 &&
                context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) ||
            !notifications.areNotificationsEnabled()) return false
        notifications.createNotificationChannel(NotificationChannel(channel, "Ghép đôi ADB WiFi", NotificationManager.IMPORTANCE_HIGH))
        if (notifications.getNotificationChannel(channel)?.importance == NotificationManager.IMPORTANCE_NONE) return false
        val reply = PendingIntent.getBroadcast(context, notificationId, Intent(context, AdbPairReplyReceiver::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)
        val action = Notification.Action.Builder(null, "Nhập mã", reply)
            .addRemoteInput(RemoteInput.Builder(AdbPairReplyReceiver.replyKey).setLabel("Mã ghép nối 6 chữ số").build())
            .setAllowGeneratedReplies(false).build()
        val notification = Notification.Builder(context, channel)
            .setSmallIcon(android.R.drawable.ic_dialog_info).setContentTitle("SenceLab · ADB WiFi")
            .setContentText(message).setStyle(Notification.BigTextStyle().bigText(message)).setOnlyAlertOnce(true)
        notification.setContentIntent(PendingIntent.getActivity(context, 223,
            Intent(context, SenceActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)).setAutoCancel(true)
        if (replyEnabled) notification.addAction(action)
        return runCatching { notifications.notify(notificationId, notification.build()) }.isSuccess
    }

    override fun close() {
        closed = true
        discovery?.let { runCatching { nsd.stopServiceDiscovery(it) } }
        discovery = null
        AdbPairReplyReceiver.handler = null
        notifications.cancel(notificationId)
        work.execute { if (connected) runCatching { manager.disconnect() } }
        work.shutdown()
    }

    private class AdbIdentityException(cause: Exception) : Exception(cause)

    private class Connection(context: Context) : AbsAdbConnectionManager() {
        private val entry by lazy {
            try {
                LocalAdbIdentity.load(context)
            } catch (failure: Exception) {
                throw AdbIdentityException(failure)
            }
        }
        init { setApi(Build.VERSION.SDK_INT); setHostAddress(loopback); setTimeout(8, TimeUnit.SECONDS) }
        override fun getPrivateKey() = entry.privateKey
        override fun getCertificate() = entry.certificate
        override fun getDeviceName() = "SenceLab"
    }

    companion object {
        private const val loopback = "127.0.0.1"
        private const val channel = "sencelab-adb-pairing"
        private const val notificationId = 154
    }
}

class AdbPairReplyReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val code = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(replyKey)?.toString()?.trim() ?: ""
        handler?.invoke(code)
    }

    companion object {
        internal const val replyKey = "pairing_code"
        internal var handler: ((String) -> Unit)? = null
    }
}
