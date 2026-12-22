// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.os.Handler
import android.os.Looper
import org.robolectric.RuntimeEnvironment
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [23, 26])
@LooperMode(LooperMode.Mode.PAUSED)
class ArtworkLifecycleTest {
    @Test fun pageChangeDropsPendingArtworkOnly() {
        val loader = ArtworkLoader(RuntimeEnvironment.getApplication())
        try {
            val handler = ArtworkLoader::class.java.getDeclaredField("main")
                .apply { isAccessible = true }.get(loader) as Handler
            val calls = mutableListOf<String>()
            handler.post { calls.add("old") }
            Handler(Looper.getMainLooper()).post { calls.add("other") }
            loader.cancelPage()
            handler.post { calls.add("new") }
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(listOf("other", "new"), calls)
        } finally {
            loader.close()
        }
    }
}
