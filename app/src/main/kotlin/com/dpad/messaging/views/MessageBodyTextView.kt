package com.dpad.messaging.views

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.ContactsContract
import android.text.Spannable
import android.text.Selection
import android.text.method.LinkMovementMethod
import android.text.style.ClickableSpan
import android.text.style.URLSpan
import android.text.util.Linkify
import android.text.TextPaint
import android.util.AttributeSet
import android.widget.TextView
import androidx.appcompat.widget.AppCompatTextView
import androidx.appcompat.app.AlertDialog
import com.dpad.messaging.R
import kotlin.math.roundToInt

/** Limits a message body to part of the screen so the rest can be read line by line. */
class MessageBodyTextView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : AppCompatTextView(context, attrs, defStyleAttr) {

    private var applyingLinks = false

    init {
        maxHeight = (resources.displayMetrics.heightPixels * MAX_HEIGHT_RATIO)
            .roundToInt()
            .coerceAtLeast(lineHeight)
        isVerticalScrollBarEnabled = true
        isScrollbarFadingEnabled = false
        overScrollMode = OVER_SCROLL_IF_CONTENT_SCROLLS
        linksClickable = true
        isFocusable = false
        isFocusableInTouchMode = false
        // LinkMovementMethod handles taps, but its key handling swallows D-pad
        // arrows (it moves the text selection instead). Let those keys reach
        // the message list; onKeyDown below still activates links with OK.
        movementMethod = DpadLinkMovementMethod
        highlightColor = context.getColor(R.color.bubbleTextHighlight)
    }

    override fun setText(text: CharSequence?, type: BufferType?) {
        super.setText(text, type)
        if (applyingLinks) return
        applyingLinks = true
        try {
            Linkify.addLinks(this, Linkify.WEB_URLS or Linkify.PHONE_NUMBERS)
            replacePhoneLinks()
        } finally {
            applyingLinks = false
        }
    }

    override fun onFocusChanged(focused: Boolean, direction: Int, previouslyFocusedRect: android.graphics.Rect?) {
        super.onFocusChanged(focused, direction, previouslyFocusedRect)
        if (focused) {
            // Only highlight a link that is actually visible. For a long message
            // the link may be below the fold, so nothing is selected until it
            // scrolls into view.
            selectVisibleLink()
        } else {
            val spannable = text as? Spannable ?: return
            Selection.removeSelection(spannable)
        }
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        if (hasWindowFocus()) selectVisibleLink()
    }

    override fun onKeyDown(keyCode: Int, event: android.view.KeyEvent): Boolean =
        handleDpadKeyDown(keyCode) || super.onKeyDown(keyCode, event)

    /**
     * Handles arrow/OK keys for the focused bubble. Up/Down scroll one line and
     * return false at the edges so focus can leave the message; OK activates a
     * visible link and returns false otherwise so the bubble click can run.
     */
    fun handleDpadKeyDown(keyCode: Int): Boolean {
        return when (keyCode) {
            android.view.KeyEvent.KEYCODE_DPAD_UP -> scrollByLine(-1)
            android.view.KeyEvent.KEYCODE_DPAD_DOWN -> scrollByLine(1)
            android.view.KeyEvent.KEYCODE_DPAD_CENTER,
            android.view.KeyEvent.KEYCODE_ENTER -> activateVisibleLink()
            else -> false
        }
    }

    /** Opens the link currently visible in the bubble, if there is one. */
    fun activateVisibleLink(): Boolean {
        val link = visibleLink() ?: return false
        link.onClick(this)
        return true
    }

    /** True when the body is taller than the capped bubble and can be scrolled. */
    fun hasOverflow(): Boolean = canScrollVertically(1) || canScrollVertically(-1)

    /** Scrolls a line at a time; false lets focus leave the message at the edge. */
    private fun scrollByLine(direction: Int): Boolean {
        val layout = layout ?: return false
        val maxScroll = (layout.height - height).coerceAtLeast(0)
        if (maxScroll <= 0) return false
        val step = (lineHeight.takeIf { it > 0 } ?: (height / 4).coerceAtLeast(1)) * direction
        val target = (scrollY + step).coerceIn(0, maxScroll)
        if (target == scrollY) return false
        scrollTo(0, target)
        selectVisibleLink()
        return true
    }

    /** The first link intersecting the visible lines, if any. */
    private fun visibleLink(): ClickableSpan? {
        val spannable = text as? Spannable ?: return null
        val layout = layout ?: return null
        if (spannable.isEmpty() || height <= 0) return null
        val topLine = layout.getLineForVertical(scrollY.coerceAtLeast(0))
        val bottomLine = layout.getLineForVertical((scrollY + height).coerceAtMost(layout.height))
        val start = layout.getLineStart(topLine.coerceAtLeast(0))
        val end = layout.getLineEnd(bottomLine.coerceAtLeast(topLine))
        return spannable.getSpans(start, end, ClickableSpan::class.java).firstOrNull()
    }

    private fun selectVisibleLink() {
        val spannable = text as? Spannable ?: return
        val link = visibleLink()
        if (link == null) {
            Selection.removeSelection(spannable)
            return
        }
        Selection.setSelection(spannable, spannable.getSpanStart(link), spannable.getSpanEnd(link))
    }

    private fun replacePhoneLinks() {
        isFocusable = false
        isFocusableInTouchMode = false
        val text = text as? Spannable ?: return
        text.getSpans(0, text.length, URLSpan::class.java).forEach { span ->
            if (!span.url.startsWith("tel:", ignoreCase = true)) return@forEach
            val start = text.getSpanStart(span)
            val end = text.getSpanEnd(span)
            val number = Uri.decode(Uri.parse(span.url).schemeSpecificPart ?: return@forEach)
            text.removeSpan(span)
            text.setSpan(object : ClickableSpan() {
                override fun onClick(widget: android.view.View) {
                    showPhoneActions(number)
                }

                override fun updateDrawState(ds: TextPaint) {
                    ds.isUnderlineText = true
                    ds.color = currentTextColor
                }
            }, start, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        isFocusable = false
        isFocusableInTouchMode = false
    }

    private fun showPhoneActions(number: String) {
        val actions = arrayOf(
            context.getString(R.string.call),
            context.getString(R.string.send_message),
            context.getString(R.string.add_to_contacts)
        )
        AlertDialog.Builder(context)
            .setTitle(number)
            .setItems(actions) { _, which ->
                val intent = when (which) {
                    0 -> Intent(Intent.ACTION_DIAL, Uri.parse("tel:${Uri.encode(number)}"))
                    1 -> Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:${Uri.encode(number)}"))
                    2 -> Intent(Intent.ACTION_INSERT, ContactsContract.Contacts.CONTENT_URI).apply {
                        putExtra(ContactsContract.Intents.Insert.PHONE, number)
                    }
                    else -> return@setItems
                }
                context.startActivity(intent)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private companion object {
        const val MAX_HEIGHT_RATIO = 0.45f

        /** Link taps only: arrow keys belong to the message list's focus navigation. */
        private object DpadLinkMovementMethod : LinkMovementMethod() {
            override fun onKeyDown(
                widget: TextView,
                text: Spannable,
                keyCode: Int,
                event: android.view.KeyEvent
            ): Boolean = false

            override fun onKeyUp(
                widget: TextView,
                text: Spannable,
                keyCode: Int,
                event: android.view.KeyEvent
            ): Boolean = false
        }
    }
}
