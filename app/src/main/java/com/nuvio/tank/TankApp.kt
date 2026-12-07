package com.nuvio.tank

import android.app.Application

class TankApp : Application() {
    override fun onCreate() {
        super.onCreate()
        NetworkClient.init(this)
    }
}