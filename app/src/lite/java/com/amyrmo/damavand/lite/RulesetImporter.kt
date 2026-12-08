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
        // Audit (#60): added == 0 on a re-import is not a fresh
        // import — alreadyPresent tells the UI nothing new arrived.
        // Audit (#20): dropped is how many entries were dropped
        // because no RoutingRule can express them (port/process/
        // network/protocol-only items).
        data class Imported(
            val added: Int,
            val profileTargets: Int,
            val unknownTargets: Int = 0,
            val alreadyPresent: Boolean = false,
            val dropped: Int = 0,
        ) : ImportResult
        data object Failed : ImportResult
        data object Empty : ImportResult
    }

    private val json = Json { ignoreUnknownKeys = true }

    // Audit (#63): parse() is public and unguarded — cap it at
    // 10 MB like the fetch path, or a large string OOMs before
    // parsing fails.
    fun parse(text: String): List<RulesetItem>? {
        if (text.length > 10 * 1024 * 1024) return null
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
    ): Triple<List<RoutingRule>, Int, Int> = toRulesDetailed(items, profileNames).let {
        Triple(it.rules, it.profileTargets, it.unknownTargets)
    }

    data class ToRulesResult(
        val rules: List<RoutingRule>,
        val profileTargets: Int,
        val unknownTargets: Int,
        // Audit (#20): entries dropped because no RoutingRule can
        // express them (port/process/network/protocol-only items).
        val dropped: Int,
    )

    fun toRulesDetailed(
        items: List<RulesetItem>,
        profileNames: Set<String>,
    ): ToRulesResult {
        val out = ArrayList<RoutingRule>()
        var profileTargets = 0
        var unknownTargets = 0
        var dropped = 0
        for (item in items) {
            val entries = (item.domain.orEmpty() + item.ip.orEmpty())
                .map { it.trim() }
                .filter { it.isNotEmpty() }
            // Audit (#19): imported entries are validated like the
            // dialog's — an invalid one is dropped, not persisted.
            val validEntries = entries.filter { isValidRoutingPattern(it) }
            dropped += entries.size - validEntries.size
            if (validEntries.isEmpty()) {
                // Audit (#20): an item with no expressible entries
                // (port-only, process-only, or all-invalid) counts as
                // dropped, not as an empty file.
                if (item.process.orEmpty().isNotEmpty() || item.port != null ||
                    item.network != null || item.protocol.orEmpty().isNotEmpty() ||
                    entries.isNotEmpty()
                ) dropped++
                continue
            }
            val tag = item.outboundTag.trim()
            val action = when (tag.lowercase()) {
                "proxy", "direct", "block" -> tag.lowercase()
                else -> "proxy"
            }
            val name = item.remarks?.trim().orEmpty()
                .ifEmpty { validEntries.first() }
            for (entry in validEntries) {
                // Audit (#18): counters are per RULE, not per item —
                // an item with 50 entries used to count as 1.
                // Audit (#62): an explicitly empty tag is an unknown
                // target too, not a silent remap to proxy.
                when {
                    tag.lowercase() in setOf("proxy", "direct", "block") -> {}
                    tag.isNotEmpty() && tag in profileNames -> profileTargets++
                    else -> unknownTargets++
                }
                out.add(
                    RoutingRule(
                        id = "rule-" + UUID.randomUUID().toString(),
                        name = name,
                        pattern = entry,
                        action = action,
                        enabled = item.enabled,
                        // Audit (#61): a remote ruleset must not plant
                        // rules the user cannot delete or edit — locked
                        // is never imported as true.
                        locked = false,
                    )
                )
            }
        }
        return ToRulesResult(out, profileTargets, unknownTargets, dropped)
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
        // Audit (#21): socksPortNow()+1 can be 65536, which
        // InetSocketAddress rejects — validate before constructing.
        val safeProxyPort = proxyPort.takeIf { it in 1..65535 }
        val body = fetchBody(context, url, null)
            ?: if (vpnConnected && proxyEnabled && safeProxyPort != null) {
                fetchBody(
                    context, url,
                    Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", safeProxyPort)),
                )
            } else {
                null
            }
            ?: return ImportResult.Failed
        val items = parse(body) ?: return ImportResult.Failed
        if (items.isEmpty()) return ImportResult.Empty
        val converted = toRulesDetailed(items, profileNames)
        // Audit (#20): a ruleset whose entries were all dropped is
        // reported as an import with dropped > 0, not as Empty —
        // the user must know the port blocks never landed.
        if (converted.rules.isEmpty()) {
            if (converted.dropped > 0) {
                return ImportResult.Imported(0, 0, converted.unknownTargets, alreadyPresent = false, dropped = converted.dropped)
            }
            return ImportResult.Empty
        }
        val added = store.addRules(converted.rules)
        return ImportResult.Imported(
            added, converted.profileTargets, converted.unknownTargets,
            // Audit (#60): a re-import that dedupes everything.
            alreadyPresent = added == 0,
            dropped = converted.dropped,
        )
    }

    private fun fetchBody(
        context: Context,
        url: String,
        proxy: Proxy?,
    ): String? {
        return when (
            // Audit (#29): an overall deadline for the whole fetch.
            val outcome = HttpFetch.openConnectionDetailed(
                context, url, 10_000, 10_000, "Damavand", proxy,
                deadlineMs = 120_000L,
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
