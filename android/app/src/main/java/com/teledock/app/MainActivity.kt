package com.teledock.app

import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import com.teledock.app.data.SettingsStore
import com.teledock.app.ui.TeleDockApp

/**
 * Single activity. AppCompatActivity so per-app language (AppCompatDelegate
 * locales) applies on Android versions before 13 as well.
 */
class MainActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val store = SettingsStore(applicationContext)
        setContent {
            TeleDockApp(store)
        }
    }
}
