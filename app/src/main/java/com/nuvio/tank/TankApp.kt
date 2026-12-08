package com.nuvio.tank

import android.content.ComponentCallbacks2
import androidx.multidex.MultiDexApplication
import coil.Coil

class TankApp : MultiDexApplication() {
    override fun onCreate() {
        super.onCreate()
        ThemeColors.applyAccent(TankStorage.getSettings(this).accentColor)
        NetworkClient.configure(this)
        NetworkClient.warmupAsync()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            runCatching { Coil.imageLoader(this).memoryCache?.clear() }
        }
        if (level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND) {
            LiveTvEngine.clearCache()
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        runCatching { Coil.imageLoader(this).memoryCache?.clear() }
        LiveTvEngine.clearCache()
    }
}
