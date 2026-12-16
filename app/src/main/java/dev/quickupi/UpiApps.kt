package dev.quickupi

import android.content.Context
import android.content.Intent
import android.net.Uri

data class UpiApp(val pkg: String, val name: String)

object UpiApps {
    private val known = listOf(
        UpiApp("com.phonepe.app", "PhonePe"),
        UpiApp("com.google.android.apps.nbu.paisa.user", "Google Pay"),
        UpiApp("net.one97.paytm", "Paytm"),
        UpiApp("in.org.npci.upiapp", "BHIM"),
        UpiApp("in.amazon.mShop.android.shopping", "Amazon Pay"),
        UpiApp("com.dreamplug.androidapp", "CRED"),
        UpiApp("com.mobikwik_new", "MobiKwik"),
        UpiApp("com.freecharge.android", "Freecharge"),
        UpiApp("com.naviapp", "Navi"),
        UpiApp("com.jupiter.money", "Jupiter")
    )

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences("upi_app", Context.MODE_PRIVATE)

    /** Only the apps that are installed on this phone. Nothing is guessed. */
    fun installed(context: Context): List<UpiApp> {
        val manager = context.packageManager
        val handlers = manager.queryIntentActivities(
            Intent(Intent.ACTION_VIEW, Uri.parse("upi://pay")),
            android.content.pm.PackageManager.MATCH_DEFAULT_ONLY
        ).filter { it.activityInfo.exported && it.activityInfo.packageName != context.packageName }
            .map { UpiApp(it.activityInfo.packageName, it.loadLabel(manager).toString()) }
        val named = known.filter { app -> handlers.any { it.pkg == app.pkg } ||
            runCatching { manager.getPackageInfo(app.pkg, 0) }.isSuccess }
        return (named + handlers).distinctBy { it.pkg }
    }

    fun isEnabled(context: Context, pkg: String): Boolean =
        runCatching { context.packageManager.getApplicationInfo(pkg, 0).enabled }.getOrDefault(false)

    /** Use the documented UPI route. Invented private schemes are not equivalent entry points. */
    fun paymentUris(app: UpiApp, upiUri: Uri): List<Uri> = listOf(upiUri)

    fun paymentIntents(app: UpiApp, upiUri: Uri): List<Intent> =
        paymentUris(app, upiUri).map { Intent(Intent.ACTION_VIEW, it).setPackage(app.pkg) }

    /** The app the user picked before, or the only installed app. Null when none is installed. */
    fun selected(context: Context): UpiApp? {
        val apps = installed(context)
        val saved = prefs(context).getString("package", "").orEmpty()
        return apps.firstOrNull { it.pkg == saved } ?: apps.firstOrNull()
    }

    fun select(context: Context, app: UpiApp) {
        prefs(context).edit().putString("package", app.pkg).apply()
    }
}
