package com.amyrmo.damavand.lite

import android.content.Context
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

/**
 * Routing + per-app proxy + per-server usage, stored as plain JSON
 * files (3.1.0, PattNG). Same quiet pattern as ProfileRepository:
 * a read failure returns the default, a write failure is swallowed.
 */
/**
 * Whether a routing-rule pattern is usable (1.0.20, audit): a bare
 * domain / IP, or one of the DMcore rule prefixes with a non-empty
 * value. Anything else (an unknown `foo:` prefix, whitespace, an
 * uncompilable `regexp:`) never reaches the config — the dialog
 * rejects it instead of saving a rule that matches nothing.
 */
fun isValidRoutingPattern(raw: String): Boolean {
    val pattern = raw.trim()
    if (pattern.isEmpty() || pattern.any { it.isWhitespace() }) return false
    val colon = pattern.indexOf(':')
    if (colon < 0) {
        // Audit (#16): a bare pattern must be a real domain or IP —
        // '.', '..', '999.999.999.999' and '1..2' all passed before.
        if (pattern.all { it.isDigit() || it == '.' }) return isValidIpv4(pattern)
        if (!pattern.all { it.isLetterOrDigit() || it in ".-*_" }) return false
        if (!pattern.contains('.')) return false
        if (pattern.startsWith('.') || pattern.endsWith('.') || ".." in pattern) return false
        return pattern.split('.').all { label ->
            label.isNotEmpty() && label.length <= 63 &&
                label.all { it.isLetterOrDigit() || it == '-' || it == '*' } &&
                !label.startsWith('-') && !label.endsWith('-')
        }
    }
    val prefix = pattern.substring(0, colon)
    val rest = pattern.substring(colon + 1)
    if (rest.isEmpty()) return false
    // Audit-1029 (m23): the prefix match is case-sensitive on
    // purpose — an uppercase GEOSITE:/GEOIP: prefix is a dead rule
    // (the core strips only the lowercase spelling), so it is
    // rejected here instead of saved.
    if (prefix !in setOf(
            "domain", "full", "domain-keyword", "domain-suffix",
            "geosite", "geoip", "ip", "ext", "ext-ip", "ext-domain",
            "ext-site", "regexp", "port", "source"
        )
    ) return false
    return when (prefix) {
        // Audit (#16): the prefixed branch accepted any non-empty
        // rest, so port:abc / ip:999.999.999.999 / domain:!!! were
        // emitted as domain rules that can never match.
        "domain", "full" -> isValidRoutingPattern(rest)
        "domain-keyword", "domain-suffix" -> rest.all { it.isLetterOrDigit() || it in ".-*_" } &&
            rest.isNotEmpty() && !rest.startsWith('.') && !rest.endsWith('.') && ".." !in rest
        "geosite", "geoip" -> rest.all { it.isLetterOrDigit() || it in "-_" } && rest.isNotEmpty()
        "ip" -> isValidIpv4(rest) || isValidCidr(rest)
        "port" -> rest.split(',').all { part ->
            val range = part.split('-')
            when (range.size) {
                1 -> range[0].toIntOrNull() in 1..65535
                2 -> range[0].toIntOrNull() in 1..65535 &&
                    range[1].toIntOrNull() in 1..65535 &&
                    (range[0].toInt() <= range[1].toInt())
                else -> false
            }
        }
        "source" -> isValidIpv4(rest) || isValidCidr(rest)
        // Audit-1029 (M23): the old branch accepted exactly the
        // form the parser rejects (ext:geosite.dat, no colon) and
        // rejected the valid one (ext:geosite.dat:cn). An external
        // reference must be file:code — the file, then the code
        // (which may carry @attribute filters, as geosite: does).
        "ext", "ext-ip", "ext-domain", "ext-site" -> {
            val parts = rest.split(':')
            parts.size == 2 && parts[0].isNotEmpty() &&
                parts[0].all { it.isLetterOrDigit() || it in ".-_" } &&
                isValidGeoCode(parts[1])
        }
        // The core uses Go RE2, not Java Regex: reject lookahead,
        // lookbehind and backreferences at validation time, or a
        // Java-valid pattern fails at core start.
        "regexp" -> runCatching { Regex(rest); true }.getOrDefault(false) &&
            !Regex("\\(\\?<?[=!]|\\[1-9]").containsMatchIn(rest)
        else -> false
    }
}

