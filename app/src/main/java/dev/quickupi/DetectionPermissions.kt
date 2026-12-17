package dev.quickupi

import android.app.Activity
import android.app.AlertDialog
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner

internal object DetectionPreference {
    fun enabled(context: Context) = context.getSharedPreferences("detection_health",Context.MODE_PRIVATE).getBoolean("enabled",true)
    fun set(context: Context, enabled: Boolean) {
        context.getSharedPreferences("detection_health",Context.MODE_PRIVATE).edit().putBoolean("enabled",enabled).apply()
        if(!enabled) {
            val manager = context.getSystemService(NotificationManager::class.java)
            manager.activeNotifications.filter { it.tag?.startsWith("detected-") == true || it.tag == "detection-health" }
                .forEach { manager.cancel(it.tag,it.id) }
        }
    }
}

/** Checks only permissions Android exposes for PayNote, never another app's settings. */
internal class DetectionPermissions(private val activity: Activity) : DefaultLifecycleObserver {
    private val handler = Handler(Looper.getMainLooper())
    private var dialog: AlertDialog? = null
    private var current = ""
    private val check = object : Runnable {
        override fun run() { refresh(); handler.postDelayed(this,1000) }
    }
    override fun onResume(owner: LifecycleOwner) { handler.post(check) }
    override fun onPause(owner: LifecycleOwner) { handler.removeCallbacks(check); dialog?.dismiss(); dialog=null; current="" }
    fun refresh() {
        DetectionRuntime.reconnect(activity)
        val manager = activity.getSystemService(NotificationManager::class.java)
        val missing = when {
            !DetectionPreference.enabled(activity) -> ""
            !DetectionNotifications.access(activity) -> "access"
            !manager.areNotificationsEnabled() -> "notifications"
            manager.getNotificationChannel("detected")?.importance == NotificationManager.IMPORTANCE_NONE -> "channel"
            else -> ""
        }
        if(missing == current && dialog?.isShowing == true) return
        dialog?.dismiss(); dialog=null; current=missing
        if(missing.isEmpty() || activity.isFinishing) return
        val access = missing == "access"
        dialog = AlertDialog.Builder(activity).setTitle(if(access) "Enable payment detection" else "Enable PayNote notifications")
            .setMessage(if(access) "Allow notification access so PayNote can detect payment alerts from supported UPI and bank apps. It does not read app screens or typing, and discards OTP messages. Keep payment alerts enabled in those apps. For reliable background detection, allow unrestricted battery use for PayNote."
                else "PayNote notifications are off. Turn them on to receive detected-payment alerts and quick category actions.")
            .setCancelable(false)
            .setPositiveButton("Open settings") { _,_ ->
                val intent = when(missing) {
                    "access" -> Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
                    "channel" -> Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE,activity.packageName).putExtra(Settings.EXTRA_CHANNEL_ID,"detected")
                    else -> Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE,activity.packageName)
                }
                activity.startActivity(intent)
            }
            .setNegativeButton("Turn detection off") { _,_ -> DetectionPreference.set(activity,false) }
            .show()
    }
}
