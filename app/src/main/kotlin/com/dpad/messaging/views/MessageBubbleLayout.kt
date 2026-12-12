package com.dpad.messaging.views

import android.content.Context
import android.util.AttributeSet
import android.view.KeyEvent
import android.widget.LinearLayout
import android.widget.TextView
import com.dpad.messaging.R

/** The focusable message bubble; delegates scrolling and link activation to its body. */
class MessageBubbleLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : LinearLayout(context, attrs, defStyleAttr) {

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val body = findViewById<TextView>(R.id.tv_body)
        if (body is MessageBodyTextView && body.handleDpadKeyDown(keyCode)) {
            return true
        }
        return super.onKeyDown(keyCode, event)
    }
}
