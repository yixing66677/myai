package com.example.myai.util

import androidx.appcompat.app.AppCompatDelegate
import com.example.myai.data.Store

object ThemeHelper {
    fun apply() {
        val mode = when (Store.config.theme) {
            "light" -> AppCompatDelegate.MODE_NIGHT_NO
            "dark", "black" -> AppCompatDelegate.MODE_NIGHT_YES
            else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
        }
        AppCompatDelegate.setDefaultNightMode(mode)
    }

    fun isAmoled(): Boolean = Store.config.theme == "black"
}