/** Audit-1029 (M23): a geodata code, with optional @attribute filters (as the parser accepts). */
private fun isValidGeoCode(value: String): Boolean {
    if (value.isEmpty()) return false
    return value.split('@').all { part ->
        part.isNotEmpty() && part.all { it.isLetterOrDigit() || it in "-_" }
    }
}

private fun isValidIpv4(value: String): Boolean {
    val parts = value.split('.')
    if (parts.size != 4) return false
    return parts.all { it.toIntOrNull() in 0..255 && it == it.toInt().toString() }
}

private fun isValidCidr(value: String): Boolean {
    val parts = value.split('/')
    if (parts.size != 2) return false
    val prefix = parts[1].toIntOrNull() ?: return false
    return isValidIpv4(parts[0]) && prefix in 0..32
}

class RoutingStore(private val context: Context) {

    private val json = Json { ignoreUnknownKeys = true }
    private val routingFile: File get() = File(context.filesDir, "routing.json")
    private val perAppFile: File get() = File(context.filesDir, "perapp.json")
    private val usageFile: File get() = File(context.filesDir, "usage.json")

    // 1.0.1.18 (M10): one lock for every read-modify-write, and
    // temp + rename writes — the poller records usage every 10 s
    // while the UI toggles packages or edits rules, and a torn file
    // used to load as the empty default and then be saved empty,
    // wiping the rules / per-app list / usage history for good.
    // 1.0.4 (C-1): the lock is process-wide now, not per-instance —
    // the ViewModel, the service's usage poller and the UI each build
    // their own RoutingStore, so per-instance locks never excluded
    // each other and a rule / per-app list / usage history could be
    // silently overwritten with a stale copy.
    // 1.0.16 (audit DATA-2): this file used to have its OWN lock
    // object, so BackupManager's restore (which holds
    // ProfileRepository.FILE_LOCK while swapping routing.json /
    // perapp.json / usage.json) never excluded the usage poller or
    // a rule edit — a restore mid-session could be silently
    // overwritten with pre-restore data. One shared lock now.
    private val fileLock: Any get() = ProfileRepository.FILE_LOCK

    /** Atomic write (same pattern as ProfileRepository): never truncate the live file. */
    private fun atomicWrite(file: File, text: String) {
        synchronized(fileLock) {
            try {
                val tmp = File(file.parent, file.name + ".tmp")
                tmp.writeText(text)
                if (!tmp.renameTo(file)) {
                    val tmp2 = File(file.parent, file.name + ".tmp2")
                    tmp.copyTo(tmp2, overwrite = true)
                    if (!tmp2.renameTo(file)) {
                        tmp.delete()
                        tmp2.delete()
                    } else {
                        tmp.delete()
                    }
                }
            } catch (_: Exception) {
                runCatching { File(file.parent, file.name + ".tmp").delete() }
                runCatching { File(file.parent, file.name + ".tmp2").delete() }
            }
        }
    }

    // ---- routing ----

    fun loadRouting(): RoutingConfig {
        return try {
            if (!routingFile.exists()) return RoutingConfig()
            json.decodeFromString<RoutingConfig>(routingFile.readText())
        } catch (_: Exception) {
            preserveCorrupt(routingFile)
            RoutingConfig()
        }
    }

    fun saveRouting(config: RoutingConfig): Boolean {
        if (isCorrupt(routingFile)) return false
        return try {
            atomicWrite(routingFile, json.encodeToString(config))
            true
        } catch (_: Exception) {
            false
        }
    }

    // Audit (#56): only the documented modes are stored; a bad
    // value from a crafted backup used to persist silently.
    fun setRoutingMode(mode: String): Boolean {
        if (mode !in setOf("global", "bypass_lan", "bypass_ir", "bypass_lan_ir", "custom")) return false
        synchronized(fileLock) {
            return saveRouting(loadRouting().copy(mode = mode))
        }
    }

