package com.amyrmo.damavand.lite

import android.content.Context
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.UUID

/**
 * Ruleset import from a URL (1.0.6, PattNG P76, 43c8b43e).
 *
 * A ruleset is a JSON array of [RulesetItem] — the same shape PattNG
 * stores in `pref_routing_ruleset` (see the P76 delta report §3):
 * `id`, `remarks`, `ip` / `domain` lists, `process`, `outboundTag`,
 * `port`, `network`, `protocol`, `enabled`, `locked`.
 *
 * Damavand has no ruleset store of its own: an import is
 * **converted into ordinary [RoutingRule]s** (the core fork has no
 * `ruleSet` support at pin 7b4c3ceb1534, so there is nothing to
 * build them into — conversion at import time is the only faithful
 * port). One ruleset item becomes one rule per domain/ip entry;
 * `process` / `port` / `network` / `protocol` cannot be expressed
 * by a RoutingRule and are dropped, and an item with no domain/ip
 * entries is skipped entirely.
 *
 * `outboundTag` is a built-in tag (`proxy` / `direct` / `block`) or
 * a profile **name**. Damavand has no per-profile routing, so a
 * profile name resolves to `proxy` and is counted in
 * [ImportResult.Imported.profileTargets] so the UI can say so.
 *
 * Merge rules (PattNG's `rulesetsAfterImport`, adapted — Damavand
 * assigns fresh ids, so the collision is by content, not by id):
 * locked rules already stored are never touched; an imported rule
 * whose (name, pattern, action) already exists — locked or not —
 * is skipped, so re-importing the same URL never duplicates.
 */
object RulesetImporter {

    @Serializable
    data class RulesetItem(
        val id: String = "",
        val remarks: String? = null,
        val ip: List<String>? = null,
        val domain: List<String>? = null,
        val process: List<String>? = null,
        val outboundTag: String = "proxy",
        val port: String? = null,
        val network: String? = null,
        val protocol: List<String>? = null,
        val enabled: Boolean = true,
        val locked: Boolean? = false,
    )

    sealed interface ImportResult {
        data class Imported(val added: Int, val profileTargets: Int, val unknownTargets: Int = 0) : ImportResult
        data object Failed : ImportResult
        data object Empty : ImportResult
    }

    private val json = Json { ignoreUnknownKeys = true }

    fun parse(text: String): List<RulesetItem>? {
        return try {
            json.decodeFromString<List<RulesetItem>>(text.trim())
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Convert parsed items to rules. `profileNames` is the set of
     * stored profile names, used only to tell a built-in tag from a
     * profile-name target.
     */
    fun toRules(
        items: List<RulesetItem>,
        profileNames: Set<String>,
    ): Triple<List<RoutingRule>, Int, Int> {
        val out = ArrayList<RoutingRule>()
        var profileTargets = 0
        var unknownTargets = 0
        for (item in items) {
            val entries = (item.domain.orEmpty() + item.ip.orEmpty())
                .map { it.trim() }
                .filter { it.isNotEmpty() }
            if (entries.isEmpty()) continue
            val tag = item.outboundTag.trim()
            val action = when (tag.lowercase()) {
                "proxy", "direct", "block" -> tag.lowercase()
                else -> {
                    // A profile name (or anything else) cannot be a
                    // routing target here — it rides the proxy. A
                    // known profile name is counted so the UI can say
                    // how many rules lost their specific target.
                    // 1.0.20: an UNKNOWN tag (typo, not built-in, not
                    // a known profile) used to be remapped to proxy
                    // silently — count it separately so the user is
                    // told the target was dropped.
                    if (tag.isNotEmpty() && tag in profileNames) profileTargets++
                    else if (tag.isNotEmpty()) unknownTargets++
                    "proxy"
                }
            }
            val name = item.remarks?.trim().orEmpty()
                .ifEmpty { entries.first() }
            for (entry in entries) {
                out.add(
                    RoutingRule(
                        id = "rule-" + UUID.randomUUID().toString(),
                        name = name,
                        pattern = entry,
                        action = action,
                        enabled = item.enabled,
                        locked = item.locked ?: false,
                    )
                )
            }
        }
        return Triple(out, profileTargets, unknownTargets)
    }

    /**
     * Fetch the URL (10 s timeouts, hardened redirect handling via
     * [HttpFetch]) and import it into [store]. Direct first; on
     * failure, and only while the VPN is up with the local HTTP
     * proxy on, retry through the proxy at 127.0.0.1:[proxyPort]
     * (the Xray HTTP inbound on socksPort+1).
     */
    fun fetchAndImport(
        context: Context,
        store: RoutingStore,
        url: String,
        profileNames: Set<String>,
        vpnConnected: Boolean,
        proxyEnabled: Boolean,
        proxyPort: Int,
    ): ImportResult {
        val body = fetchBody(context, url, null)
            ?: if (vpnConnected && proxyEnabled) {
                fetchBody(
                    context, url,
                    Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", proxyPort)),
                )
            } else {
                null
            }
            ?: return ImportResult.Failed
        val items = parse(body) ?: return ImportResult.Failed
        if (items.isEmpty()) return ImportResult.Empty
        val (rules, profileTargets, unknownTargets) = toRules(items, profileNames)
        if (rules.isEmpty()) return ImportResult.Empty
        val added = store.addRules(rules)
        return ImportResult.Imported(added, profileTargets, unknownTargets)
    }

    private fun fetchBody(
        context: Context,
        url: String,
        proxy: Proxy?,
    ): String? {
        return when (
            val outcome = HttpFetch.openConnectionDetailed(
                context, url, 10_000, 10_000, "Damavand", proxy,
            )
        ) {
            is HttpFetch.Outcome.Ok -> try {
                // 1.0.7 (C-20): a ruleset JSON is capped at 10 MB.
                outcome.connection.inputStream.use { HttpFetch.readTextCapped(it, 10 * 1024 * 1024) }
            } catch (_: Exception) {
                null
            } finally {
                outcome.connection.disconnect()
            }
            else -> null
        }
    }
}
