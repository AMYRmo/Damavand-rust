package com.amyrmo.damavand.lite

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities

/**
 * The device's current network type (Wave B item 5, routing rules
 * by network type): a routing rule may apply only on Wi-Fi, only on
 * mobile data, only on Ethernet, or on any network. The core has no
 * such condition (its routing-rule "network" field means tcp/udp),
 * so the app enforces it via the rule's `networkType` field: [DMcoreConfig.assemble] drops rules whose
 * type does not match the type at config-build time, and the
 * service rebuilds the config when the type changes mid-session.
 *
 * "any" is both a rule value (matches everything) and the detected
 * value when the type cannot be determined — an undetectable network
 * then applies only "any" rules, never a type-scoped one.
 */
object NetworkType {
    const val ANY = "any"
    const val WIFI = "wifi"
    const val MOBILE = "mobile"
    const val ETHERNET = "ethernet"

    val ALL = setOf(ANY, WIFI, MOBILE, ETHERNET)

    /** True when a rule scoped to [ruleNetwork] applies on [current]. */
    fun matches(ruleNetwork: String, current: String): Boolean =
        ruleNetwork == ANY || ruleNetwork == current

    /** The active network's type, or [ANY] when it cannot be determined. */
    fun current(context: Context): String {
        val cm = try {
            context.getSystemService(ConnectivityManager::class.java)
        } catch (_: Exception) {
            null
        } ?: return ANY
        val caps = try {
            val network = cm.activeNetwork ?: return ANY
            cm.getNetworkCapabilities(network)
        } catch (_: Exception) {
            null
        } ?: return ANY
        // A network can carry several transports (e.g. Wi-Fi +
        // cellular fallback); the first match in this order wins.
        return when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> WIFI
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> ETHERNET
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> MOBILE
            else -> ANY
        }
    }
}
