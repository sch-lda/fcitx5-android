/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package org.fcitx.fcitx5.android.core

import android.os.Build
import kotlinx.coroutines.delay
import org.fcitx.fcitx5.android.FcitxApplication
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import timber.log.Timber

/**
 * Keep a snapshot of the input methods the user enabled, and put back entries that were
 * dropped from fcitx's profile (e.g. when plugins are not visible right after a reboot).
 */
object ImeProfileGuard {

    // Input methods this build ships with; used once to seed the snapshot on upgrade.
    private val bootstrapIme = listOf("pinyin", "rime")

    private fun snapshot(): List<String> =
        AppPrefs.getInstance().internal.enabledImeSnapshot.getValue()
            .lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.distinct().toList()

    fun save(enabled: List<String>) {
        val internal = AppPrefs.getInstance().internal
        internal.enabledImeSnapshot.setValue(enabled.joinToString("\n"))
        internal.enabledImeSnapshotInitialized.setValue(true)
    }

    private suspend fun applyList(fcitx: FcitxAPI, target: List<String>, current: List<String>) {
        if (target.isEmpty()) return
        Timber.i("Restoring enabled IMEs: $target (current: $current)")
        fcitx.setEnabledIme(target.toTypedArray())
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            SubtypeManager.syncWith(fcitx.enabledIme())
        }
    }

    /**
     * Called once fcitx is ready. Restores IMEs recorded in the snapshot that are missing
     * from the current profile but still available.
     */
    suspend fun restore(fcitx: FcitxAPI) {
        // The lock screen instance runs with its own config and may not see plugin
        // packages; leave healing to the instance started after user unlock.
        if (FcitxApplication.getInstance().isDirectBootMode) return

        val internal = AppPrefs.getInstance().internal
        val enabled = fcitx.enabledIme().map { it.uniqueName }
        if (!internal.enabledImeSnapshotInitialized.getValue()) {
            // Seed from the current profile. Only when it has none of the bundled CJK
            // input methods (the "only English left" symptom) do we add them back once.
            val available = fcitx.availableIme().map { it.uniqueName }.toSet()
            val seed = if (enabled.none { it in bootstrapIme }) {
                (enabled + bootstrapIme.filter { it in available }).distinct()
            } else enabled
            save(seed)
            if (seed != enabled) applyList(fcitx, seed.filter { it in available }, enabled)
            return
        }
        val snapshot = snapshot()
        if (snapshot.isEmpty()) return

        repeat(6) { attempt ->
            val current = fcitx.enabledIme().map { it.uniqueName }
            val missing = snapshot.filter { it !in current }
            if (missing.isEmpty()) return
            val available = fcitx.availableIme().map { it.uniqueName }.toSet()
            if (missing.any { it !in available } && attempt < 5) {
                // Plugin packages can lag behind at boot; give PackageManager a moment.
                delay(1000)
                return@repeat
            }
            val target = snapshot.filter { it in available } +
                    current.filter { it !in snapshot && it in available }
            if (target.isEmpty() || target == current) {
                Timber.w("Enabled IMEs $current miss $missing, none of them can be restored")
                return
            }
            applyList(fcitx, target, current)
            return
        }
    }
}
