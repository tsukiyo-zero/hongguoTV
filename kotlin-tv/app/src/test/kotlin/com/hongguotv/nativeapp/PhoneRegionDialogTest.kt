// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.app.Activity
import android.view.View
import android.view.ViewGroup
import android.widget.*
import okhttp3.ResponseBody.Companion.toResponseBody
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

    @Test
    fun limitedSendOpensSeparateRedactedReport() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val account = AccountController(activity) {}
        val info = activity.applicationInfo
        val flags = info.flags
        val calls = java.util.concurrent.atomic.AtomicInteger()
        val sends = java.util.concurrent.atomic.AtomicInteger()
        try {
            info.flags = flags or android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE
            val fake = okhttp3.OkHttpClient.Builder().addInterceptor { chain ->
                val request = chain.request()
                calls.incrementAndGet()
                val body = if (request.url.encodedPath == "/service/2/device_register/") {
                    """{"device_id":"333","install_id":"444"}"""
                } else {
                    sends.incrementAndGet()
                    """{"message":"error","data":{"error_code":7,"retry_time":7200,"description":"private"}}"""
                }
                okhttp3.Response.Builder().request(request).protocol(okhttp3.Protocol.HTTP_1_1)
                    .code(200).message("fixture").body(body.toResponseBody())
                    .build()
            }.build()
            account.javaClass.getDeclaredField("phoneHttp").apply { isAccessible = true }.set(account, fake)
            account.javaClass.getDeclaredMethod("phone").apply { isAccessible = true }.invoke(account)
            val dialog = ShadowAlertDialog.getLatestAlertDialog()
            val inputs = views(dialog.window!!.decorView)
            val digits = "5".repeat(8)
            inputs.filterIsInstance<EditText>().first().setText("+852$digits")
            val send = inputs.filterIsInstance<Button>().first { it.text == "获取验证码" }
            send.performClick()
            send.performClick()
            val worker = account.javaClass.getDeclaredField("worker").apply { isAccessible = true }
                .get(account) as java.util.concurrent.ExecutorService
            worker.submit {}.get(5, java.util.concurrent.TimeUnit.SECONDS)
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            assertEquals(1, sends.get())
            assertEquals(2, calls.get())
            assertFalse(send.isEnabled)
            val action = inputs.filterIsInstance<Button>().first { it.text == "查看脱敏诊断" }
            assertEquals(View.VISIBLE, action.visibility)
            action.performClick()
            val panel = org.robolectric.shadows.ShadowDialog.getLatestDialog()
            val text = views(panel.window!!.decorView).filterIsInstance<TextView>().joinToString { it.text }
            assertTrue(text.contains("业务码 7"))
            assertTrue(text.contains("+852 · 本地号码 8 位"))
            assertFalse(text.contains(digits))
            assertFalse(text.contains("private"))
            assertTrue(text.contains("设备初始化已完成"))
            assertTrue(send.text.startsWith("7200s"))
            panel.dismiss()
            dialog.dismiss()
            account.javaClass.getDeclaredMethod("phone").apply { isAccessible = true }.invoke(account)
            val reopened = views(ShadowAlertDialog.getLatestAlertDialog().window!!.decorView)
            assertTrue(reopened.filterIsInstance<Button>().any { !it.isEnabled && it.text.endsWith("后重发") })
        } finally {
            info.flags = flags
            account.destroy()
            controller.pause().stop().destroy()
        }
    }
}
