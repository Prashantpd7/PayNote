package dev.quickupi

import android.content.Context
import android.content.Intent
import android.net.Uri

data class UpiRoute(val scheme: String, val authority: String, val path: String = "")

data class UpiApp(val pkg: String, val name: String, val routes: List<UpiRoute> = emptyList())

/** Third-party UPI payment apps only. Bank apps and wallets are not in this list. */
object UpiApps {
    private val known = listOf(
        UpiApp("com.phonepe.app", "PhonePe", listOf(UpiRoute("phonepe", "pay"), UpiRoute("phonepe", "upi", "/pay"))),
        UpiApp("com.google.android.apps.nbu.paisa.user", "Google Pay", listOf(UpiRoute("tez", "upi", "/pay"), UpiRoute("gpay", "upi", "/pay"), UpiRoute("tez", "pay"), UpiRoute("gpay", "pay"))),
        UpiApp("net.one97.paytm", "Paytm", listOf(UpiRoute("paytmmp", "pay"), UpiRoute("paytmmp", "upi", "/pay"))),
        UpiApp("in.org.npci.upiapp", "BHIM", listOf(UpiRoute("bhim", "upi", "/pay"), UpiRoute("bhim", "pay"))),
        UpiApp("in.amazon.mShop.android.shopping", "Amazon Pay", listOf(UpiRoute("amazonpay", "upi", "/pay"), UpiRoute("amazonpay", "pay"))),
        UpiApp("com.dreamplug.androidapp", "CRED", listOf(UpiRoute("credpay", "upi", "/pay"))),
        UpiApp("com.mobikwik_new", "MobiKwik", listOf(UpiRoute("mobikwik", "upi", "/pay"))),
        UpiApp("com.freecharge.android", "Freecharge", listOf(UpiRoute("freecharge", "upi", "/pay"))),
        UpiApp("com.naviapp", "Navi", listOf(UpiRoute("navi", "upi", "/pay"))),
        UpiApp("com.jupiter.money", "Jupiter", listOf(UpiRoute("jupiter", "upi", "/pay")))
    )

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences("upi_app", Context.MODE_PRIVATE)

    /** Only the apps that are installed on this phone. Nothing is guessed. */
    fun installed(context: Context): List<UpiApp> {
        val manager = context.packageManager
        return known.filter { runCatching { manager.getPackageInfo(it.pkg, 0) }.isSuccess }
    }

    fun isEnabled(context: Context, pkg: String): Boolean =
        runCatching { context.packageManager.getApplicationInfo(pkg, 0).enabled }.getOrDefault(false)

    /** Candidate URIs for opening [app] directly with all UPI payment details pre-filled. */
    fun paymentUris(app: UpiApp, upiUri: Uri): List<Uri> {
        if (upiUri.queryParameterNames.contains("sign")) return listOf(upiUri)
        val query = upiUri.encodedQuery
        val alternates = app.routes.map { route ->
            Uri.Builder()
                .scheme(route.scheme)
                .authority(route.authority)
                .apply { if (route.path.isNotEmpty()) path(route.path) }
                .encodedQuery(query)
                .build()
        }
        return listOf(upiUri) + alternates
    }

    /** Direct package-scoped intents to launch [app] with pre-filled payment details. */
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
