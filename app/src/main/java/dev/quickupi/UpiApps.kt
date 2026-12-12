package dev.quickupi

import android.content.Context

data class UpiApp(val pkg: String, val name: String)

/** Third-party UPI payment apps only. Bank apps and wallets are not in this list. */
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
        return known.filter { runCatching { manager.getPackageInfo(it.pkg, 0) }.isSuccess }
    }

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