    // Audit (#17): addRule validates the pattern/action and the id,
    // and update/delete on an unknown id report failure instead of
    // silently rewriting an unchanged file.
    fun addRule(rule: RoutingRule): Boolean {
        if (rule.id.isBlank() || rule.pattern.isBlank() ||
            !isValidRoutingPattern(rule.pattern) ||
            rule.action !in setOf("proxy", "direct", "block") ||
            // Wave B item 5: only a known network scope is stored —
            // a crafted backup with network "3g" must not persist.
            rule.networkType !in NetworkType.ALL
        ) return false
        synchronized(fileLock) {
            val config = loadRouting()
            if (config.rules.any { it.id == rule.id }) return false
            return saveRouting(config.copy(rules = config.rules + rule))
        }
    }

    fun updateRule(updated: RoutingRule): Boolean {
        if (updated.pattern.isBlank() || !isValidRoutingPattern(updated.pattern) ||
            updated.action !in setOf("proxy", "direct", "block") ||
            updated.networkType !in NetworkType.ALL
        ) return false
        synchronized(fileLock) {
            val config = loadRouting()
            if (config.rules.none { it.id == updated.id }) return false
            return saveRouting(config.copy(rules = config.rules.map { if (it.id == updated.id) updated else it }))
        }
    }

    fun deleteRule(id: String): Boolean {
        synchronized(fileLock) {
            val config = loadRouting()
            if (config.rules.none { it.id == id }) return false
            return saveRouting(config.copy(rules = config.rules.filter { it.id != id }))
        }
    }

    /**
     * Move the rule with [fromId] to the position of the rule with
     * [toId] (1.0.6, drag reorder): the local list order in the UI
     * is the source of truth while dragging; this persists the drop.
     */
    fun moveRule(fromId: String, toId: String) {
        synchronized(fileLock) {
            val config = loadRouting()
            val list = config.rules.toMutableList()
            val from = list.indexOfFirst { it.id == fromId }
            val to = list.indexOfFirst { it.id == toId }
            if (from < 0 || to < 0 || from == to) return
            val rule = list.removeAt(from)
            // Audit (#54): after removeAt the target index IS the
            // drop position — inserting at to - 1 made an adjacent
            // downward drag (to == from + 1) a no-op.
            list.add(to, rule)
            saveRouting(config.copy(rules = list))
        }
    }

    /**
     * Move the rule with [fromId] to the end of the list (audit
     * UI #65): moveRule inserts BEFORE a target, so it cannot
     * express a drag onto the very last slot — the UI calls this
     * when the dragged row has no following rule. No-op when the
     * rule is already last or unknown.
     */
    fun moveRuleToEnd(fromId: String) {
        synchronized(fileLock) {
            val config = loadRouting()
            val list = config.rules.toMutableList()
            val from = list.indexOfFirst { it.id == fromId }
            if (from < 0 || from == list.lastIndex) return
            val rule = list.removeAt(from)
            list.add(rule)
            saveRouting(config.copy(rules = list))
        }
    }

    /**
     * Dedupe key for a routing pattern (audit UI #210): domains
     * match case-insensitively, so `Example.com` and `example.com`
     * are the same rule. `regexp:` patterns keep their case —
     * case changes what the regex matches.
     */
    private fun dedupePattern(pattern: String): String =
        if (pattern.startsWith("regexp:")) pattern else pattern.lowercase()

    /**
     * Dedupe key for a routing rule (audit UI #210): domains
     * match case-insensitively, so `Example.com` and `example.com`
     * are the same rule. `regexp:` patterns keep their case —
     * case changes what the regex matches. Wave B (item 4): the
     * preserved ruleset fields (port / network / protocol /
     * process) are part of the key — the same pattern on another
     * port is a different rule, not a duplicate.
     */
    private fun dedupeKey(rule: RoutingRule): List<Any?> = listOf(
        rule.name,
        dedupePattern(rule.pattern),
        rule.action,
        rule.port,
        rule.network,
        rule.protocol,
        rule.process,
    )

