// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.view.View
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowLooper

internal fun awaitLibraryStartup(library: Library) {
    val loader = Library::class.java.getDeclaredField("loader").apply { isAccessible = true }
    (loader.get(library) as ExecutorService).submit {}.get(5, TimeUnit.SECONDS)
    ShadowLooper.idleMainLooper()
    assertTrue(library.isLoaded)
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [23, 26], qualifiers = "land")
@LooperMode(LooperMode.Mode.PAUSED)
class LibraryFocusTest {
    @Test
    fun focusSwitchesSourceAndIgnoresAbandonedOptions() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).create()
        val activity = controller.get()
        val type = MainActivity::class.java
        val switch = type.getDeclaredMethod("switchTab", Int::class.javaPrimitiveType).apply { isAccessible = true }
        val buttons = type.getDeclaredField("sourceButtons").apply { isAccessible = true }
        fun option(index: Int) = (buttons.get(activity) as List<*>)[index] as View
        try {
            awaitLibraryStartup(type.getDeclaredField("library").apply { isAccessible = true }.get(activity) as Library)
            for (tab in listOf(3, 4)) {
                switch.invoke(activity, tab)
                assertTrue(option(1).requestFocus())
                assertTrue(option(0).requestFocus())
                ShadowLooper.idleMainLooper()
                assertTrue(option(0).isSelected)
                for (index in listOf(1, 0)) {
                    assertTrue(option(index).requestFocus())
                    ShadowLooper.idleMainLooper()
                    assertTrue(option(index).isSelected)
                    assertTrue(option(index).hasFocus())
                }
            }
        } finally {
            controller.destroy()
        }
    }
}
