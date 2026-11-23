package com.yogi.store

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build

/** Once a day: are there new builds of apps on this phone? Then a notification. */
class UpdateCheck : BroadcastReceiver() {
    override fun onReceive(ctx: Context, i: Intent) {
        Store.init(ctx)
        schedule(ctx)
        if (i.action != ACTION || !on) return
        val done = goAsync()
        Thread {
            try {
                val apps = Gh.catalog(ctx, true)
                val ups = apps.filter { Gh.state(ctx, it) == Gh.State.UPDATE }
                if (ups.isNotEmpty()) notify(ctx, ups.joinToString(", ") { it.name })
            } catch (_: Throwable) {
            } finally {
                done.finish()
            }
        }.start()
    }

    companion object {
        const val ACTION = "com.yogi.store.CHECK"
        val on: Boolean get() = Store.bool("daily", true)

        fun schedule(ctx: Context) {
            val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val pi = PendingIntent.getBroadcast(ctx, 1, Intent(ctx, UpdateCheck::class.java).setAction(ACTION),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            if (!on) { am.cancel(pi); return }
            am.setInexactRepeating(AlarmManager.RTC, System.currentTimeMillis() + AlarmManager.INTERVAL_HOUR * 3,
                AlarmManager.INTERVAL_DAY, pi)
        }

        private fun notify(ctx: Context, names: String) {
            if (Build.VERSION.SDK_INT >= 33 &&
                ctx.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(NotificationChannel("updates", "App updates", NotificationManager.IMPORTANCE_DEFAULT))
            val open = PendingIntent.getActivity(ctx, 0, Intent(ctx, MainActivity::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            @Suppress("DEPRECATION")
            val b = if (Build.VERSION.SDK_INT >= 26) android.app.Notification.Builder(ctx, "updates") else android.app.Notification.Builder(ctx)
            val n = b.setSmallIcon(R.drawable.ic_stat)
                .setContentTitle("Updates ready in Yogi Store")
                .setContentText(names)
                .setContentIntent(open)
                .setAutoCancel(true)
                .build()
            try { nm.notify(1, n) } catch (_: Exception) {}
        }
    }
}
