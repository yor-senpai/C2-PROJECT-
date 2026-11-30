package com.c2.companion

import android.app.Application
import com.c2.companion.memory.C2EncryptedStore

class C2Application : Application() {
    lateinit var store: C2EncryptedStore
        private set

    override fun onCreate() {
        super.onCreate()
        instance = this
        store = C2EncryptedStore(this)
    }

    companion object {
        lateinit var instance: C2Application
            private set
    }
}
