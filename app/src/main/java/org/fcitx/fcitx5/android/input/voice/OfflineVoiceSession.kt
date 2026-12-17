/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.input.voice

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.SystemClock
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.theme.Theme
import org.fcitx.fcitx5.android.input.FcitxInputMethodService
import org.fcitx.fcitx5.android.input.voice.OfflineVoiceEngine.CHUNK_MS
import org.fcitx.fcitx5.android.input.voice.OfflineVoiceEngine.SAMPLE_RATE
import org.fcitx.fcitx5.android.utils.AppUtil
import splitties.dimensions.dp
import timber.log.Timber

/**
 * Spacebar dictation: capture starts on press so the first words are kept while the
 * recognizer initializes, and the result is inserted when the key is released.
 */
internal class OfflineVoiceSession(
    private val service: FcitxInputMethodService,
    theme: Theme,
    private val onClosed: () -> Unit
) {
    private val audio = Channel<FloatArray>(Channel.UNLIMITED)
    private var captureJob: Job? = null
    private var recognitionJob: Job? = null
    @Volatile
    private var finishRequested = false
    @Volatile
    private var closed = false

    private val status = TextView(service).apply {
        setTextColor(theme.popupTextColor)
        setText(R.string.offline_voice_loading)
        gravity = Gravity.CENTER
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }
    private val preview = TextView(service).apply {
        setTextColor(theme.popupTextColor)
        textSize = 16f
        gravity = Gravity.CENTER
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
        visibility = View.GONE
    }

    // The space key stays attached so it can receive the release from the original touch.
    val view: View = LinearLayout(service).apply {
        id = View.generateViewId()
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(theme.popupBackgroundColor)
        setPadding(dp(12), dp(6), dp(12), dp(6))
        addView(status)
        addView(preview)
    }

    fun start() {
        val connection = service.currentInputConnection ?: return close()
        val app = service.applicationContext
        captureJob = service.lifecycleScope.launch(Dispatchers.IO) { capture() }
        recognitionJob = service.lifecycleScope.launch {
            var message: Int? = null
            try {
                val text = withContext(Dispatchers.IO) {
                    OfflineVoiceEngine.useRecognizer(app) { backend, recognizer ->
                        transcribe(backend, recognizer)
                    }
                }
                if (service.currentInputConnection === connection) {
                    if (text.isBlank()) message = R.string.offline_voice_empty
                    else service.commitText(text)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: OfflineVoiceEngine.MissingCpuModel) {
                message = R.string.offline_voice_install_cpu
            } catch (e: Exception) {
                Timber.w(e, "Offline voice failed")
                message = R.string.offline_voice_failed
            } catch (e: LinkageError) {
                Timber.w(e, "Offline voice runtime unavailable")
                message = R.string.offline_voice_failed
            }
            captureJob?.cancel()
            audio.close()
            close()
            message?.let { Toast.makeText(service, it, Toast.LENGTH_SHORT).show() }
            if (message == R.string.offline_voice_install_cpu) AppUtil.launchMainToOfflineVoice(service)
        }
    }

    fun finish() {
        finishRequested = true
        status.setText(R.string.offline_voice_finishing)
    }

    fun cancel() {
        finishRequested = true
        captureJob?.cancel()
        recognitionJob?.cancel()
        audio.close()
        close()
    }

    private fun close() {
        if (closed) return
        closed = true
        onClosed()
    }

    @SuppressLint("MissingPermission") // Checked by the IME before starting a session.
    private suspend fun capture() {
        val channel = AudioFormat.CHANNEL_IN_MONO
        val format = AudioFormat.ENCODING_PCM_16BIT
        val minBuffer = AudioRecord.getMinBufferSize(SAMPLE_RATE, channel, format)
        if (minBuffer <= 0) {
            audio.close()
            return
        }
        val recorder = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION, SAMPLE_RATE, channel, format,
            maxOf(minBuffer, SAMPLE_RATE * 2 * 2)
        )
        try {
            check(recorder.state == AudioRecord.STATE_INITIALIZED)
            recorder.startRecording()
            check(recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING)
            val samples = ShortArray(SAMPLE_RATE / 10)
            val start = SystemClock.elapsedRealtime()
            while (!finishRequested && SystemClock.elapsedRealtime() - start < MAX_DURATION_MS) {
                currentCoroutineContext().ensureActive()
                val count = recorder.read(samples, 0, samples.size)
                if (count < 0) break
                if (count == 0) continue
                audio.send(FloatArray(count) { samples[it] / 32768f })
            }
        } finally {
            runCatching { recorder.stop() }
            recorder.release()
            audio.close()
        }
    }

    private suspend fun transcribe(backend: VoiceModel, recognizer: OnlineRecognizer): String {
        val stream = recognizer.createStream()
        try {
            withContext(Dispatchers.Main) {
                if (!finishRequested) {
                    status.text = service.getString(R.string.offline_voice_listening, backend.label)
                }
            }
            var lastText = ""
            for (frame in audio) {
                stream.acceptWaveform(frame, SAMPLE_RATE)
                val text = decode(backend, recognizer, stream, onlyWhenReady = true) ?: continue
                if (text == lastText) continue
                lastText = text
                withContext(Dispatchers.Main) {
                    preview.text = text
                    preview.visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
                }
            }
            currentCoroutineContext().ensureActive()
            stream.acceptWaveform(FloatArray(SAMPLE_RATE * CHUNK_MS / 1000), SAMPLE_RATE)
            stream.inputFinished()
            return decode(backend, recognizer, stream).orEmpty()
        } finally {
            stream.release()
        }
    }

    private suspend fun decode(
        backend: VoiceModel,
        recognizer: OnlineRecognizer,
        stream: OnlineStream,
        onlyWhenReady: Boolean = false
    ): String? {
        try {
            if (onlyWhenReady && !recognizer.isReady(stream)) return null
            while (recognizer.isReady(stream)) {
                currentCoroutineContext().ensureActive()
                recognizer.decode(stream)
            }
            return normalize(recognizer.getResult(stream).text)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (backend == VoiceModel.QNN) OfflineVoiceEngine.rejectQnn(e)
            throw e
        }
    }

    companion object {
        private const val MAX_DURATION_MS = 120_000L
        private const val CJK =
            "[\u3400-\u4DBF\u4E00-\u9FFF\uF900-\uFAFF\u3000-\u303F\uFF01-\uFF60\uFE30-\uFE4F]"
        private val spaces = Regex("(?<=$CJK)\\s+(?=$CJK)|\\s+(?=[.,!?;:%)\\]}])")
        private fun normalize(text: String) = text.trim().replace(spaces, "")
    }
}
