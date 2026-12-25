package com.dpm.app

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat

class DPMApp : Application() {
    companion object {
        lateinit var ctx: Context
            private set
    }

    private val storeSyncReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            Store.reload()
            Bus.bump()
        }
    }

    override fun onCreate() {
        super.onCreate()
        ctx = applicationContext
        Procs.appContext = applicationContext
        Procs.inService = Application.getProcessName().endsWith(":presence")
        Api.setVersion(Updater.installedVersion(this))
        if (!Procs.inService) {
            ContextCompat.registerReceiver(
                this,
                storeSyncReceiver,
                IntentFilter(Procs.ACTION_STORE_UPDATED),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            Live.watch(this)
        }
    }
}
