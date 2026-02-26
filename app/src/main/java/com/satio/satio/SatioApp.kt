package com.satio.satio

import android.app.Application
import com.google.firebase.FirebaseApp

class SatioApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // Fuerza la inicialización de Firebase para evitar crash al abrir Firestore
        FirebaseApp.initializeApp(this)
    }
}