package com.stmini.app

import android.app.Application
import com.stmini.app.di.StminiAppContainer

class StminiApplication : Application() {
    lateinit var container: StminiAppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = StminiAppContainer(filesDir)
        container.recoverOnStartup()
    }
}
