// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.app.Activity
import android.view.View
import android.view.ViewGroup
import android.widget.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*
import org.robolectric.shadows.ShadowAlertDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [23, 26])
@GraphicsMode(GraphicsMode.Mode.LEGACY)
class PhoneRegionDialogTest {
    private fun views(v: View): List<View> =
        listOf(v) + if (v is ViewGroup) (0 until v.childCount).flatMap { views(v.getChildAt(it)) } else emptyList()

    @Test
    fun selectingRegionClearsFieldsAndBlocksInvalidNumberLocally() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val account = AccountController(controller.get()) {}
        try {
            val open = account.javaClass.getDeclaredMethod("phone").apply { isAccessible = true }
            open.invoke(account)
            val dialog = ShadowAlertDialog.getLatestAlertDialog()
            val fields = views(dialog.window!!.decorView).filterIsInstance<EditText>()
            fields[0].setText("123")
            fields[1].setText("456")
            val buttons = views(dialog.window!!.decorView).filterIsInstance<Button>()
            buttons.first { it.text.startsWith("+86") }.performClick()
            val picker = ShadowAlertDialog.getLatestAlertDialog()
            val list = views(picker.window!!.decorView).filterIsInstance<ListView>().first { it.count == 14 }
            assertTrue(list.adapter.getItem(1).toString().endsWith("+852"))
            list.performItemClick(null, 1, 1L)
            assertTrue(fields.all { it.text.isEmpty() })
            fields[0].setText("1".repeat(11))
            buttons.first { it.text == "获取验证码" }.performClick()
            assertTrue(views(dialog.window!!.decorView).filterIsInstance<TextView>().any { it.text.contains("8 位") })
            dialog.dismiss()
            open.invoke(account)
            val reopened = views(ShadowAlertDialog.getLatestAlertDialog().window!!.decorView)
            assertTrue(reopened.filterIsInstance<Button>().any { it.text.startsWith("+852") })
            assertTrue(reopened.filterIsInstance<EditText>().all { it.text.isEmpty() })
        } finally {
            account.destroy()
            controller.pause().stop().destroy()
        }
    }
}
