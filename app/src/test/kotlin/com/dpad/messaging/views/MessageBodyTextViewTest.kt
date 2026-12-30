package com.dpad.messaging.views

import android.text.Spannable
import android.view.KeyEvent
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class MessageBodyTextViewTest {

    @Test
    fun linksDoNotConsumeDpadNavigation() {
        val view = MessageBodyTextView(ApplicationProvider.getApplicationContext())
        view.text = "See https://example.com"
        val text = view.text as Spannable
        val method = requireNotNull(view.movementMethod)

        for (keyCode in listOf(
            KeyEvent.KEYCODE_DPAD_UP,
            KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_DPAD_RIGHT
        )) {
            val event = KeyEvent(KeyEvent.ACTION_DOWN, keyCode)
            assertFalse(method.onKeyDown(view, text, keyCode, event))
            assertFalse(view.onKeyDown(keyCode, event))
        }
    }

    @Test
    fun longMessageScrollsLineByLineAndStopsAtTheEnd() {
        val controller = org.robolectric.Robolectric.buildActivity(
            androidx.appcompat.app.AppCompatActivity::class.java
        ).create().start().resume()
        val activity = controller.get()
        val view = MessageBodyTextView(activity)
        activity.setContentView(view)
        val body = (1..80).joinToString("\n") + "\nhttps://example.com\n" +
            (81..120).joinToString("\n")
        view.text = body
        val root = activity.window.decorView
        root.measure(
            android.view.View.MeasureSpec.makeMeasureSpec(300, android.view.View.MeasureSpec.AT_MOST),
            android.view.View.MeasureSpec.makeMeasureSpec(0, android.view.View.MeasureSpec.AT_MOST)
        )
        root.layout(0, 0, root.measuredWidth, root.measuredHeight)
        requireNotNull(view.layout) { "no layout after measure/layout" }

        assertTrue(view.canScrollVertically(1))
        assertFalse(view.canScrollVertically(-1))
        assertTrue(view.hasOverflow())
        assertTrue(view.onKeyDown(KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_DOWN)))
        assertTrue(view.scrollY > 0)

        var guard = 0
        while (guard++ < 500) {
            val event = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_DOWN)
            if (!view.onKeyDown(KeyEvent.KEYCODE_DPAD_DOWN, event)) break
        }
        assertFalse(view.canScrollVertically(1))
        assertTrue(view.scrollY > 0)
        controller.pause().stop().destroy()
    }
}
