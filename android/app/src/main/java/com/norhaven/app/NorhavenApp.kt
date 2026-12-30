package com.norhaven.app

import android.app.Application
import com.norhaven.app.data.Problems

class NorhavenApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Problems.install(this)
    }
}
