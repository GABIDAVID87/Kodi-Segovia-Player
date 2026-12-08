package com.segovia.kodiplayer

import android.app.Application
import app.gyrolet.kodilib.KodiLib

class SegoviaKodiApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        // KodiLib runs its native engine in the dedicated :kodi process.
        if (KodiLib.isEngineProcess()) return
    }
}