    /**
     * Append rules from a ruleset import (1.0.6, PattNG P76):
     * locked rules already stored are never touched, and a rule
     * whose (name, pattern, action, port, network, protocol,
     * process) already exists is skipped, so re-importing the same
     * URL never duplicates. Returns how many were actually added.
     */
    fun addRules(rules: List<RoutingRule>): Int {
        synchronized(fileLock) {
            val config = loadRouting()
            // Audit (#53 + UI #210): dedupe by ID too — two rules
            // with the same id but different triples, or the same
            // pattern+action under a different name, both used to be
            // kept. The pattern is compared case-insensitively
            // (domains match case-insensitively), except for regexp:
            // patterns, where case changes the match.
            val existing = config.rules.map { dedupeKey(it) }.toSet()
            val existingIds = config.rules.map { it.id }.toSet()
            // Audit (#17/#19): only valid rules are persisted.
            val fresh = rules
                .filter { it.id.isNotBlank() && it.id !in existingIds }
                .distinctBy { it.id }
                .filter { dedupeKey(it) !in existing }
                .distinctBy { dedupeKey(it) }
                .filter { it.pattern.isNotBlank() && isValidRoutingPattern(it.pattern) &&
                    it.action in setOf("proxy", "direct", "block") &&
                    it.networkType in NetworkType.ALL }
            if (fresh.isEmpty()) return 0
            saveRouting(config.copy(rules = config.rules + fresh))
            return fresh.size
        }
    }

    // ---- per-app proxy ----

    fun loadPerApp(): PerAppConfig {
        return try {
            if (!perAppFile.exists()) return PerAppConfig()
            json.decodeFromString<PerAppConfig>(perAppFile.readText())
        } catch (_: Exception) {
            preserveCorrupt(perAppFile)
            PerAppConfig()
        }
    }

    fun savePerApp(config: PerAppConfig): Boolean {
        if (isCorrupt(perAppFile)) return false
        return try {
            atomicWrite(perAppFile, json.encodeToString(config))
            true
        } catch (_: Exception) {
            false
        }
    }

    // Audit (#56): only the documented per-app modes are stored.
    fun setPerAppMode(mode: String): Boolean {
        if (mode !in setOf("off", "bypass", "allow_only")) return false
        synchronized(fileLock) {
            return savePerApp(loadPerApp().copy(mode = mode))
        }
    }

    // Audit (#59): a blank package name polluted the per-app list.
    fun togglePerAppPackage(packageName: String): Boolean {
        if (packageName.isBlank()) return false
        synchronized(fileLock) {
            val config = loadPerApp()
            val pkgs = config.packages.toMutableSet()
            if (packageName in pkgs) pkgs.remove(packageName) else pkgs.add(packageName)
            return savePerApp(config.copy(packages = pkgs))
        }
    }

    /** Replace the whole per-app package set (1.0.5: bulk actions). */
    fun setPerAppPackages(packages: Set<String>): Boolean {
        synchronized(fileLock) {
            return savePerApp(loadPerApp().copy(packages = packages.filter { it.isNotBlank() }.toSet()))
        }
    }

    // ---- per-server usage (bytes per profile id, bucketed by local day) ----
    //
    // 3.2.29: usage is stored per day ("yyyy-MM-dd" -> profileId -> bytes)
    // so the Stats tab can show Today / This week / This month. NOTHING
    // older than 30 days is kept: every load and every record prunes day
    // keys older than today-29 (30 days kept, inclusive). The old flat
    // format (profileId -> all-time bytes) is migrated once into today's
    // bucket, so existing totals are not lost — they age out after 30 days.

    companion object {
        const val USAGE_RETENTION_DAYS = 30
        // 1.0.16 (audit DATA-2): the lock lives in ProfileRepository
        // now — see fileLock above. (The separate object that used
        // to sit here never excluded the restore path.)
    }

    /**
     * 1.0.4 (C-4): same rule as ProfileRepository — a corrupt file is
     * preserved under a .corrupt-<time> name instead of silently
     * returning the default, or the next save wipes the data for good.
     */
    // Audit (#2 shape): a corrupt routing/per-app/usage file loads
    // as the empty default and the next save would wipe it — mark
    // the file corrupt and refuse saves until it is replaced.
    private val corruptFiles =
        java.util.Collections.synchronizedSet(mutableSetOf<String>())

