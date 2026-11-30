package com.c2.companion

import android.app.Application
import android.content.ComponentCallbacks2
import com.c2.companion.memory.C2EncryptedStore
import com.c2.companion.network.C2Network
import com.c2.companion.tasks.C2TaskStore
import com.c2.companion.ui.C2AvatarBitmapCache
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class C2Application : Application() {
    val store: C2EncryptedStore by lazy { C2EncryptedStore(this) }
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        instance = this
        // Defer task-store recovery off the main thread so cold startup shows UI immediately
        appScope.launch {
            C2TaskStore(store).recoverInterruptedTasks()
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND ||
            level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
            level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL
        ) {
            C2AvatarBitmapCache.clear()
            C2Network.evictIdleConnections()
        }
    }

    companion object {
        lateinit var instance: C2Application
            private set
    }
}
