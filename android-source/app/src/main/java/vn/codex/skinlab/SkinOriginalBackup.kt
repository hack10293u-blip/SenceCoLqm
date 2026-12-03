package vn.codex.skinlab

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/** The clean baseline survives cache cleanup, repeated applications and restoration. */
internal class SkinOriginalBackup(private val directory: File) {
    private fun key(relative: String): String = relative.substringAfterLast('/')
    private fun originalFile(relative: String) = File(directory, "${key(relative)}.bytes")
    private fun checksumFile(relative: String) = File(directory, "${key(relative)}.sha256")

    private fun hash(file: File): String = file.inputStream().use { input ->
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(65536)
        while (true) { val size = input.read(buffer); if (size < 0) break; digest.update(buffer, 0, size) }
        digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun validOne(relative: String): Boolean = runCatching {
        val orig = originalFile(relative)
        val sum = checksumFile(relative)
        orig.isFile && orig.length() > 0 && sum.isFile && hash(orig) == sum.readText().trim()
    }.getOrDefault(false)

    fun valid(relatives: List<String> = SKIN_FILES): Boolean = relatives.all(::validOne)

    fun requireOriginals(relatives: List<String> = SKIN_FILES): Map<String, File> {
        check(valid(relatives)) { "Chưa có đủ bản sao 3 tệp skin gốc hợp lệ. Hãy khôi phục tài nguyên gốc bằng Fix Resources trước khi áp dụng lại skin." }
        return relatives.associateWith(::originalFile)
    }

    fun beforeApply(currents: Map<String, File>, skinAlreadyActive: Boolean): Map<String, File> {
        val relatives = currents.keys.toList()
        if (skinAlreadyActive) return requireOriginals(relatives)
        check(directory.isDirectory || directory.mkdirs()) { "Không tạo được nơi lưu skin gốc." }
        for ((relative, current) in currents) {
            require(current.isFile && current.length() > 0) { "Không đọc được tệp skin gốc ($relative). Chưa áp dụng skin." }
            val orig = originalFile(relative)
            val sum = checksumFile(relative)
            if (validOne(relative) && hash(current) == hash(orig)) continue
            val staged = File.createTempFile("original-", ".tmp", directory)
            val metadata = File.createTempFile("checksum-", ".tmp", directory)
            try {
                current.inputStream().use { input -> staged.outputStream().use { output -> input.copyTo(output); output.fd.sync() } }
                val expected = hash(current)
                check(hash(staged) == expected) { "Bản sao skin gốc không khớp ($relative). Chưa áp dụng skin." }
                metadata.outputStream().use { output -> output.write(expected.toByteArray()); output.fd.sync() }
                Files.move(staged.toPath(), orig.toPath(), StandardCopyOption.REPLACE_EXISTING)
                Files.move(metadata.toPath(), sum.toPath(), StandardCopyOption.REPLACE_EXISTING)
            } finally {
                staged.delete()
                metadata.delete()
            }
        }
        return requireOriginals(relatives)
    }
}
