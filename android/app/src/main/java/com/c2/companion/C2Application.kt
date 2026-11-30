package com.c2.companion

import android.app.Application
import com.c2.companion.memory.C2EncryptedStore
import com.c2.companion.tasks.C2TaskStore

class C2Application : Application() {
    lateinit var store: C2EncryptedStore
        private set

    override fun onCreate() {
        super.onCreate()
        instance = this
        store = C2EncryptedStore(this)
        // Recover any interrupted RUNNING tasks from an OS process kill cleanly on boot/start
        C2TaskStore(store).recoverInterruptedTasks()
    }

    companion object {
        lateinit var instance: C2Application
            private set
    }
}
