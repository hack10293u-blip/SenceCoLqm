package vn.codex.skinlab

import android.os.ParcelFileDescriptor
import java.io.File

internal const val GAME_MAP_PATH = "$GAME_FILES/$LDPLAYER_MAP_RELATIVE"

/** Binder operations are restricted to this game's Resources directory. */
class MapFileService(private val gameRoot: File = File(GAME_FILES)) : IMapFile.Stub() {
    private val store = DiskResources(gameRoot)
    private fun resource(relative: String): File {
        require((relative.startsWith("Resources/") || relative.startsWith("Extra/")) && relative.split('/').none { it.isEmpty() || it == "." || it == ".." })
        val root = gameRoot.canonicalFile
        val target = File(root, relative).canonicalFile
        require(target.path.startsWith(root.path + "/Resources/") || target.path.startsWith(root.path + "/Extra/"))
        return target
    }
    @Synchronized override fun fixData(archive: ParcelFileDescriptor) {
        ParcelFileDescriptor.AutoCloseInputStream(archive).use {
            ResourceInstaller.install(store, it, true, workDirectory = File("/data/local/tmp"), rootFolder = "Extra", requiredVersion = "2022.V3")
        }
    }
    @Synchronized override fun installArchive(archive: ParcelFileDescriptor, replace: Boolean) {
        ParcelFileDescriptor.AutoCloseInputStream(archive).use {
            ResourceInstaller.install(store, it, replace, workDirectory = File("/data/local/tmp"))
        }
    }
    override fun canWrite(): Boolean = probe() == "Sẵn sàng"
    override fun probe(): String = if (runCatching { probeResourceWrite(store, LDPLAYER_MAP_RELATIVE) }.getOrDefault(false)) "Sẵn sàng" else "Chưa tạo/ghi được tệp trong Extra"
    override fun openOriginal(): ParcelFileDescriptor = readResource(LDPLAYER_MAP_RELATIVE)
    @Synchronized override fun replace(replacement: ParcelFileDescriptor) = writeResource(LDPLAYER_MAP_RELATIVE, replacement)
    @Synchronized override fun writeResource(relative: String, replacement: ParcelFileDescriptor) {
        val target = resource(relative)
        // Binder duplicates share file offsets. Skin transfers must start at byte zero.
        if (relative == SKIN_RELATIVE) {
            android.system.Os.lseek(replacement.fileDescriptor, 0, android.system.OsConstants.SEEK_SET)
        }
        ParcelFileDescriptor.AutoCloseInputStream(replacement).use { input ->
            check(target.parentFile!!.isDirectory || target.parentFile!!.mkdirs()) { "Không tạo được thư mục đích trong Resources." }
            target.outputStream().use { output -> input.copyTo(output); output.fd.sync() }
        }
    }
    override fun readResource(relative: String): ParcelFileDescriptor = ParcelFileDescriptor.open(resource(relative), ParcelFileDescriptor.MODE_READ_ONLY)
    override fun resourceExists(relative: String): Boolean = try {
        android.system.Os.stat(resource(relative).path)
        true
    } catch (failure: android.system.ErrnoException) {
        if (failure.errno == android.system.OsConstants.ENOENT || failure.errno == android.system.OsConstants.ENOTDIR) false else throw failure
    }
    @Synchronized override fun removeMap() {
        val target = resource(LDPLAYER_MAP_RELATIVE)
        check(!target.exists() || target.delete()) { "Không xóa được tệp map mod." }
        check(!target.exists()) { "Tệp map vẫn còn sau khi xóa." }
    }
    override fun mapExists(): Boolean = resource(LDPLAYER_MAP_RELATIVE).exists()
    override fun disableDebugging() {
        val process = ProcessBuilder("/system/bin/sh", "-c", DEBUG_SHUTDOWN_COMMAND).start()
        check(process.waitFor() == 0) { "Shizuku chưa gửi được yêu cầu tắt gỡ lỗi." }
    }
    @Synchronized override fun restoreSkin(original: ParcelFileDescriptor) = writeResource(SKIN_RELATIVE, original)
    override fun destroy() { kotlin.system.exitProcess(0) }
}
