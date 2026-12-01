package com.dpad.messaging.receivers

import android.content.Context
import android.content.pm.ServiceInfo
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.TestListenableWorkerBuilder
import com.dpad.messaging.dumber.DumberSubscriptions
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
class SmsReceiveCompatibilityTest {

    @Test
    @Config(sdk = [23])
    fun defaultSubscriptionLookupDoesNotCrashOnApi23() {
        val context = ApplicationProvider.getApplicationContext<Context>()

        // A missing SIM/default subscription must not call an API-24-only method.
        DumberSubscriptions.selected(context, -1)
    }

    @Test
    @Config(sdk = [29, 30, 33])
    fun receiveWorkersOmitServiceTypeBeforeApi34() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()

        // API 29-33 reject a foreground-service type that is not declared in
        // the manifest. The workers must leave the type unset there.
        val sms = TestListenableWorkerBuilder<SmsReceiveWorker>(context).build()
        val mms = TestListenableWorkerBuilder<MmsReceiveWorker>(context).build()
        assertEquals(0, sms.getForegroundInfo().foregroundServiceType)
        assertEquals(0, mms.getForegroundInfo().foregroundServiceType)
    }

    @Test
    @Config(sdk = [34])
    fun receiveWorkersUseRemoteMessagingOnApi34() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()

        val sms = TestListenableWorkerBuilder<SmsReceiveWorker>(context).build()
        val mms = TestListenableWorkerBuilder<MmsReceiveWorker>(context).build()
        assertEquals(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING,
            sms.getForegroundInfo().foregroundServiceType
        )
        assertEquals(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING,
            mms.getForegroundInfo().foregroundServiceType
        )
    }

    @Test
    @Config(sdk = [28])
    fun expeditedMmsWorkerProvidesForegroundInfo() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val worker = TestListenableWorkerBuilder<MmsReceiveWorker>(context).build()

        val info = worker.getForegroundInfo()

        assertTrue(info.notificationId != 0)
    }

    @Test
    @Config(sdk = [28])
    fun expeditedSmsWorkerProvidesForegroundInfo() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val worker = TestListenableWorkerBuilder<SmsReceiveWorker>(context).build()

        val info = worker.getForegroundInfo()

        assertTrue(info.notificationId != 0)
    }
}
