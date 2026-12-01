package com.dpad.messaging.views

import android.text.Spannable
import android.view.KeyEvent
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertFalse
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
}
