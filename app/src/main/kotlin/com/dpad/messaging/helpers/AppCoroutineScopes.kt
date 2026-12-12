package com.dpad.messaging.helpers

import android.util.Log
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

object AppCoroutineScopes {
    private val rootJob = SupervisorJob()
    private val handler = CoroutineExceptionHandler { _, error ->
        Log.e("DPAD_MSG", "Uncaught coroutine exception", error)
    }
    val io: CoroutineScope = CoroutineScope(rootJob + Dispatchers.IO + handler)
    val main: CoroutineScope = CoroutineScope(rootJob + Dispatchers.Main.immediate + handler)

    fun cancelAll() {
        rootJob.cancel()
    }
}