    private fun isCorrupt(file: File): Boolean = file.name in corruptFiles

    private fun preserveCorrupt(file: File) {
        corruptFiles += file.name
        runCatching {
            // Audit (#57): nanoTime in the name — two corrupt loads
            // in the same millisecond overwrote each other's snapshot.
            val bad = File(
                file.parent,
                file.name + ".corrupt-" + System.currentTimeMillis() +
                    "-" + System.nanoTime(),
            )
            file.renameTo(bad)
        }
    }

    private fun todayKey(): String = java.time.LocalDate.now().toString()

    private fun pruneDays(days: Map<String, Map<String, Long>>): Map<String, Map<String, Long>> {
        val today = java.time.LocalDate.now()
        val cutoff = today.minusDays((USAGE_RETENTION_DAYS - 1).toLong())
        // Audit (#58): lexicographic compare kept malformed keys
        // ('tomorrow', '2026-13-99' sort after any cutoff) and
        // future-dated keys forever — parse and bound both ends.
        return days.filterKeys { key ->
            val date = runCatching { java.time.LocalDate.parse(key) }.getOrNull() ?: return@filterKeys false
            date in cutoff..today
        }
    }

    // Audit (#55): a failed usage write is no longer swallowed —
    // callers get false instead of a silent revert.
    private fun saveUsageDays(days: Map<String, Map<String, Long>>): Boolean {
        if (isCorrupt(usageFile)) return false
        return try {
            atomicWrite(usageFile, json.encodeToString(days))
            true
        } catch (_: Exception) {
            false
        }
    }

    fun loadUsageDays(): Map<String, Map<String, Long>> {
        // 1.0.20: the prune/migration save below used to run outside
        // fileLock and could overwrite a just-recorded increment.
        return synchronized(fileLock) { loadUsageDaysLocked() }
    }

    private fun loadUsageDaysLocked(): Map<String, Map<String, Long>> {
        return try {
            if (!usageFile.exists()) return emptyMap()
            val text = usageFile.readText()
            val days: Map<String, Map<String, Long>> = try {
                json.decodeFromString(text)
            } catch (_: Exception) {
                // Old flat format (3.2.28 and earlier): profileId -> all-time
                // bytes. Migrate once into today's bucket — and SAVE it
                // (1.0.1.2, #74): the old code returned the migration
                // in memory only, so every load re-dated the all-time
                // totals to THAT day.
                val flat: Map<String, Long> = json.decodeFromString(text)
                if (flat.isEmpty()) return emptyMap()
                val migrated = mapOf(todayKey() to flat)
                saveUsageDays(migrated)
                migrated
            }
            val pruned = pruneDays(days)
            if (pruned.size != days.size) saveUsageDays(pruned)
            pruned
        } catch (_: Exception) {
            // 1.0.4 (C-4): a corrupt usage file used to read as empty
            // and the next recordUsage saved the empty map, wiping the
            // 30-day history. Preserve the bytes instead.
            preserveCorrupt(usageFile)
            emptyMap()
        }
    }

    fun recordUsage(profileId: String, bytes: Long) {
        if (profileId.isBlank() || bytes <= 0) return
        synchronized(fileLock) {
            try {
                val days = loadUsageDays().toMutableMap()
                val today = (days[todayKey()] ?: emptyMap()).toMutableMap()
                today[profileId] = (today[profileId] ?: 0L) + bytes
                days[todayKey()] = today
                saveUsageDays(pruneDays(days))
            } catch (_: Exception) {
            }
        }
    }

    /** 3.2.30: wipe ALL recorded usage (the Stats reset button). */
    // Audit (#59): a failed reset used to report success in the UI.
    fun clearUsage(): Boolean {
        synchronized(fileLock) {
            return try {
                if (!usageFile.exists()) true else usageFile.delete()
            } catch (_: Exception) {
                false
            }
        }
    }
}
