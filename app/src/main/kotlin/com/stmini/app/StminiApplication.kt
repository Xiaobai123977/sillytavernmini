package com.stmini.app

import android.app.Application
import com.stmini.app.di.AppBootstrapHolder

class StminiApplication : Application() {
    lateinit var bootstrapHolder: AppBootstrapHolder
        private set
    val container: com.stmini.app.di.StminiAppContainer
        get() = (bootstrapHolder.bootstrapState.value as? com.stmini.app.di.AppBootstrapState.Ready)?.container
            ?: error("Application bootstrap has not completed")

    override fun onCreate() {
        super.onCreate()
        bootstrapHolder = AppBootstrapHolder(this)
        bootstrapHolder.initializeOnce()
    }
}
