/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android

import org.fcitx.fcitx5.android.core.data.DataDescriptor
import org.junit.Assert.assertEquals
import org.junit.Test

class DataDescriptorTest {
    @Test
    fun repairsWindowsDescriptorAfterAnInterruptedUpgrade() {
        val descriptor = DataDescriptor(
            sha256 = "previous-install",
            files = mapOf(
                "usr\\share" to "",
                "usr\\share\\libime" to "",
                "usr/share/libime/sc.dict" to "dictionary-hash",
                "usr/share/libime/zh_CN.lm" to "model-hash"
            ),
            symlinks = mapOf("usr\\share\\rime-data\\opencc" to "usr\\share\\opencc")
        )

        val normalized = descriptor.normalizePaths()
        assertEquals(mapOf("usr/share/rime-data/opencc" to "usr/share/opencc"), normalized.symlinks)

        val installed = normalized.forgetMissingPaths(
            fileExists = { it == "usr/share/libime/sc.dict" },
            linkExists = { false }
        )
        assertEquals("", installed.sha256)
        assertEquals(
            mapOf("usr/share" to "", "usr/share/libime" to "", "usr/share/libime/sc.dict" to "dictionary-hash"),
            installed.files
        )
        assertEquals(emptyMap<String, String>(), installed.symlinks)
    }
}
