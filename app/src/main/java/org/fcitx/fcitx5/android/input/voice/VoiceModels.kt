/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.input.voice

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.DigestInputStream
import java.security.MessageDigest

internal enum class VoiceModel(
    val label: String,
    val archive: String,
    val bytes: Long,
    val sha256: String,
    val files: List<String>
) {
    CPU(
        "CPU",
        "sherpa-onnx-x-asr-960ms-streaming-zipformer-transducer-zh-en-punct-2026-06-05",
        584119349,
        "96bd82b638a64068ea80913779cad0a196f60bf9d16aa94770ec894ad7d61753",
        listOf("encoder.onnx", "decoder.onnx", "joiner.onnx", "tokens.txt")
    ),
    QNN(
        "QNN",
        "sherpa-onnx-qnn-x-asr-streaming-zipformer-transducer-zh-en-punct-2026-06-05-chunk-size-960ms-android-aarch64",
        583176608,
        "92c1d391e652e446f868b22072600c997e3e8c8403cfd8fe64a2419d42fe9b56",
        listOf("libencoder.so", "libdecoder.so", "libjoiner.so", "tokens.txt")
    );

    fun directory(context: Context) = File(context.noBackupFilesDir, "offline-voice/$archive")

    fun isInstalled(context: Context): Boolean = files.all { name ->
        File(directory(context), name).let { it.isFile && it.length() > 0 }
    }

    fun openDownload(): InputStream {
        val tag = if (this == QNN) "asr-models-qnn" else "asr-models"
        val connection = URL("https://github.com/k2-fsa/sherpa-onnx/releases/download/$tag/$archive.tar.bz2")
            .openConnection() as HttpURLConnection
        connection.connectTimeout = 15000
        connection.readTimeout = 15000
        return try {
            object : FilterInputStream(connection.inputStream) {
                override fun close() {
                    try {
                        super.close()
                    } finally {
                        connection.disconnect()
                    }
                }
            }
        } catch (e: Exception) {
            connection.disconnect()
            throw e
        }
    }

    suspend fun install(context: Context, open: () -> InputStream, progress: (Int?) -> Unit) =
        withContext(Dispatchers.IO) {
            installLock.withLock {
                if (isInstalled(context)) return@withLock
                val destination = directory(context)
                val root = checkNotNull(destination.parentFile)
                check(root.isDirectory || root.mkdirs())
                root.listFiles { file -> file.name.startsWith("model-") && file.name.endsWith(".tar.bz2") }
                    ?.forEach { it.delete() }
                VoiceModel.entries.forEach { File(root, "${it.archive}.installing").deleteRecursively() }
                val stagedModel = File(root, "$archive.installing")
                val stagedArchive = File.createTempFile("model-", ".tar.bz2", root)
                try {
                    check(root.usableSpace >= bytes * 2 + 64L * 1024 * 1024) { "Insufficient space" }
                    val digest = MessageDigest.getInstance("SHA-256")
                    DigestInputStream(open().buffered(), digest).use { input ->
                        stagedArchive.outputStream().buffered().use { output ->
                            val buffer = ByteArray(128 * 1024)
                            var copied = 0L
                            var lastPercent = -1
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val count = input.read(buffer)
                                if (count < 0) break
                                copied += count
                                check(copied <= bytes) { "Unexpected model size" }
                                output.write(buffer, 0, count)
                                val percent = (100 * copied / bytes).toInt()
                                if (percent != lastPercent) {
                                    lastPercent = percent
                                    progress(percent)
                                }
                            }
                            check(copied == bytes) { "Incomplete or incompatible model" }
                        }
                    }
                    val hash = digest.digest().joinToString("") { "%02x".format(it) }
                    check(hash == sha256) { "Model SHA-256 mismatch" }
                    progress(null)
                    check(stagedModel.mkdir())
                    unpack(stagedArchive, stagedModel)
                    currentCoroutineContext().ensureActive()
                    check(destination.deleteRecursively() && stagedModel.renameTo(destination))
                } finally {
                    stagedArchive.delete()
                    stagedModel.deleteRecursively()
                }
            }
        }

    private suspend fun unpack(source: File, target: File) {
        val remaining = files.toMutableSet()
        val buffer = ByteArray(128 * 1024)
        TarArchiveInputStream(BZip2CompressorInputStream(source.inputStream().buffered())).use { tar ->
            while (remaining.isNotEmpty()) {
                currentCoroutineContext().ensureActive()
                val entry = checkNotNull(tar.nextEntry) { "Missing model files: $remaining" }
                val name = entry.name.substringAfterLast('/')
                if (!entry.isFile || entry.isLink || entry.isSymbolicLink || !remaining.remove(name)) continue
                val file = File(target, name)
                file.outputStream().buffered().use { output ->
                    if (name.endsWith(".so")) check(file.setReadOnly())
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val count = tar.read(buffer)
                        if (count < 0) break
                        output.write(buffer, 0, count)
                    }
                }
                check(file.length() == entry.size && entry.size > 0)
            }
        }
    }

    companion object {
        private val installLock = Mutex()
    }
}
