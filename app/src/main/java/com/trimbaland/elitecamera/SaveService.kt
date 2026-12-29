package com.trimbaland.elitecamera

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo

/** Keeps the app alive for the few seconds it takes to finish photos after the person leaves it. */
class SaveService : Service() {
    override fun onBind(i: Intent?) = null

    override fun onStartCommand(i: Intent?, flags: Int, id: Int): Int {
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel("saving", "Saving photos", NotificationManager.IMPORTANCE_LOW))
        startForeground(1, Notification.Builder(this, "saving").setSmallIcon(R.drawable.ic_mark).setContentTitle("Finishing your photos").build(),
            if (android.os.Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE else 0)
        val lab = (application as? App)?.lab
        if (lab == null || lab.waiting.get() == 0) stopSelf() else {
            lab.onIdle = { stopSelf() }
            if (lab.waiting.get() == 0) stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int) = stopSelf()
}
