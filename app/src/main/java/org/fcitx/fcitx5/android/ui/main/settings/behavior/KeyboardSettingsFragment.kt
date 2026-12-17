/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2023 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.ui.main.settings.behavior

import androidx.navigation.fragment.findNavController
import androidx.preference.Preference
import androidx.preference.PreferenceScreen
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.data.prefs.ManagedPreferenceFragment
import org.fcitx.fcitx5.android.input.voice.OfflineVoiceEngine
import org.fcitx.fcitx5.android.ui.main.settings.SettingsRoute
import org.fcitx.fcitx5.android.utils.navigateWithAnim

class KeyboardSettingsFragment : ManagedPreferenceFragment(AppPrefs.getInstance().keyboard) {
    override fun onPreferenceUiCreated(screen: PreferenceScreen) {
        if (!OfflineVoiceEngine.isAvailable) return
        screen.addPreference(Preference(screen.context).apply {
            setTitle(R.string.offline_voice)
            setSummary(R.string.offline_voice_settings_summary)
            isIconSpaceReserved = false
            setOnPreferenceClickListener {
                findNavController().navigateWithAnim(SettingsRoute.OfflineVoice)
                true
            }
        })
    }
}
