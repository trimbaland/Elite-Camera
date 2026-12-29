package com.trimbaland.elitecamera

import android.app.Application

class App : Application() {
    val lab by lazy { PhotoLab(this) }
}
