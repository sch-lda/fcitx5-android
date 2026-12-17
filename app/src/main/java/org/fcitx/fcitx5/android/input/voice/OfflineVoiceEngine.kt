/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.input.voice

import android.content.Context
import android.os.Build
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import com.k2fsa.sherpa.onnx.QnnConfig
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.fcitx.fcitx5.android.BuildConfig
import org.fcitx.fcitx5.android.FcitxApplication
import timber.log.Timber
import java.io.File
import java.util.Locale

internal object OfflineVoiceEngine {
    const val SAMPLE_RATE = 16000
    const val CHUNK_MS = 960

    val isAvailable: Boolean
        get() = BuildConfig.OFFLINE_VOICE && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1 &&
            android.os.Process.is64Bit() && "arm64-v8a" in Build.SUPPORTED_ABIS &&
            !FcitxApplication.getInstance().isDirectBootMode

    private val socVersions = mapOf(
        "SM8350" to 68, "SM8450" to 69, "SM8475" to 69,
        "SM8550" to 73, "SM8650" to 75, "SM8750" to 79, "SM8850" to 81
    )
    private val socPattern = Regex("^SM[0-9]+")

    @Volatile
    var qnnFailed = false
        private set
    private var qnnLoaded = false
    private val engineLock = Mutex()
    private var cached: Pair<VoiceModel, OnlineRecognizer>? = null

    fun qnnVersion(context: Context): Int? {
        if (!isAvailable || Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null
        val soc = socPattern.find(Build.SOC_MODEL.orEmpty().trim().uppercase(Locale.ROOT))?.value
        val version = socVersions[soc] ?: return null
        val nativeDir = File(context.applicationInfo.nativeLibraryDir)
        return version.takeIf {
            listOf("QnnHtp", "QnnHtpPrepare", "QnnSystem", "QnnHtpV${it}Stub", "QnnHtpV${it}Skel")
                .all { name -> File(nativeDir, "lib$name.so").isFile }
        }
    }

    fun hasModel(context: Context): Boolean = VoiceModel.CPU.isInstalled(context) ||
        (!qnnFailed && qnnVersion(context) != null && VoiceModel.QNN.isInstalled(context))

    fun releaseIdleRecognizer() {
        if (!engineLock.tryLock()) return
        try {
            cached?.second?.release()
            cached = null
        } finally {
            engineLock.unlock()
        }
    }

    suspend fun <T> useRecognizer(context: Context, block: suspend (VoiceModel, OnlineRecognizer) -> T): T =
        engineLock.withLock {
            val version = qnnVersion(context)?.takeIf { !qnnFailed && VoiceModel.QNN.isInstalled(context) }
            val model = if (version != null) VoiceModel.QNN else VoiceModel.CPU
            if (cached?.first != model) {
                cached?.second?.release()
                cached = null
            }
            val (backend, recognizer) = cached ?: create(context, version).also { cached = it }
            block(backend, recognizer)
        }

    private fun create(context: Context, version: Int?): Pair<VoiceModel, OnlineRecognizer> {
        if (version != null) {
            try {
                loadQnn(context, version)
                return VoiceModel.QNN to createRecognizer(context, VoiceModel.QNN, version)
            } catch (e: Exception) {
                rejectQnn(e)
            } catch (e: LinkageError) {
                rejectQnn(e)
            }
            if (!VoiceModel.CPU.isInstalled(context)) throw MissingCpuModel()
        }
        check(VoiceModel.CPU.isInstalled(context))
        return VoiceModel.CPU to createRecognizer(context, VoiceModel.CPU)
    }

    private fun loadQnn(context: Context, version: Int) {
        if (qnnLoaded) return
        OnlineRecognizer.prependAdspLibraryPath(context.applicationInfo.nativeLibraryDir)
        System.loadLibrary("QnnHtpV${version}Stub")
        System.loadLibrary("QnnHtp")
        System.loadLibrary("QnnSystem")
        qnnLoaded = true
    }

    fun rejectQnn(error: Throwable) {
        qnnFailed = true
        Timber.w(error, "QNN voice failed; using CPU for the rest of this process")
    }

    // ASR configuration follows LyraIME (Carlson24/LyraIME, 87874092).
    private fun createRecognizer(context: Context, model: VoiceModel, version: Int? = null): OnlineRecognizer {
        val paths = model.files.map { File(model.directory(context), it).absolutePath }
        val binaries = version?.let {
            val cache = File(model.directory(context), "htp-v$it")
            check(cache.isDirectory || cache.mkdir())
            listOf("encoder", "decoder", "joiner").map { name -> File(cache, "$name.bin") }
        }.orEmpty()
        val qnn = QnnConfig(
            backendLib = "libQnnHtp.so",
            systemLib = "libQnnSystem.so",
            contextBinary = binaries.joinToString(",") { it.absolutePath }
        )
        val config = OnlineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80),
            modelConfig = OnlineModelConfig(
                transducer = OnlineTransducerModelConfig(paths[0], paths[1], paths[2], qnn),
                tokens = paths[3],
                numThreads = if (model == VoiceModel.QNN) 1 else 2,
                provider = model.label.lowercase(Locale.ROOT),
                modelType = if (model == VoiceModel.QNN) "zipformer" else "zipformer2"
            ),
            enableEndpoint = false
        )
        val hadContext = binaries.any { it.exists() }
        return try {
            OnlineRecognizer(config = config)
        } catch (e: Exception) {
            // Keep the verified model libraries so an interrupted context build can be retried.
            binaries.forEach { it.delete() }
            if (!hadContext) throw e
            try {
                OnlineRecognizer(config = config)
            } catch (retryError: Exception) {
                binaries.forEach { it.delete() }
                throw retryError
            }
        }
    }

    class MissingCpuModel : IllegalStateException()
}
