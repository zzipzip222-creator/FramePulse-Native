package id.framepulse.nativeopt

import android.app.Application
import android.content.ComponentCallbacks2
import android.util.Log
import id.framepulse.nativeopt.nativecore.NativeEngine

class FramePulseApp : Application() {

    override fun onCreate() {
        super.onCreate()
        instance = this
        // Ensure native library initializes early without allocating any memory pool automatically.
        val ready = NativeEngine.isLoaded
        Log.i(TAG, "FramePulseApp initialized, libframepulse loaded=$ready")
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (!NativeEngine.isLoaded) return
        // Safety mechanism: immediately release locked/warmed pool pages before Android LMK kills apps.
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW &&
            level != ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN
        ) {
            val state = NativeEngine.trimPool()
            Log.w(TAG, "onTrimMemory(level=$level): ${state.statusMessage}")
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        if (NativeEngine.isLoaded) {
            NativeEngine.releasePool()
            Log.w(TAG, "onLowMemory(): native pool fully released (munmap)")
        }
    }

    companion object {
        private const val TAG = "FramePulseApp"
        lateinit var instance: FramePulseApp
            private set
    }
}
