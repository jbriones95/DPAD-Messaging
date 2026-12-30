package com.dpad.messaging.views

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class DpadRecyclerViewTest {

    private class ItemAdapter(private val count: Int) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        override fun getItemCount(): Int = count

        override fun getItemViewType(position: Int): Int = if (position == 0) 0 else 1

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val context = parent.context
            val view = TextView(context).apply {
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    80
                )
                // Position 0 is a non-focusable date header, mirroring ThreadActivity.
                isFocusable = viewType != 0
                isFocusableInTouchMode = viewType != 0
                text = if (viewType == 0) "Today" else "Message"
            }
            return object : RecyclerView.ViewHolder(view) {}
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            (holder.itemView as TextView).text = if (position == 0) "Today" else "Message $position"
        }
    }

    @Test
    fun topMostMessageWithDateHeaderAboveItIsStillTheTopEdge() {
        val activity = Robolectric.buildActivity(androidx.appcompat.app.AppCompatActivity::class.java)
            .setup().get()
        val root = FrameLayout(activity)
        val rv = DpadRecyclerView(activity).apply {
            layoutManager = LinearLayoutManager(activity).apply { stackFromEnd = true }
            adapter = ItemAdapter(30)
            consumeUpAtTop = true
        }
        root.addView(rv, FrameLayout.LayoutParams(400, 400))
        activity.setContentView(root)
        rv.scrollToPosition(0)
        root.measure(
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY)
        )
        root.layout(0, 0, 400, 400)
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()

        val firstMessage = rv.findViewHolderForAdapterPosition(1)?.itemView
        requireNotNull(firstMessage) { "first message was not laid out" }
        assertTrue(firstMessage.requestFocus())
        assertTrue(firstMessage.isFocused)

        // Before the fix this fell through to the parent (toolbar) because
        // adapter position 0 is a non-focusable date header.
        assertSame(firstMessage, rv.focusSearch(firstMessage, View.FOCUS_UP))

        val down = rv.focusSearch(firstMessage, View.FOCUS_DOWN)
        assertTrue(down != null && down !== firstMessage)
    }

    @Test
    fun detachedFocusedViewDoesNotTriggerTopEdgeEscape() {
        val activity = Robolectric.buildActivity(androidx.appcompat.app.AppCompatActivity::class.java)
            .setup().get()
        val root = FrameLayout(activity)
        var escaped = false
        val rv = DpadRecyclerView(activity).apply {
            layoutManager = LinearLayoutManager(activity).apply { stackFromEnd = true }
            adapter = ItemAdapter(30)
            consumeUpAtTop = true
            onTopEdgeReached = { escaped = true }
        }
        root.addView(rv, FrameLayout.LayoutParams(400, 400))
        activity.setContentView(root)
        rv.scrollToPosition(0)
        root.measure(
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY)
        )
        root.layout(0, 0, 400, 400)
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()

        val detached = TextView(activity)
        rv.focusSearch(detached, View.FOCUS_UP)
        org.junit.Assert.assertFalse(escaped)
    }
}
