/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.ui.main.settings.behavior

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import androidx.preference.Preference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.input.keyboard.SpaceLongPressBehavior
import org.fcitx.fcitx5.android.input.voice.OfflineVoiceEngine
import org.fcitx.fcitx5.android.input.voice.VoiceModel
import org.fcitx.fcitx5.android.ui.common.PaddingPreferenceFragment
import timber.log.Timber
import java.io.InputStream

class OfflineVoiceSettingsFragment : PaddingPreferenceFragment() {
    private var installJob: Job? = null
    private lateinit var microphone: Preference
    private var importModel: VoiceModel? = null
    private val modelPreferences = mutableMapOf<VoiceModel, Preference>()

    private val requestMic = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        updateMicrophone()
        if (!granted && !shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)) {
            val context = requireContext()
            AlertDialog.Builder(context)
                .setMessage(R.string.offline_voice_mic_required)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.offline_voice_app_settings) { _, _ ->
                    val appUri = Uri.fromParts("package", context.packageName, null)
                    startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, appUri))
                }
                .show()
        }
    }
    private val openArchive = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val model = importModel
        importModel = null
        if (uri != null && model != null) {
            val resolver = requireContext().contentResolver
            install(model) { checkNotNull(resolver.openInputStream(uri)) }
        }
    }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        importModel = savedInstanceState?.getString("importModel")?.let(VoiceModel::valueOf)
        modelPreferences.clear()
        val context = preferenceManager.context
        preferenceScreen = preferenceManager.createPreferenceScreen(context)
        if (!OfflineVoiceEngine.isAvailable) return
        microphone = addPreference(R.string.offline_voice_microphone) {
            requestMic.launch(Manifest.permission.RECORD_AUDIO)
        }
        addPreference(R.string.offline_voice_use) {
            AppPrefs.getInstance().keyboard.spaceKeyLongPressBehavior.setValue(SpaceLongPressBehavior.OfflineVoice)
            Toast.makeText(requireContext(), R.string.offline_voice_enabled, Toast.LENGTH_SHORT).show()
        }
        val version = OfflineVoiceEngine.qnnVersion(context)
        if (version != null) addModel(VoiceModel.QNN, R.string.offline_voice_qnn_model)
        addModel(VoiceModel.CPU, R.string.offline_voice_cpu_model)
        updateMicrophone()
    }

    override fun onResume() {
        super.onResume()
        if (::microphone.isInitialized) updateMicrophone()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("importModel", importModel?.name)
    }

    private fun addPreference(title: Int, click: () -> Unit) = Preference(preferenceScreen.context).apply {
        setTitle(title)
        isIconSpaceReserved = false
        setOnPreferenceClickListener {
            click()
            true
        }
        preferenceScreen.addPreference(this)
    }

    private fun updateMicrophone() {
        val granted = requireContext().checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        microphone.isEnabled = !granted
        microphone.setSummary(if (granted) R.string.offline_voice_mic_granted else R.string.offline_voice_mic_required)
    }

    private fun addModel(model: VoiceModel, title: Int) {
        val context = requireContext().applicationContext
        val size = android.text.format.Formatter.formatFileSize(context, model.bytes)
        modelPreferences[model] = addPreference(title) {
            AlertDialog.Builder(requireContext())
                .setTitle(title)
                .setMessage(getString(R.string.offline_voice_model_source, size))
                .setNegativeButton(android.R.string.cancel, null)
                .setNeutralButton(R.string.offline_voice_import) { _, _ ->
                    importModel = model
                    openArchive.launch(arrayOf("*/*"))
                }
                .setPositiveButton(R.string.offline_voice_download) { _, _ -> install(model, model::openDownload) }
                .show()
        }.apply {
            if (model.isInstalled(context)) {
                isEnabled = false
                setSummary(R.string.offline_voice_model_installed)
            } else {
                summary = getString(R.string.offline_voice_model_size, size)
            }
        }
    }

    private fun install(model: VoiceModel, open: () -> InputStream) {
        if (installJob?.isActive == true) return
        val app = requireContext().applicationContext
        val title = modelPreferences.getValue(model).title
        val dialog = AlertDialog.Builder(requireContext())
            .setTitle(title)
            .setMessage(getString(R.string.offline_voice_model_progress, 0))
            .setNegativeButton(android.R.string.cancel) { _, _ -> installJob?.cancel() }
            .setCancelable(false)
            .show()
        installJob = viewLifecycleOwner.lifecycleScope.launch {
            try {
                model.install(app, open) { percent ->
                    activity?.runOnUiThread {
                        if (dialog.isShowing) dialog.setMessage(
                            if (percent == null) getString(R.string.offline_voice_model_extract)
                            else getString(R.string.offline_voice_model_progress, percent)
                        )
                    }
                }
                modelPreferences[model]?.apply {
                    isEnabled = false
                    setSummary(R.string.offline_voice_model_installed)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.w(e, "Voice model installation failed")
                Toast.makeText(app, R.string.offline_voice_model_error, Toast.LENGTH_LONG).show()
            } finally {
                dialog.dismiss()
            }
        }
    }
}
