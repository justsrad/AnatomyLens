package com.example.anatomylens.render.filament

import com.google.android.filament.Filament

/** Loads Filament's native library once. Keep [VERSION] in step with gradle/libs.versions.toml. */
internal object FilamentRuntime {
    const val VERSION = "1.80.1"

    @Volatile private var ready = false

    fun init() {
        if (ready) return
        synchronized(this) {
            if (!ready) {
                Filament.init()
                ready = true
            }
        }
    }
}
