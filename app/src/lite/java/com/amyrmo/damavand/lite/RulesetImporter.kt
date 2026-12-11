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
 * port). One ruleset item becomes one rule per domain/ip entry.
 *
 * Wave B (item 4): the conversion no longer flattens the item's
 * other fields away — `port` / `network` / `protocol` ride on the
 * generated [RoutingRule]s and are emitted into the DMcore routing
 * rule (see DMcoreConfig.customRuleJson), and `process` is preserved
 * on the rule (DMcore routing has no process condition, so it is
 * stored and shown, not emitted). An item with no domain/ip
 * entries but a port becomes one `port:<port>` rule; an item with
 * neither a domain/ip entry nor a port still cannot become a rule
 * and is counted in [ImportResult.Imported.dropped].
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
        // because no RoutingRule can express them (an item with no
        // domain/ip entry and no port, or an invalid pattern).
        // Wave B (item 4): port/network/protocol/process on an
        // anchored item are preserved now, not dropped.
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
     * Whether scanned text is a ruleset rather than a subscription
     * or a single config link (Wave B, item 4 — QR dispatch in
     * ScannerScreen): raw ruleset JSON (an array), or an http(s) URL
     * whose path ends in .json. Anything else keeps the old
     * add-subscription path.
     */
    fun looksLikeRuleset(value: String): Boolean {
        val text = value.trim()
        if (text.startsWith("[")) return true
        if (!text.startsWith("http://") && !text.startsWith("https://")) return false
        val path = text.substringBefore('?').substringBefore('#')
        return path.substringAfterLast('/').lowercase().endsWith(".json")
    }

    /** A ruleset port is kept only when DMcore can match it — the same shape the dialog validator accepts ("443", "80,443", "8000-8100"). */
    fun sanitizePort(raw: String?): String? {
        val port = raw?.trim().orEmpty()
        if (port.isEmpty()) return null
        return port.takeIf { isValidRoutingPattern("port:$it") }
    }

    /** "tcp", "udp" or "tcp,udp" — anything else (or a mix with junk) collapses to what is usable, or null. */
    fun sanitizeNetwork(raw: String?): String? {
        val parts = raw?.split(',').orEmpty()
            .map { it.trim().lowercase() }
            .filter { it == "tcp" || it == "udp" }
            .distinct()
        if (parts.isEmpty()) return null
        return if ("tcp" in parts && "udp" in parts) "tcp,udp" else parts.first()
    }

    /** DMcore protocol matchers are lowercase names ("http", "tls", "bittorrent"); anything else is dropped. */
    fun sanitizeProtocol(raw: List<String>?): List<String>? {
        val clean = raw.orEmpty()
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() && it.all { c -> c.isLetterOrDigit() || c == '-' } }
            .distinct()
        return clean.ifEmpty { null }
    }

    /** Process names are opaque — trimmed, de-duplicated, kept as-is (stored, never emitted). */
    fun sanitizeProcess(raw: List<String>?): List<String>? {
        val clean = raw.orEmpty().map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        return clean.ifEmpty { null }
    }

    /**
     * Convert parsed items and merge them into [store] — the shared
     * tail of [fetchAndImport] and the raw-text import
     * (LiteViewModel.importRulesetText, used by QR scans).
     */
    fun importItems(
        store: RoutingStore,
        items: List<RulesetItem>,
        profileNames: Set<String>,
    ): ImportResult {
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
        // express them (an item with no domain/ip entry and no port,
        // or an invalid pattern). Wave B (item 4): port/network/
        // protocol/process on an anchored item are preserved now.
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
            // Wave B (item 4): the item's other fields survive the
            // import — an unusable one (bad port shape, junk network)
            // sanitizes to null instead of killing the rule.
            val port = sanitizePort(item.port)
            val network = sanitizeNetwork(item.network)
            val protocol = sanitizeProtocol(item.protocol)
            val process = sanitizeProcess(item.process)
            val tag = item.outboundTag.trim()
            val action = when (tag.lowercase()) {
                "proxy", "direct", "block" -> tag.lowercase()
                else -> "proxy"
            }
            // Audit (#18): counters are per RULE, not per item —
            // an item with 50 entries used to count as 1.
            // Audit (#62): an explicitly empty tag is an unknown
            // target too, not a silent remap to proxy.
            fun countTarget() {
                when {
                    tag.lowercase() in setOf("proxy", "direct", "block") -> {}
                    tag.isNotEmpty() && tag in profileNames -> profileTargets++
                    else -> unknownTargets++
                }
            }
            val name = item.remarks?.trim().orEmpty()
                .ifEmpty { validEntries.firstOrNull() ?: port?.let { "port:$it" }.orEmpty() }
            if (validEntries.isEmpty()) {
                if (port != null) {
                    // Wave B (item 4): a port-only item becomes one
                    // port-anchored rule instead of being dropped.
                    countTarget()
                    out.add(
                        RoutingRule(
                            id = "rule-" + UUID.randomUUID().toString(),
                            name = name,
                            pattern = "port:$port",
                            action = action,
                            enabled = item.enabled,
                            // Audit (#61): a remote ruleset must not plant
                            // rules the user cannot delete or edit — locked
                            // is never imported as true.
                            locked = false,
                            port = port,
                            network = network,
                            protocol = protocol,
                            process = process,
                        )
                    )
                    continue
                }
                // Audit (#20): an item with no expressible entries
                // (process-only, network-only, or all-invalid) counts as
                // dropped, not as an empty file.
                if (item.process.orEmpty().isNotEmpty() || item.port != null ||
                    item.network != null || item.protocol.orEmpty().isNotEmpty() ||
                    entries.isNotEmpty()
                ) dropped++
                continue
            }
            for (entry in validEntries) {
                countTarget()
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
                        port = port,
                        network = network,
                        protocol = protocol,
                        process = process,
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
     * (the DMcore HTTP inbound on socksPort+1).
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
        return importItems(store, items, profileNames)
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
