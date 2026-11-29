package com.dpad.messaging.helpers

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class CoverScreenNotifierTest {

    @Test
    fun coverScreenApiIsOptionalOnNonKyoceraDevices() {
        val context = ApplicationProvider.getApplicationContext<Context>()

        assertFalse(CoverScreenNotifier.isAvailable(context))
    }
}
