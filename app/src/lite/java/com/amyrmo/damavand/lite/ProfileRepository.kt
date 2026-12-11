package com.amyrmo.damavand.lite

import android.content.Context
import android.util.Base64
import com.amyrmo.damavand.lite.aether.AetherFmt
import com.amyrmo.damavand.lite.aether.AetherSettings
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.json.JSONObject
import java.io.File

/**
 * Profiles + subscriptions, stored as plain JSON files.
 *
 * Subscriptions are NEVER shown as a browsable list (Khazar rule carried
 * over): they are imported, their profiles appear in the Servers tab, and
 * that is all the user ever sees of them.
 */
class ProfileRepository(private val context: Context) {

    private val json = Json { ignoreUnknownKeys = true }
    private val profilesFile: File get() = File(context.filesDir, "profiles.json")
    private val subscriptionsFile: File get() = File(context.filesDir, "subscriptions.json")
    private val chainsFile: File get() = File(context.filesDir, "chains.json")
    private val deletedLinksFile: File get() = File(context.filesDir, "deleted-links.json")

    /**
     * 3.1.1 — the ping-wipe race: test-all ran one updatePing per
     * profile IN PARALLEL, each a load → modify → save on profiles.json
     * with a plain writeText. A load landing mid-write saw a truncated
     * file, decoded to [], and saved [] — every config gone. So:
     * (a) every read-modify-write runs under [fileLock], and
     * (b) every write is atomic (temp file + rename), so a reader
     * never sees a torn file. synchronized() is reentrant, so nested
     * calls (deleteProfile → markDeleted → pruneChains) are safe.
     */
    private val fileLock: Any get() = FILE_LOCK

    companion object {
        /**
         * ONE lock for the whole process. It used to be a per-instance
         * field, but the ViewModel, SubRefreshWorker, the share/deep-link
         * activity, the tile, Tasker and the service each create their
         * own ProfileRepository — so a background subscription refresh
         * and a test-all ping save did not exclude each other, and both
         * wrote the SAME "<file>.tmp" at once (torn JSON -> load() == []
         * -> the next save wipes every profile).
         */
        internal val FILE_LOCK = Any()
    }

    /**
     * 1.0.4 (C-4): a file that exists but does not parse is CORRUPT,
     * not missing — preserve its bytes under a .corrupt-<time> name
     * instead of silently returning the default. Without this the
     * next read-modify-write save overwrote every profile with the
     * default, and the data was gone for good.
     */
    // Audit (#2): a corrupt file loads as empty, and every caller
    // then read-modify-writes that empty list over the good data.
    // A file that failed to parse is marked corrupt and its save
    // functions refuse to write until the data is replaced (a backup
    // import clears the mark) — the .corrupt-* bytes survive instead
    // of being overwritten by an empty list. There is still no UI
    // restore path for the preserved bytes (see report).
    private val corruptFiles =
        java.util.Collections.synchronizedSet(mutableSetOf<String>())

    fun clearCorruptFlags() {
        corruptFiles.clear()
    }

    private fun isCorrupt(file: File): Boolean = file.name in corruptFiles

    private fun preserveCorrupt(file: File) {
        corruptFiles += file.name
        runCatching {
            // Audit: nanoTime in the name — two corrupt loads in the
            // same millisecond used to overwrite each other's snapshot.
            val bad = File(
                file.parent,
                file.name + ".corrupt-" + System.currentTimeMillis() +
                    "-" + System.nanoTime(),
            )
            file.renameTo(bad)
        }
    }

    /** Write [text] to [file] atomically via temp + rename. */
    private fun atomicWrite(file: File, text: String) {
        synchronized(fileLock) {
            try {
                val tmp = File(file.parent, file.name + ".tmp")
                tmp.writeText(text)
                if (!tmp.renameTo(file)) {
                    // Same-directory rename failed (rare): try via a
                    // second temp. NEVER writeText the live file — a
                    // failure part-way would truncate it (1.0.1.18, L1).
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
                // Keep the old file: a failed save must never destroy
                // the last good profiles/subscriptions/chains.
                runCatching { File(file.parent, file.name + ".tmp").delete() }
                runCatching { File(file.parent, file.name + ".tmp2").delete() }
            }
            Unit
        }
    }

    // ---- profiles ----

    fun loadProfiles(): List<Profile> {
        return try {
            if (!profilesFile.exists()) return emptyList()
            val profiles = json.decodeFromString<List<Profile>>(profilesFile.readText())
            migrateProfileLinks(profiles)
        } catch (_: Exception) {
            // 1.0.4 (C-4): corrupt, not missing — keep the bytes.
            preserveCorrupt(profilesFile)
            emptyList()
        }
    }

    /**
     * 1.0.11 (ZedSecure, id linkage): one-time migration of the
     * profile linkage key from the subscription URL to the
     * subscription id. A profile whose [Profile.subscriptionId] is
     * still blank but whose deprecated [Profile.subscriptionUrl] is
     * set gets the id of the subscription with that URL (a
     * `group://<id>` URL resolves to that group's id); an orphan
     * (its subscription is gone) becomes Manual (`""`) — visible,
     * not lost. The deprecated URL is cleared on save. Runs only
     * while any profile still carries a URL, so after the first
     * migration this is a no-op scan.
     */
    private fun migrateProfileLinks(profiles: List<Profile>): List<Profile> {
        if (profiles.none { it.subscriptionUrl.isNotBlank() }) return profiles
        val urlToId = loadSubscriptions().associate { it.url to it.id }
        // Audit (#32): loadSubscriptions() above may itself have
        // re-pointed profiles on disk (subscription dedupe) — re-read
        // the file so this migration does not overwrite that save.
        val current = try {
            json.decodeFromString<List<Profile>>(profilesFile.readText())
        } catch (_: Exception) {
            profiles
        }
        var changed = false
        val migrated = current.map { p ->
            if (p.subscriptionUrl.isBlank()) return@map p
            changed = true
            // Audit (#7): the lookup key must be NORMALISED like the
            // map keys — a GitHub blob URL (or any rewritten form)
            // found no match and orphaned the profile to Manual.
            // A group://<id> URL resolves to that group's id.
            val targetId = urlToId[normalizeSubUrl(p.subscriptionUrl)]
                ?: urlToId[p.subscriptionUrl]
                ?: if (p.subscriptionUrl.startsWith("group://")) {
                    p.subscriptionUrl.substringAfter("group://")
                } else ""
            p.copy(
                subscriptionId = targetId,
                subscriptionUrl = "",
            )
        }
        if (changed) {
            synchronized(fileLock) { saveProfiles(migrated) }
        }
        return migrated
    }

    fun saveProfiles(profiles: List<Profile>) {
        if (isCorrupt(profilesFile)) return
        try {
            atomicWrite(profilesFile, json.encodeToString(profiles))
        } catch (_: Exception) {
        }
    }

    fun selectedProfile(selectedId: String?): Profile? {
        val profiles = loadProfiles()
        if (profiles.isEmpty()) return null
        // 1.0.4 (C-3): a missing id used to silently return the FIRST
        // profile, so the app connected to a server the user never
        // picked (e.g. after that profile was deleted). No profile is
        // better than the wrong one — callers must handle null.
        return profiles.firstOrNull { it.id == selectedId }
    }

    fun updateProfile(updated: Profile) {
        synchronized(fileLock) {
            val profiles = loadProfiles().map { if (it.id == updated.id) updated else it }
            saveProfiles(profiles)
        }
    }

    /**
     * Load, transform and save the profile list as ONE step under the
     * process-wide lock (3.2.16, #53): the old load-then-save pairs in
     * the ViewModel let a subscription refresh or a ping save landing
     * in between be overwritten. Same shape as updateProfile.
     */
    fun updateProfiles(transform: (List<Profile>) -> List<Profile>) {
        synchronized(fileLock) {
            saveProfiles(transform(loadProfiles()))
        }
    }

    fun updatePing(profileId: String, pingMs: Long) {
        synchronized(fileLock) {
            val now = System.currentTimeMillis()
            val profiles = loadProfiles().map {
                if (it.id == profileId) it.copy(lastPingMs = pingMs, lastTestedAt = now) else it
            }
            saveProfiles(profiles)
        }
    }

    /**
     * 3.1.1 — test-all's batched ping save: ONE load, apply every
     * result, ONE save. No per-profile file rewrite, no race at all.
     */
    fun updatePings(pings: Map<String, Long>) {
        if (pings.isEmpty()) return
        synchronized(fileLock) {
            val now = System.currentTimeMillis()
            val profiles = loadProfiles().map {
                val ping = pings[it.id]
                if (ping != null) it.copy(lastPingMs = ping, lastTestedAt = now) else it
            }
            saveProfiles(profiles)
        }
    }

    /**
     * Wave B item 6 — batched country-code save, same shape as
     * [updatePings]: ONE load, apply every measured exit country,
     * ONE save. Only well-formed uppercase 2-letter codes land; a
     * blank or malformed value never clears a known country.
     */
    fun updateProfileCountries(countries: Map<String, String>) {
        if (countries.isEmpty()) return
        synchronized(fileLock) {
            val profiles = loadProfiles().map {
                val code = countries[it.id]?.trim()?.uppercase()
                    ?.takeIf { c -> c.length == 2 && c.all { ch -> ch.isLetter() } }
                if (code != null && code != it.countryCode) it.copy(countryCode = code) else it
            }
            saveProfiles(profiles)
        }
    }

    /**
     * Delete one profile for good: it leaves the list, its link goes on
     * the deleted-links blocklist (so a subscription refresh does NOT
     * resurrect it), and every chain loses it as a member.
     */
    fun deleteProfile(id: String) {
        synchronized(fileLock) {
            val profiles = loadProfiles()
            val profile = profiles.firstOrNull { it.id == id } ?: return
            val remaining = profiles.filter { it.id != id }
            // Audit-1027 (#276): an Aether profile names its exit
            // node by display name — clear it when that profile is
            // deleted, or the Aether config build aborts on the
            // dangling name and the profile can never connect.
            val cleared = remaining.map { pr ->
                if (!pr.isAether) pr else {
                    val settings = AetherSettings.fromJson(pr.aetherJson)
                    if (settings.exitNode?.trim() == profile.name) {
                        pr.copy(aetherJson = AetherSettings.toJson(settings.copy(exitNode = null)))
                    } else pr
                }
            }
            saveProfiles(cleared)
            // 1.0.4 (C-5): a duplicate shares the original's link — only
            // block the link when NO profile with it is left, or
            // deleting the copy deletes the original on the next refresh.
            if (remaining.none { it.link == profile.link }) {
                markDeleted(profile.link)
            }
            pruneChains(id)
        }
        // Audit (#9): the selection / Auto last-pick pointed at the
        // deleted id — clear them now that the file lock is released.
        clearStaleSelection(setOf(id))
    }

    /**
     * 1.0.20: Profile ids are 32-bit link hashCodes, so two different
     * links can share one id and merge downstream (selection, chains,
     * refresh dedupe). Never hand out a colliding id: when the hash
     * id is already taken by a different link, suffix it.
     */
    private fun freshIdFor(link: String, existing: List<Profile>): String {
        val base = Profile.idFor(link)
        if (existing.none { it.id == base && it.link != link }) return base
        var n = 2
        while (existing.any { it.id == "$base-$n" }) n++
        return "$base-$n"
    }

    /**
     * Audit (#8): link lookup must prefer the CANONICAL profile
     * (id == idFor(link)) and otherwise the first one — associateBy
     * kept the LAST, so a user duplicate (appended later) won and
     * its blank ping / renamed name overwrote the canonical's.
     */
    private fun canonicalByLink(profiles: List<Profile>): Map<String, Profile> {
        val out = LinkedHashMap<String, Profile>()
        for (pr in profiles) {
            val cur = out[pr.link]
            if (cur == null || cur.id != Profile.idFor(pr.link)) out[pr.link] = pr
        }
        return out
    }

    /** Audit (#5): a collision-free id within one import batch. */
    private fun batchId(link: String, seen: MutableMap<String, String>): String {
        val base = Profile.idFor(link)
        var id = base
        var n = 2
        while (seen[id] != null && seen[id] != link) {
            id = "$base-$n"
            n++
        }
        seen[id] = link
        return id
    }

    /**
     * Audit (#9): after profiles vanish (delete, subscription
     * removal, replace-merge), clear a selection / Auto last-pick
     * that pointed at them, or the stored id is dead.
     */
    private fun clearStaleSelection(removedIds: Set<String>) {
        if (removedIds.isEmpty()) return
        kotlinx.coroutines.runBlocking {
            try {
                val store = SettingsStore(context)
                if (store.selectedProfileIdNow() in removedIds) {
                    store.setSelectedProfileId(null)
                }
                store.removeAutoLastPickValues(removedIds)
            } catch (_: Exception) {
            }
        }
    }

    /**
     * Audit-1029 (M19): the exit-node re-point/clear pass the
     * manual delete/rename/link-edit paths already do, for a
     * refresh merge — [oldById] is the pre-merge list by id,
     * [merged] the post-merge one. A profile the panel renamed
     * (same id, new name) re-points every Aether profile naming
     * the old name; a profile the panel removed clears the
     * exitNode of Aether profiles naming it — unless another
     * surviving profile still carries that name, in which case
     * the name still resolves and nothing is touched.
     */
    private fun repointExitNodes(
        merged: List<Profile>,
        oldById: Map<String, Profile>,
    ): List<Profile> {
        val newById = merged.associateBy { it.id }
        val renames = oldById.mapNotNull { (id, old) ->
            val new = newById[id]
            if (new != null && new.name != old.name) old.name to new.name else null
        }.toMap()
        if (renames.isEmpty()) {
            val removedNames = oldById.filterKeys { it !in newById }.values.map { it.name }.toSet()
            if (removedNames.isEmpty()) return merged
        }
        val removedNames = oldById.filterKeys { it !in newById }.values.map { it.name }.toSet()
        val survivingNames = merged.filter { !it.isAether }.map { it.name }.toSet()
        return merged.map { pr ->
            if (!pr.isAether) return@map pr
            val settings = AetherSettings.fromJson(pr.aetherJson)
            val exit = settings.exitNode?.trim().orEmpty()
            if (exit.isEmpty()) return@map pr
            val renamedTo = renames[exit]
            when {
                renamedTo != null -> pr.copy(
                    aetherJson = AetherSettings.toJson(settings.copy(exitNode = renamedTo)),
                )
                exit in removedNames && exit !in survivingNames -> pr.copy(
                    aetherJson = AetherSettings.toJson(settings.copy(exitNode = null)),
                )
                else -> pr
            }
        }
    }

    /** A copy of [profile] with a fresh id and a localized «copy» suffix in its name. */
    fun duplicateProfile(profile: Profile): Profile {
        synchronized(fileLock) {
            // Audit (#33): a time-hex id collided on a double-tap
            // within one millisecond — a random suffix, checked.
            val existingIds = loadProfiles().map { it.id }.toHashSet()
            var copyId = Profile.idFor(profile.link) + "-c" +
                java.util.UUID.randomUUID().toString().replace("-", "").take(8)
            while (copyId in existingIds) {
                copyId = Profile.idFor(profile.link) + "-c" +
                    java.util.UUID.randomUUID().toString().replace("-", "").take(8)
            }
            val copy = profile.copy(
                id = copyId,
                name = profile.name + context.getString(R.string.profile_copy_suffix),
            )
            saveProfiles(loadProfiles() + copy)
            return copy
        }
    }

    /** Rename a profile (its link is untouched). */
    fun renameProfile(id: String, name: String) {
        synchronized(fileLock) {
            val profiles = loadProfiles()
            val old = profiles.firstOrNull { it.id == id } ?: return
            val newName = name.trim().ifEmpty { old.name }
            // Audit-1027 (#276): an Aether profile names its exit
            // node by display name — re-point it to the new name,
            // or the Aether config build aborts on the dangling
            // old name and the profile can never connect.
            val renamed = profiles.map {
                when {
                    it.id == id -> it.copy(name = newName, userRenamed = true)
                    it.isAether -> {
                        val settings = AetherSettings.fromJson(it.aetherJson)
                        if (settings.exitNode?.trim() == old.name) {
                            it.copy(aetherJson = AetherSettings.toJson(settings.copy(exitNode = newName)))
                        } else it
                    }
                    else -> it
                }
            }
            saveProfiles(renamed)
        }
    }

    /**
     * Replace a profile's link: re-parse the new link and update the
     * protocol/address/port from it. Returns false when the new link
     * does not parse.
     */
    fun updateProfileLink(id: String, newLink: String): Boolean {
        val parsed = DMcoreConfig.parse(newLink.trim()) ?: return false
        // Audit (#36): URLDecoder is form-decoding — it turns '+' in
        // a name into a space. percentDecode keeps '+' literal.
        val remark = newLink.trim().substringAfter("#", "").let {
            DMcoreConfig.percentDecode(it)
        }.trim()
        var renamed: Pair<String, String>? = null
        synchronized(fileLock) {
            val existing = loadProfiles()
            // 1.0.16 (audit DATA-10): editing a link to one that
            // already exists made a same-link duplicate pair (the
            // refresh dedupe then kept only one, pings sorted
            // inconsistently). Refuse the edit instead.
            if (existing.any { it.id != id && it.link == newLink.trim() }) return false
            // Audit (#41): editing onto a deleted link used to
            // succeed, then the next refresh deleted it again.
            if (isDeletedLink(loadDeletedLinkIds(), newLink.trim())) return false
            // 1.0.20: the id IS the link hash — keeping the old id
            // after a link edit orphaned the profile from chains,
            // the selection and Auto's last pick on the next refresh
            // (which recreates it under the new id). Rewrite the id
            // and every reference to it in the same locked write.
            val newId = freshIdFor(newLink.trim(), existing)
            // Audit-1027 follow-up (#276, same class as renameProfile):
            // an Aether profile names its exit node by display name —
            // re-point it when this edit renames the profile, or the
            // Aether config build aborts on the dangling old name.
            val oldName = existing.firstOrNull { it.id == id }?.name
            val newName = remark.ifEmpty { oldName ?: "" }
            val profiles = existing.map {
                when {
                    it.id == id -> it.copy(
                        id = newId,
                        link = newLink.trim(),
                        proto = parsed.proto,
                        address = parsed.addr,
                        port = parsed.port,
                        name = remark.ifEmpty { it.name },
                        // A remark the user typed is their chosen name.
                        userRenamed = if (remark.isNotEmpty()) true else it.userRenamed,
                    )
                    it.isAether && oldName != null && newName != oldName -> {
                        val settings = AetherSettings.fromJson(it.aetherJson)
                        if (settings.exitNode?.trim() == oldName) {
                            it.copy(aetherJson = AetherSettings.toJson(settings.copy(exitNode = newName)))
                        } else it
                    }
                    else -> it
                }
            }
            saveProfiles(profiles)
            if (newId != id) {
                saveChains(loadChains().map { chain ->
                    chain.copy(memberIds = chain.memberIds.map { if (it == id) newId else it })
                })
                renamed = id to newId
            }
        }
        // Selection + Auto last-pick live in DataStore; rewrite them
        // too — AFTER the file lock is released, so a slow DataStore
        // write never blocks profile file access (and a runBlocking
        // DataStore edit never runs while the lock is held).
        renamed?.let { (oldId, newId) ->
            // Audit (#40): one retry if the DataStore rewrite itself
            // throws — the file rewrite and the DataStore rewrite are
            // still not one transaction (no API for that), but a
            // transient failure no longer leaves a dead id behind.
            var attempts = 0
            while (attempts < 2) {
                try {
                    kotlinx.coroutines.runBlocking {
                        try {
                            val store = SettingsStore(context)
                            if (store.selectedProfileIdNow() == oldId) {
                                store.setSelectedProfileId(newId)
                            }
                            val raw = store.autoLastPickRawNow()
                            val picks = try { org.json.JSONObject(raw) } catch (_: Exception) { null }
                            if (picks != null) {
                                var changedPick = false
                                val keys = picks.keys()
                                while (keys.hasNext()) {
                                    val k = keys.next()
                                    if (picks.optString(k) == oldId) {
                                        picks.put(k, newId)
                                        changedPick = true
                                    }
                                }
                                if (changedPick) {
                                    val keys2 = picks.keys()
                                    while (keys2.hasNext()) {
                                        val k = keys2.next()
                                        store.setAutoLastPick(k, picks.optString(k))
                                    }
                                }
                            }
                        } catch (_: Exception) {
                            throw java.io.IOException("selection rewrite failed")
                        }
                    }
                    break
                } catch (_: Exception) {
                    attempts++
                }
            }
        }
        return true
    }

    /** Move a profile into another subscription group ("" = دستی). */
    fun moveProfile(id: String, subscriptionId: String) {
        synchronized(fileLock) {
            val profiles = loadProfiles().map {
                if (it.id == id) it.copy(subscriptionId = subscriptionId) else it
            }
            saveProfiles(profiles)
        }
    }

    // ---- deleted-links blocklist (3.0.0, PattNG delete) ----

    private fun loadDeletedLinkIds(): Set<String> {
        return try {
            if (!deletedLinksFile.exists()) emptySet()
            else json.decodeFromString<Set<String>>(deletedLinksFile.readText())
        } catch (_: Exception) {
            // 1.0.4 (C-4): a corrupt blocklist used to read as empty, so
            // the next refresh resurrected every profile the user deleted.
            preserveCorrupt(deletedLinksFile)
            emptySet()
        }
    }

    private fun markDeleted(link: String) {
        if (isCorrupt(deletedLinksFile)) return
        try {
            val ids = loadDeletedLinkIds().toMutableSet()
            // The fragment-free id (issue #91): a panel rename must
            // not resurrect this server on the next refresh.
            ids.add(Profile.idForStable(link))
            atomicWrite(deletedLinksFile, json.encodeToString(ids.toList()))
        } catch (_: Exception) {
        }
    }

    /** A re-pasted single link is explicit intent: lift the block. */
    private fun unmarkDeleted(link: String) {
        try {
            val ids = loadDeletedLinkIds().toMutableSet()
            val changed = ids.remove(Profile.idFor(link)) || ids.remove(Profile.idForStable(link))
            if (changed) {
                atomicWrite(deletedLinksFile, json.encodeToString(ids.toList()))
            }
        } catch (_: Exception) {
        }
    }

    /**
     * True when the link is on the deleted-links blocklist — by its
     * full-link id (entries written before 1.0.1.2) or its
     * fragment-free id (issue #91).
     */
    private fun isDeletedLink(blocked: Set<String>, link: String): Boolean =
        Profile.idFor(link) in blocked || Profile.idForStable(link) in blocked

    // ---- chains (3.0.0, PattNG PROXYCHAIN) ----

    fun loadChains(): List<Chain> {
        return try {
            if (!chainsFile.exists()) emptyList()
            else json.decodeFromString<List<Chain>>(chainsFile.readText())
        } catch (_: Exception) {
            // 1.0.4 (C-4): see loadProfiles — preserve the corrupt bytes.
            preserveCorrupt(chainsFile)
            emptyList()
        }
    }

    private fun saveChains(chains: List<Chain>) {
        if (isCorrupt(chainsFile)) return
        try {
            atomicWrite(chainsFile, json.encodeToString(chains))
        } catch (_: Exception) {
        }
    }

    /** Create a chain from the picked member ids (entry first, exit last). */
    fun addChain(memberIds: List<String>): Chain {
        synchronized(fileLock) {
            // Audit (#34): a chain needs at least two EXISTING,
            // distinct members — dangling / duplicate / 0-1-member
            // chains were stored and resolved against missing profiles.
            val alive = loadProfiles().map { it.id }.toSet()
            val valid = memberIds.filter { it in alive }.distinct()
            require(valid.size >= 2) { "chain needs at least two existing members" }
            val chains = loadChains()
            var n = 1
            while (chains.any { it.name == context.getString(R.string.chain_default_name, n) }) n++
            // Audit (#33): the time-hex chain id shared the
            // duplicateProfile collision window — random, checked.
            val existingIds = chains.map { it.id }.toHashSet()
            var chainId = "chain-" + java.util.UUID.randomUUID().toString().replace("-", "").take(8)
            while (chainId in existingIds) {
                chainId = "chain-" + java.util.UUID.randomUUID().toString().replace("-", "").take(8)
            }
            val chain = Chain(
                id = chainId,
                name = context.getString(R.string.chain_default_name, n),
                memberIds = valid
            )
            saveChains(chains + chain)
            return chain
        }
    }

    fun deleteChain(id: String) {
        synchronized(fileLock) {
            saveChains(loadChains().filter { it.id != id })
        }
    }

    /**
     * Replace a chain's members (1.0.6, PattNG P76 chain detail
     * editor): the caller owns the order. A list shorter than two
     * members is refused here — the VM deletes the chain instead
     * (same rule as pruneChains).
     */
    fun updateChain(id: String, memberIds: List<String>): Boolean {
        if (memberIds.size < 2) return false
        synchronized(fileLock) {
            // Audit (#34): same validation as addChain.
            val alive = loadProfiles().map { it.id }.toSet()
            val valid = memberIds.filter { it in alive }.distinct()
            if (valid.size < 2) return false
            val chains = loadChains()
            if (chains.none { it.id == id }) return false
            saveChains(chains.map { if (it.id == id) it.copy(memberIds = valid) else it })
            return true
        }
    }

    /**
     * Drop [profileId] from every chain. A chain left with fewer than
     * two members is deleted outright — a one-member chain is just the
     * profile itself (PattNG treats a one-member chain as NORMAL).
     */
    fun pruneChains(profileId: String) {
        synchronized(fileLock) {
            val pruned = loadChains().mapNotNull { chain ->
                val members = chain.memberIds.filter { it != profileId }
                if (members.size < 2) null else chain.copy(memberIds = members)
            }
            saveChains(pruned)
        }
    }

    // ---- subscriptions (3.1.0: full PattNG management) ----

    /**
     * Result of a subscription fetch, so the UI can say WHY it failed
     * instead of one generic error (2.0.1 — on-device 2.0.0 gave no
     * usable reason when a GitHub-hosted sub would not load).
     */
    sealed interface FetchResult {
        /** [profiles] are the newly parsed ones; [skippedUnsupported] counts
         *  links whose protocol Lite does not speak (tuic, …). */
        data class Ok(
            val profiles: List<Profile>,
            val skippedUnsupported: Int,
            val userInfo: SubUserInfo? = null,
        ) : FetchResult
        /** Nothing could be downloaded from any candidate URL. */
        data object NetworkError : FetchResult
        /** The server answered, but with an HTTP error (404/403 for a
         *  dead subscription URL) — not a network failure (1.0.1.2,
         *  #111). */
        data class HttpError(val status: Int) : FetchResult
        /** A body downloaded, but it held no usable link at all. */
        data class NoUsableLinks(val skippedUnsupported: Int) : FetchResult
        /** A pasted config link (not a subscription URL) that Lite cannot parse. */
        data object SingleLinkInvalid : FetchResult
    }

    /**
     * Stored subscriptions. The file used to hold a plain list of URL
     * strings (3.0.0); an old file migrates to [Subscription] objects
     * on first read. 1.0.9 (ZedSecure): the first read after the
     * rewrite also migrates the model — every sub without an [id]
     * gets a UUID, the legacy `expire` (seconds) converts once into
     * `expireAt` (ms), 0-sentinel usage figures become null ("not
     * reported"), and duplicate URLs merge into the first row. The
     * migrated list is written back when anything changed.
     */
    fun loadSubscriptions(): List<Subscription> {
        return try {
            if (!subscriptionsFile.exists()) return emptyList()
            val text = subscriptionsFile.readText()
            val raw = try {
                json.decodeFromString<List<Subscription>>(text)
            } catch (_: Exception) {
                json.decodeFromString<List<String>>(text).map { Subscription(url = it) }
            }
            var changed = false
            val seenUrls = HashSet<String>()
            // Audit (#31): the surviving row's id AFTER its own
            // migration (a pre-1.0.9 row gets its UUID in this same
            // pass) — the raw first row's id is blank then, so no
            // re-point was ever recorded for it.
            val survivorIds = HashMap<String, String>()
            // 1.0.20: dedupe by NORMALIZED url (github blob vs raw
            // are the same subscription) and re-point the dropped
            // row's profiles at the surviving row — the old code
            // dropped the row and orphaned its profiles (never
            // refreshed, never cleaned).
            val droppedIds = mutableMapOf<String, String>()
            val migrated = raw.mapNotNull { sub ->
                val normUrl = normalizeSubUrl(sub.url)
                if (normUrl != sub.url) changed = true
                val key = normUrl
                // Two rows with the same URL cannot be told apart —
                // keep the first, drop the rest.
                if (!seenUrls.add(key)) {
                    changed = true
                    val survivor = survivorIds[key].orEmpty()
                    if (sub.id.isNotBlank() && survivor.isNotBlank()) {
                        droppedIds[sub.id] = survivor
                    }
                    return@mapNotNull null
                }
                var s = sub
                if (s.id.isBlank()) {
                    s = s.copy(id = java.util.UUID.randomUUID().toString())
                    changed = true
                }
                survivorIds[key] = s.id
                if (s.expireAt == null && s.expire > 0) {
                    // Audit (#45): seconds * 1000 must not overflow.
                    val ms = if (s.expire > Long.MAX_VALUE / 1000) Long.MAX_VALUE else s.expire * 1000
                    s = s.copy(expireAt = ms, expire = 0)
                    changed = true
                } else if (s.expire != 0L) {
                    s = s.copy(expire = 0)
                    changed = true
                }
                if (s.upload == 0L || s.download == 0L || s.total == 0L) {
                    s = s.copy(
                        upload = s.upload?.takeIf { it != 0L },
                        download = s.download?.takeIf { it != 0L },
                        total = s.total?.takeIf { it != 0L },
                    )
                    changed = true
                }
                s.copy(url = normalizeSubUrl(s.url))
            }
            if (changed) saveSubscriptions(migrated)
            if (droppedIds.isNotEmpty() && profilesFile.exists()) {
                try {
                    val profiles = json.decodeFromString<List<Profile>>(profilesFile.readText())
                    var profilesChanged = false
                    val repointed = profiles.map { pr ->
                        val target = droppedIds[pr.subscriptionId]
                        if (target != null) {
                            profilesChanged = true
                            pr.copy(subscriptionId = target)
                        } else pr
                    }
                    if (profilesChanged) saveProfiles(repointed)
                } catch (_: Exception) {
                }
            }
            migrated
        } catch (_: Exception) {
            // 1.0.4 (C-4): see loadProfiles — preserve the corrupt bytes.
            preserveCorrupt(subscriptionsFile)
            emptyList()
        }
    }

    private fun saveSubscriptions(subs: List<Subscription>) {
        if (isCorrupt(subscriptionsFile)) return
        try {
            atomicWrite(subscriptionsFile, json.encodeToString(subs))
        } catch (_: Exception) {
        }
    }

    fun subscriptionById(id: String): Subscription? =
        loadSubscriptions().firstOrNull { it.id == id }

    /**
     * Create a manual group (1.0.9, ZedSecure `addGroup`): a
     * subscription with a `group://<id>` URL, never fetched.
     * Profiles join it through [moveToGroup].
     */
    fun addGroup(name: String): Subscription {
        val id = java.util.UUID.randomUUID().toString()
        val group = Subscription(
            id = id,
            url = "group://$id",
            name = name.trim(),
        )
        synchronized(fileLock) {
            saveSubscriptions(loadSubscriptions() + group)
        }
        return group
    }

    /** Move profiles into a group (or back to Manual with ""). */
    fun moveToGroup(profileIds: Set<String>, groupId: String) {
        if (profileIds.isEmpty()) return
        synchronized(fileLock) {
            saveProfiles(loadProfiles().map {
                if (it.id in profileIds) it.copy(subscriptionId = groupId) else it
            })
        }
    }

    fun renameSubscription(id: String, name: String) {
        synchronized(fileLock) {
            saveSubscriptions(loadSubscriptions().map {
                if (it.id == id) it.copy(name = name.trim()) else it
            })
        }
    }

    /**
     * Edit a subscription's name, URL and preset (1.0.9, ZedSecure
     * `editSubscription`; 1.0.10: the User-Agent picker is gone —
     * fetches always send Damavand's own UA). Returns true when the
     * preset changed — the caller then re-fetches the subscription,
     * because the preset applies to every link on every update.
     * 1.0.11: profiles link by subscription id, so a URL edit touches
     * only this row — no profile rewrite (ZedSecure `editSubscription`).
     */
    fun editSubscription(
        id: String,
        name: String,
        url: String,
        preset: SubscriptionPreset,
        // Wave B (1.0.31): per-sub update options — null override =
        // "no override", false via-proxy = direct route (as before).
        updateIntervalOverrideHours: Int? = null,
        updateViaProxy: Boolean = false,
    ): Boolean {
        val trimmedUrl = url.trim()
        var presetChanged = false
        var urlMigrated: Pair<String, String>? = null
        synchronized(fileLock) {
            val subs = loadSubscriptions()
            val old = subs.firstOrNull { it.id == id } ?: return false
            presetChanged = old.preset != preset
            // 1.0.20: store the normalized URL (github blob vs raw
            // are one subscription) and refuse a URL another row
            // already has — the old code stored the raw URL and let
            // two rows share one (normalized) subscription.
            val newUrl = normalizeSubUrl(trimmedUrl.ifBlank { old.url })
            // Audit (#35): a URL collision keeps the old URL — the
            // Boolean return type (presetChanged) has no channel to
            // report "URL refused", so this stays a silent refusal
            // until the caller contract changes (see report).
            val finalUrl = if (subs.any { it.id != id && normalizeSubUrl(it.url) == newUrl }) old.url else newUrl
            saveSubscriptions(subs.map {
                if (it.id == id) it.copy(
                    name = name.trim(),
                    url = finalUrl,
                    preset = preset,
                    // Wave B (1.0.31): the interval override is
                    // clamped here, so a stored value is always
                    // 1..168 h (null = no override).
                    updateIntervalOverrideHours = updateIntervalOverrideHours?.coerceIn(1, 168),
                    updateViaProxy = updateViaProxy,
                ) else it
            })
            // 1.0.20: balancer-group keys were subscription URLs and
            // were orphaned by a URL edit — migrate this row's key to
            // the subscription id (one-time; nothing reads the set yet).
            // Recorded here, applied AFTER the file lock is released,
            // so a slow DataStore write never blocks profile access.
            if (finalUrl != old.url) urlMigrated = old.url to id
        }
        urlMigrated?.let { (oldUrl, subId) ->
            kotlinx.coroutines.runBlocking {
                try {
                    val store = SettingsStore(context)
                    val keys = store.balancerGroupsNow()
                    val migratedKeys = keys.map { k ->
                        if (k == oldUrl || k == normalizeSubUrl(oldUrl)) subId else k
                    }.toSet()
                    if (migratedKeys != keys) store.setBalancerGroups(migratedKeys)
                } catch (_: Exception) {
                }
            }
        }
        return presetChanged
    }

    fun setSubscriptionAutoUpdate(id: String, autoUpdate: Boolean) {
        synchronized(fileLock) {
            saveSubscriptions(loadSubscriptions().map {
                if (it.id == id) it.copy(autoUpdate = autoUpdate) else it
            })
        }
    }

    /** Reorder the subscription list (1.0.9, ZedSecure
     * `moveSubscription`): move [fromId] to the position [toId]
     * currently occupies. */
    fun moveSubscription(fromId: String, toId: String) {
        if (fromId == toId) return
        synchronized(fileLock) {
            val subs = loadSubscriptions().toMutableList()
            val from = subs.indexOfFirst { it.id == fromId }
            val to = subs.indexOfFirst { it.id == toId }
            if (from < 0 || to < 0) return
            val moved = subs.removeAt(from)
            subs.add(to, moved)
            saveSubscriptions(subs)
        }
    }

    /**
     * Delete a subscription and every profile that came from it. The
     * profiles are NOT blocklisted — the subscription itself is gone,
     * so a refresh can never resurrect them.
     */
    fun removeSubscription(id: String) {
        val removedIds: Set<String>
        synchronized(fileLock) {
            if (loadSubscriptions().none { it.id == id }) return
            saveSubscriptions(loadSubscriptions().filter { it.id != id })
            val doomed = loadProfiles().filter { it.subscriptionId == id }
            removedIds = doomed.map { it.id }.toSet()
            // Audit-1027 follow-up (#276, same class as deleteProfile):
            // an Aether profile names its exit node by display name —
            // clear it when the named profile is removed with this
            // subscription, or the Aether config build aborts on the
            // dangling name and the profile can never connect.
            val doomedNames = doomed.map { it.name }.toSet()
            val remaining = loadProfiles().filter { it.subscriptionId != id }.map { pr ->
                if (!pr.isAether) pr else {
                    val settings = AetherSettings.fromJson(pr.aetherJson)
                    if (settings.exitNode?.trim() in doomedNames) {
                        pr.copy(aetherJson = AetherSettings.toJson(settings.copy(exitNode = null)))
                    } else pr
                }
            }
            saveProfiles(remaining)
            // Drop any chain member that no longer exists; a chain left
            // with fewer than two members is deleted outright.
            val alive = remaining.map { it.id }.toSet()
            val pruned = loadChains().mapNotNull { chain ->
                val members = chain.memberIds.filter { it in alive }
                if (members.size < 2) null else chain.copy(memberIds = members)
            }
            saveChains(pruned)
        }
        // Audit (#9): selection / Auto last-pick of removed servers.
        clearStaleSelection(removedIds)
    }

    /** Apply parsed response-header meta to a subscription (1.0.9,
     * ZedSecure `withMeta`, with one Damavand difference: fields are
     * merged only when the header reported them — a partial header
     * (only `expire=…`, say) must not zero the stored usage figures
     * (1.0.1.2 #89). A subscription whose name is still blank or the
     * auto-derived host is renamed to the panel's `profile-title`. */
    private fun Subscription.withMeta(meta: SubUserInfo): Subscription {
        val host = url.substringAfter("://").substringBefore("/").substringBefore("?")
        val unnamed = name.isBlank() || name == host
        // Audit (#38b): when the panel DID send a subscription-
        // userinfo header this fetch, its fields are the panel's
        // current report — a field it stopped reporting clears
        // instead of lingering forever as stale quota/expiry. When
        // no userinfo header was sent at all, nothing clears (a
        // partial header must not zero the stored figures).
        val usage = if (meta.userinfoReported) {
            Triple(meta.upload, meta.download, meta.total)
        } else Triple(upload, download, total)
        val expiry = if (meta.userinfoReported) meta.expireAt else expireAt
        return copy(
            name = if (unnamed && meta.title.isNotBlank()) meta.title else name,
            upload = usage.first,
            download = usage.second,
            total = usage.third,
            expireAt = expiry,
            updateIntervalHours = meta.updateIntervalHours ?: updateIntervalHours,
            websiteUrl = meta.websiteUrl.ifBlank { websiteUrl },
            supportUrl = meta.supportUrl.ifBlank { supportUrl },
            title = meta.title.ifBlank { title },
        )
    }

    /** Re-fetch ONE subscription (by id) and merge (dedupe by link).
     * A group returns an empty success — there is nothing to fetch. */
    fun refreshOne(id: String): FetchResult {
        val sub = subscriptionById(id) ?: return FetchResult.NetworkError
        if (sub.isGroup) return FetchResult.Ok(emptyList(), 0, null)
        var removedIds = emptySet<String>()
        // Network first, OUTSIDE the lock — the merge below is the
        // only part that touches files (3.1.1).
        val result = when (val fetched = fetchSubscription(sub)) {
            is FetchResult.Ok -> {
                synchronized(fileLock) {
                    val existing = loadProfiles()
                    val blocked = loadDeletedLinkIds()
                    val fresh = fetched.profiles.filter { !isDeletedLink(blocked, it.link) }
                    // 1.0.1.2 (#90): REPLACE this subscription's
                    // profiles instead of appending — servers removed
                    // or renamed on the panel used to linger forever,
                    // and a renamed server duplicated (old link + new
                    // link side by side). Other subscriptions stay.
                    // A surviving link keeps its last ping result.
                    // 1.0.20: a user-duplicated profile (same link,
                    // same sub, id != idFor(link)) used to be deleted
                    // by the replace merge — keep it. Its link is NOT
                    // a kept link for dedupe, or the canonical fresh
                    // copy would be filtered out too.
                    val freshLinks = fresh.map { it.link }.toSet()
                    val kept = existing.filter {
                        it.subscriptionId != id ||
                            (it.link in freshLinks && it.id != Profile.idFor(it.link))
                    }
                    val keptLinks = kept.filter {
                        it.subscriptionId != id || it.id == Profile.idFor(it.link)
                    }.map { it.link }.toHashSet()
                    // Audit (#8): canonical profile wins the lookup.
                    val byLink = canonicalByLink(existing)
                    // 1.0.1.18 (H4): the same link served by two
                    // subscriptions shares one id — keep only this sub's
                    // copy, or the Servers All tab crashes on the
                    // duplicate key. Dedupe within the fetch too.
                    val freshDeduped = fresh.distinctBy { it.link }
                        .filter { it.link !in keptLinks }
                    // 1.0.1.18 (M2): a surviving link keeps its last
                    // ping AND its last test time; a name the user chose
                    // in the app wins over the panel's name.
                    val freshWithPing = freshDeduped.map { p ->
                        val old = byLink[p.link] ?: return@map p
                        p.copy(
                            lastPingMs = if (old.lastPingMs >= 0) old.lastPingMs else p.lastPingMs,
                            lastTestedAt = old.lastTestedAt,
                            name = if (old.userRenamed) old.name else p.name,
                            userRenamed = old.userRenamed,
                        )
                    }
                    // 1.0.20: a fresh id colliding with a kept
                    // profile's id (different link) would merge the
                    // two downstream — give the fresh one a free id.
                    // Audit (#6): check against the ids ALREADY fixed
                    // in this pass, or two colliding fresh profiles
                    // both receive the same '$base-2' suffix.
                    val freshFixed = mutableListOf<Profile>()
                    for (fp in freshWithPing) {
                        freshFixed += if (
                            kept.any { it.id == fp.id && it.link != fp.link } ||
                            freshFixed.any { it.id == fp.id && it.link != fp.link }
                        ) {
                            fp.copy(id = freshIdFor(fp.link, kept + freshFixed))
                        } else fp
                    }
                    removedIds = existing.map { it.id }.toSet() -
                        (kept + freshFixed).map { it.id }.toSet()
                    // Audit-1029 (M19): a panel rename/remove strands
                    // an Aether profile's exitNode on a dangling name
                    // — re-point / clear it before saving, the same
                    // pass delete/rename already do.
                    val merged = repointExitNodes(
                        kept + freshFixed,
                        existing.associateBy { it.id },
                    )
                    saveProfiles(merged)
                    // Prune chains whose members vanished with the
                    // removed servers (same rule as removeSubscription).
                    val alive = merged.map { it.id }.toSet()
                    val pruned = loadChains().mapNotNull { chain ->
                        val members = chain.memberIds.filter { it in alive }
                        if (members.size < 2) null else chain.copy(memberIds = members)
                    }
                    saveChains(pruned)
                    val info = fetched.userInfo
                    saveSubscriptions(loadSubscriptions().map {
                        if (it.id == id) {
                            val updated = if (info != null) it.withMeta(info) else it
                            updated.copy(
                                lastUpdated = System.currentTimeMillis(),
                                // Audit-1027 (serverCount): count the
                                // profiles actually stored with this
                                // subscriptionId — freshFixed alone
                                // misses the kept user duplicates.
                                serverCount = (kept + freshFixed).count { p -> p.subscriptionId == id },
                            )
                        } else it
                    })
                    // 1.0.7 (C-19): report what was actually STORED
                    // (post-dedupe, post-deleted-filter), not the
                    // pre-dedupe fetch — the UI showed more "added"
                    // than was really saved.
                    FetchResult.Ok(freshFixed, fetched.skippedUnsupported, info)
                }
            }
            else -> fetched
        }
        // Audit (#9).
        clearStaleSelection(removedIds)
        return result
    }

    /**
     * GitHub file-page URLs pasted from a browser do not serve the raw
     * file — normalize them to raw.githubusercontent.com first:
     * - github.com/u/r/blob/b/p → raw.githubusercontent.com/u/r/b/p
     * - github.com/u/r/raw/refs/heads/b/p → raw.githubusercontent.com/u/r/b/p
     * - raw.githubusercontent.com/u/r/refs/heads/b/p → raw.githubusercontent.com/u/r/b/p
     */
    fun normalizeSubUrl(url: String): String {
        // Audit (#39): strip a trailing slash / query / fragment
        // first, or the same subscription stores as several rows.
        val u = url.trim().removeSuffix("/").substringBefore('?').substringBefore('#')
        val ghBlob = Regex("^https://github\\.com/([^/]+)/([^/]+)/blob/(.+?)/(.+)$").matchEntire(u)
        if (ghBlob != null) {
            val (user, repo, branch, path) = ghBlob.destructured
            return "https://raw.githubusercontent.com/$user/$repo/$branch/$path"
        }
        val ghRaw = Regex("^https://github\\.com/([^/]+)/([^/]+)/raw/(?:refs/heads/)?(.+?)/(.+)$").matchEntire(u)
        if (ghRaw != null) {
            val (user, repo, branch, path) = ghRaw.destructured
            return "https://raw.githubusercontent.com/$user/$repo/$branch/$path"
        }
        val rawRef = Regex("^https://raw\\.githubusercontent\\.com/([^/]+)/([^/]+)/refs/heads/(.+?)/(.+)$").matchEntire(u)
        if (rawRef != null) {
            val (user, repo, branch, path) = rawRef.destructured
            return "https://raw.githubusercontent.com/$user/$repo/$branch/$path"
        }
        return u
    }

    /**
     * jsDelivr mirror for a raw.githubusercontent.com URL — the same
     * file from a CDN that is reachable when GitHub itself is not
     * (seen on-device: github.com would not load without a VPN).
     * Returns null for non-GitHub URLs.
     */
    fun jsDelivrMirror(rawUrl: String): String? {
        val m = Regex("^https://raw\\.githubusercontent\\.com/([^/]+)/([^/]+)/(.+?)/(.+)$").matchEntire(rawUrl)
            ?: return null
        val (user, repo, branch, path) = m.destructured
        return "https://cdn.jsdelivr.net/gh/$user/$repo@$branch/$path"
    }

    /**
     * Plain download of one URL; null body on any failure. Uses [HttpFetch],
     * which tries the default route first and then every non-VPN network
     * underneath it — so a subscription loads whether the VPN is on or
     * off, even when one of the two paths is broken (2.0.2). Also
     * returns the parsed subscription headers when the panel sends
     * them (1.0.9, ZedSecure `SubscriptionHeaders.parse`). The third
     * element is the HTTP status when the server answered with an
     * error (1.0.1.2, #111) — null on transport failure or success.
     */
    private fun fetchBody(url: String, viaProxy: Boolean = false): Triple<String?, SubUserInfo?, Int?> {
        // 1.0.10: one User-Agent, Damavand's own — the per-sub UA
        // picker and its fallback retry chain are gone at Amir's
        // order («اینم کلا حذف کن»).
        // Audit (#29): an overall deadline for the whole fetch.
        // Wave B (1.0.31): update-via-proxy — fetch through the
        // live local HTTP proxy (socksPort+1 while the tunnel is
        // up) instead of the direct route. HttpFetch with an
        // explicit proxy is proxy-only by design (it skips the
        // direct-network fallback), so a missing proxy must fail
        // here rather than silently going direct: with no live
        // tunnel there is nothing to fetch through.
        val proxy = if (viaProxy) {
            val port = LiteVpnService.activeLocalHttpPort
                ?: return Triple(null, null, null)
            java.net.Proxy(
                java.net.Proxy.Type.HTTP,
                java.net.InetSocketAddress("127.0.0.1", port),
            )
        } else null
        val outcome = HttpFetch.openConnectionDetailed(
            context, url, 15_000, 30_000, "DamavandLite/2.0.2",
            proxy = proxy,
            deadlineMs = 180_000L,
        )
        // Audit (#80): a redirect loop is not an HTTP error with
        // a 3xx code — it has no status to report, so it surfaces as
        // a failed fetch (NetworkError), not a fake "HTTP 302".
        if (outcome is HttpFetch.Outcome.TooManyRedirects) return Triple(null, null, null)
        if (outcome is HttpFetch.Outcome.HttpError) return Triple(null, null, outcome.status)
        val conn = (outcome as? HttpFetch.Outcome.Ok)?.connection
            ?: return Triple(null, null, null)
        return try {
            val headers = mapOf(
                "subscription-userinfo" to conn.getHeaderField("subscription-userinfo"),
                "profile-title" to conn.getHeaderField("profile-title"),
                "profile-update-interval" to conn.getHeaderField("profile-update-interval"),
                "support-url" to conn.getHeaderField("support-url"),
                "profile-web-page-url" to conn.getHeaderField("profile-web-page-url"),
            ).mapNotNull { (k, v) -> v?.let { k to it } }.toMap()
            val info = SubscriptionHeaders.parse(headers)
            // 1.0.7 (C-20): never load an unbounded body into memory
            // — a hostile/misbehaving panel could OOM the app. A
            // subscription is text; 10 MB is far above any real one.
            val body = conn.inputStream.use { HttpFetch.readTextCapped(it, 10 * 1024 * 1024) }
                ?: return Triple(null, null, null)
            Triple(body, info, null)
        } catch (_: Exception) {
            Triple(null, null, null)
        } finally {
            conn.disconnect()
        }
    }

    /**
     * Fetch one subscription and return the profiles it contains.
     * The body may be plain text (one link per line) or base64-encoded.
     * Tries the URL as given (normalized), then its jsDelivr mirror.
     *
     * 1.0.10: a single fetch with Damavand's own User-Agent — the
     * 1.0.9 UA fallback retry (v2rayNG → Damavand → sing-box SFA)
     * is gone at Amir's order («اینم کلا حذف کن»). A retry's
     * headers replace the first attempt's only when they actually
     * report something. The subscription's preset rewrites every
     * imported link before it is parsed, so a preset survives
     * panel refreshes.
     */
    fun fetchSubscription(sub: Subscription): FetchResult {
        val normalized = normalizeSubUrl(sub.url)
        val candidates = listOfNotNull(normalized, jsDelivrMirror(normalized)).distinct()
        var anyBody = false
        var sawLinkLines = false
        var maxSkipped = 0
        var lastHttpStatus: Int? = null
        var firstMeta: SubUserInfo? = null
        val seenBodies = HashSet<String>()
        for (candidate in candidates) {
            val (body, userInfo, httpStatus) = fetchBody(candidate, sub.updateViaProxy)
            if (httpStatus != null) lastHttpStatus = httpStatus
            if (body == null) continue
            anyBody = true
            // Audit (#38a): a mirror whose body is identical still
            // carries its own headers — a non-empty userinfo from it
            // must not be discarded with the body.
            if (firstMeta == null || firstMeta.isEmpty) {
                if (userInfo != null && !userInfo.isEmpty) firstMeta = userInfo
            }
            if (body.isBlank()) continue
            // A mirror whose body is byte-identical to one already
            // seen cannot yield different profiles — skip it.
            if (!seenBodies.add(body)) continue
            val text = decodeSubscriptionBody(body)
            // Audit (#42): a bare "://" anywhere (e.g. a "see
            // https://..." notice) is not a link line — require a
            // scheme at the start of the line.
            if (text.lines().any { LINK_LINE_REGEX.containsMatchIn(it.trim()) }) sawLinkLines = true
            val presetText = if (sub.preset.isEmpty) text else text.lines().joinToString("\n") { line ->
                if ("://" in line) sub.preset.apply(line) else line
            }
            val (profiles, skippedHere) = parseLinks(presetText, sub.id)
            // 1.0.7 (C-22): the Ok count belongs to THIS candidate's
            // body (#112 — a failed candidate's count must not ride
            // on a successful fetch). But when NO candidate yields
            // profiles, the NoUsableLinks count is the largest seen,
            // not the last candidate's — a mirror with 0 links used
            // to hide the primary's 5 unsupported ones.
            maxSkipped = maxOf(maxSkipped, skippedHere)
            if (profiles.isNotEmpty()) {
                // A later candidate's headers win only when they
                // report something; otherwise the first attempt's
                // meta (which may hold the usage figures) stands.
                val meta = if (userInfo != null && !userInfo.isEmpty) userInfo else firstMeta
                return FetchResult.Ok(profiles, skippedHere, meta)
            }
        }
        // Audit-1027 (#255, critical): a body that fetched fine but
        // holds no link lines is NOT an emptied panel — it is almost
        // always an error page ("subscription expired", a Cloudflare
        // challenge, a JSON error, HTTP 200). Returning Ok(empty)
        // here let the refresh replace-merge delete every server.
        // A genuinely emptied panel returns a blank body, which
        // already lands here as NoUsableLinks — so a no-link body
        // of ANY kind keeps the old servers.
        // Audit (#4): a blank / whitespace-only / truncated body is
        // NOT an emptied panel — returning Ok(empty) wiped the whole
        // subscription. It keeps the old servers (NoUsableLinks).
        return if (anyBody) {
            FetchResult.NoUsableLinks(maxSkipped)
        } else if (lastHttpStatus != null) {
            FetchResult.HttpError(lastHttpStatus)
        } else {
            FetchResult.NetworkError
        }
    }

    // Audit (#42): a link line starts with a URI scheme.
    private val LINK_LINE_REGEX = Regex("^[A-Za-z][A-Za-z0-9+.-]*://")

    private fun decodeSubscriptionBody(body: String): String {
        // 1.0.16 (audit DATA-8): trim() does not strip a UTF-8 BOM
        // (U+FEFF) — a BOM'd body lost exactly its first server, with
        // no error (the BOM'd scheme matched no protocol).
        val trimmed = body.trim().removePrefix("\uFEFF")
        if (trimmed.isEmpty()) return ""
        // Plain text already contains share links.
        if (trimmed.contains("://")) return trimmed
        // Otherwise try base64 (standard, then URL-safe).
        for (flags in listOf(Base64.DEFAULT, Base64.URL_SAFE)) {
            try {
                val decoded = String(Base64.decode(trimmed, flags), Charsets.UTF_8).removePrefix("\uFEFF")
                if (decoded.contains("://")) return decoded
            } catch (_: Exception) {
            }
        }
        return trimmed
    }

    private fun parseLinks(text: String, subscriptionId: String): Pair<List<Profile>, Int> {
        val out = ArrayList<Profile>()
        val seen = HashSet<String>()
        // Audit (#5): two different links sharing one 32-bit hash id
        // in a single import must not land with identical ids.
        val seenIds = HashMap<String, String>()
        var skippedUnsupported = 0
        for (raw in text.lines()) {
            val line = raw.trim()
            if (line.isEmpty() || !line.contains("://")) continue
            if (!seen.add(line)) continue
            // 3.2.13 (PattNG AngConfigManager dispatch): an aether://
            // share link parses into an Aether profile — the same parser
            // serves the subscription body, the manual add, the Add
            // subscription dialog and the URL scheme alike, so a pasted
            // aether:// link is accepted everywhere a config link is.
            if (line.substringBefore("://").lowercase() == "aether") {
                val (settings, name) = AetherFmt.parse(line) ?: continue
                out.add(
                    Profile(
                        id = batchId(line, seenIds),
                        link = line,
                        name = name,
                        proto = "aether",
                        address = "",
                        port = 0,
                        core = "Aether",
                        aetherJson = AetherSettings.toJson(settings),
                        subscriptionId = subscriptionId,
                    )
                )
                continue
            }
            val parsed = DMcoreConfig.parse(line)
            if (parsed == null) {
                // Count only links whose scheme Lite does not speak at
                // all; malformed lines of a supported scheme stay silent.
                val scheme = line.substringBefore("://").lowercase()
                // Audit (#37): hy2 and wireguard are aliases the
                // parser accepts — a malformed one is malformed, not
                // "unsupported protocol".
                if (scheme !in setOf(
                        "vless", "vmess", "trojan", "ss",
                        "socks", "http", "hysteria2", "hy2", "wg", "wireguard", "custom",
                        "aether", "masque", "custom-outbound"
                    )
                ) skippedUnsupported++
                continue
            }
            // Audit (#36): percentDecode, not URLDecoder ('+' is
            // literal in a fragment, not a space).
            val remark = line.substringAfter("#", "").let {
                DMcoreConfig.percentDecode(it)
            }.trim()
            val name = remark.ifEmpty {
                // 1.0.6 (PattNG P76): a custom outbound has no
                // address/port — name it after its protocol instead
                // of the meaningless ":0" fallback.
                if (parsed.proto == "custom-outbound") {
                    runCatching { JSONObject(parsed.customOutboundJson).optString("protocol") }
                        .getOrNull()?.takeIf { it.isNotEmpty() } ?: "custom"
                } else {
                    "${parsed.addr}:${parsed.port}"
                }
            }
            out.add(
                Profile(
                    id = batchId(line, seenIds),
                    link = line,
                    name = name,
                    proto = parsed.proto,
                    address = parsed.addr,
                    port = parsed.port,
                    subscriptionId = subscriptionId,
                )
            )
        }
        return out to skippedUnsupported
    }

    /**
     * Add one pasted config link — or several, one per line — directly,
     * without any subscription (2.0.2, asked on-device 2026-11-15:
     * «به جز ساب کانفیگ تکی هم قبول کنه»). Lines are parsed with the
     * same parser as subscriptions; unparseable lines are skipped.
     * Returns [FetchResult.Ok] with the newly added profiles (possibly
     * empty when they were already imported), or
     * [FetchResult.SingleLinkInvalid] when nothing at all parsed.
     */
    fun addSingleLinks(text: String): FetchResult {
        // 1.0.6 (PattNG P76, CustomOutboundFmt): a pasted JSON object
        // holding ONE outbound — {"protocol": ...} with no "outbounds"
        // key — is a custom outbound, not a share link. (A string with
        // inbounds+outbounds+routing is a whole config, "custom://",
        // and goes through the normal link path below.)
        val trimmed = text.trim()
        if (trimmed.startsWith("{") && trimmed.contains("\"protocol\"") &&
            !trimmed.contains("\"outbounds\"")
        ) {
            val valid = runCatching { JSONObject(trimmed) }.isSuccess
            if (valid) {
                val link = "custom-outbound://" + Base64.encodeToString(
                    trimmed.toByteArray(Charsets.UTF_8),
                    Base64.URL_SAFE or Base64.NO_WRAP
                )
                return addSingleLinks(link)
            }
        }
        val (profiles, skipped) = parseLinks(text, "")
        if (profiles.isEmpty()) return FetchResult.SingleLinkInvalid
        synchronized(fileLock) {
            val existing = loadProfiles()
            val existingLinks = existing.map { it.link }.toHashSet()
            // Audit (#5): a pasted link whose hash id is already
            // taken by a DIFFERENT stored link gets a suffixed id.
            val remapped = profiles.filter { it.link !in existingLinks }.map { pr ->
                if (existing.any { it.id == pr.id && it.link != pr.link }) {
                    pr.copy(id = freshIdFor(pr.link, existing))
                } else pr
            }
            remapped.forEach { unmarkDeleted(it.link) }
            saveProfiles(existing + remapped)
            return FetchResult.Ok(remapped, skipped)
        }
    }

    /**
     * Add a subscription: save it first, then fetch its profiles
     * (1.0.11, ZedSecure sheet semantics — 1.0.9 was fetch-first).
     * A network failure no longer makes the subscription vanish: the
     * empty sub stays in the list and the caller reports it as saved
     * but unreachable. Other failures (HTTP status, no usable links)
     * remove the just-created row again — the URL itself is bad, not
     * the network. A re-add of an existing URL never deletes the old
     * row; the fetch runs against the stored sub (id + preset).
     * Returns the fetch result; on [FetchResult.Ok] the profiles are
     * already merged (the list holds the newly added ones, which may
     * be empty when everything was already imported). Anything that
     * is not an http(s) URL is treated as pasted config link(s)
     * instead (2.0.2). 1.0.9: the name may be given up front (the
     * sheet's add form); a blank name takes the panel's
     * `profile-title` when the panel sends one, else the host.
     */
    fun addSubscription(url: String, name: String = ""): FetchResult {
        // 1.0.20: store the normalized URL — github blob vs raw are
        // the same subscription and used to create two rows.
        val trimmed = normalizeSubUrl(url.trim())
        if (trimmed.isEmpty()) return FetchResult.NetworkError
        if (!trimmed.startsWith("http://") && !trimmed.startsWith("https://")) {
            return addSingleLinks(trimmed)
        }
        val host = trimmed.substringAfter("://").substringBefore("/").substringBefore("?")
        // Save first (under the lock): the owner id is fixed here, so
        // the fetched profiles link by id from the first byte —
        // whether the sub is new or a re-add.
        val ownerId: String
        val createdNow: Boolean
        synchronized(fileLock) {
            val existingSub = loadSubscriptions().firstOrNull { it.url == trimmed }
            if (existingSub != null) {
                ownerId = existingSub.id
                createdNow = false
            } else {
                ownerId = java.util.UUID.randomUUID().toString()
                createdNow = true
                val created = Subscription(
                    id = ownerId,
                    url = trimmed,
                    name = name.trim().ifBlank { host },
                )
                saveSubscriptions(loadSubscriptions() + created)
            }
        }
        // Network, OUTSIDE the lock — the merge below is the only
        // part that touches files (3.1.1). The probe carries the
        // stored preset on a re-add (it applies on every update).
        val probe = Subscription(
            id = ownerId,
            url = trimmed,
            preset = loadSubscriptions().firstOrNull { it.id == ownerId }?.preset
                ?: SubscriptionPreset(),
        )
        var removedIds = emptySet<String>()
        val result = when (val fetched = fetchSubscription(probe)) {
            is FetchResult.Ok -> {
                synchronized(fileLock) {
                    val existing = loadProfiles()
                    val blocked = loadDeletedLinkIds()
                    val info = fetched.userInfo
                    if (createdNow) {
                        val existingLinks = existing.map { it.link }.toHashSet()
                        val fresh = fetched.profiles.filter {
                            it.link !in existingLinks && !isDeletedLink(blocked, it.link)
                        }
                        // Audit-1027 (#271): same freshIdFor pass as
                        // refreshOne — a fresh id colliding with a
                        // kept profile's id (different link) would
                        // merge the two downstream.
                        val freshFixed = mutableListOf<Profile>()
                        for (fp in fresh) {
                            freshFixed += if (
                                existing.any { it.id == fp.id && it.link != fp.link } ||
                                freshFixed.any { it.id == fp.id && it.link != fp.link }
                            ) {
                                fp.copy(id = freshIdFor(fp.link, existing + freshFixed))
                            } else fp
                        }
                        val merged = existing + freshFixed
                        saveProfiles(merged)
                        val subs = loadSubscriptions()
                        saveSubscriptions(subs.map {
                            if (it.id == ownerId) {
                                val withMeta = if (info != null) it.withMeta(info) else it
                                withMeta.copy(
                                    // A fresh add takes the given name,
                                    // else the panel title, else the host.
                                    name = name.trim().ifBlank {
                                        info?.title?.ifBlank { host } ?: host
                                    },
                                    lastUpdated = System.currentTimeMillis(),
                                    // Audit-1027 (serverCount): count
                                    // the profiles actually stored
                                    // with this subscriptionId.
                                    serverCount = merged.count { p -> p.subscriptionId == ownerId },
                                )
                            } else it
                        })
                        FetchResult.Ok(freshFixed, fetched.skippedUnsupported, info)
                    } else {
                        // 1.0.16 (audit DATA-5): a re-add used to APPEND
                        // — servers the panel removed stayed in the list
                        // forever, while a plain refresh replaces them.
                        // Same replace-merge as refreshOne: this sub's
                        // profiles are replaced, other subs untouched, a
                        // surviving link keeps its ping and user name.
                        val fresh = fetched.profiles.filter { !isDeletedLink(blocked, it.link) }
                        // 1.0.20: keep user duplicates (same rule as
                        // refreshOne) and don't let their links block
                        // the canonical fresh copy.
                        val freshLinksRe = fresh.map { it.link }.toSet()
                        val kept = existing.filter {
                            it.subscriptionId != ownerId ||
                                (it.link in freshLinksRe && it.id != Profile.idFor(it.link))
                        }
                        val keptLinks = kept.filter {
                            it.subscriptionId != ownerId || it.id == Profile.idFor(it.link)
                        }.map { it.link }.toHashSet()
                        // Audit (#8): canonical profile wins.
                        val byLink = canonicalByLink(existing)
                        val freshDeduped = fresh.distinctBy { it.link }
                            .filter { it.link !in keptLinks }
                        val freshWithPing = freshDeduped.map { p ->
                            val old = byLink[p.link] ?: return@map p
                            p.copy(
                                lastPingMs = if (old.lastPingMs >= 0) old.lastPingMs else p.lastPingMs,
                                lastTestedAt = old.lastTestedAt,
                                name = if (old.userRenamed) old.name else p.name,
                                userRenamed = old.userRenamed,
                            )
                        }
                        // Audit-1027 (#271): same freshIdFor pass as
                        // refreshOne — a fresh id colliding with a
                        // kept profile's id (different link) would
                        // merge the two downstream.
                        val freshFixed = mutableListOf<Profile>()
                        for (fp in freshWithPing) {
                            freshFixed += if (
                                kept.any { it.id == fp.id && it.link != fp.link } ||
                                freshFixed.any { it.id == fp.id && it.link != fp.link }
                            ) {
                                fp.copy(id = freshIdFor(fp.link, kept + freshFixed))
                            } else fp
                        }
                        removedIds = existing.map { it.id }.toSet() -
                            (kept + freshFixed).map { it.id }.toSet()
                        saveProfiles(kept + freshFixed)
                        val alive = (kept + freshFixed).map { it.id }.toSet()
                        val pruned = loadChains().mapNotNull { chain ->
                            val members = chain.memberIds.filter { it in alive }
                            if (members.size < 2) null else chain.copy(memberIds = members)
                        }
                        saveChains(pruned)
                        saveSubscriptions(loadSubscriptions().map {
                            if (it.id == ownerId) {
                                val withMeta = if (info != null) it.withMeta(info) else it
                                withMeta.copy(
                                    // A re-add keeps the stored name (the
                                    // panel title still applies via withMeta
                                    // when the name is still the host).
                                    name = withMeta.name,
                                    lastUpdated = System.currentTimeMillis(),
                                    // Audit-1027 (serverCount): count
                                    // the profiles actually stored
                                    // with this subscriptionId.
                                    serverCount = (kept + freshFixed).count { p -> p.subscriptionId == ownerId },
                                )
                            } else it
                        })
                        FetchResult.Ok(freshFixed, fetched.skippedUnsupported, info)
                    }
                }
            }
            is FetchResult.NetworkError -> fetched
            else -> {
                // The URL itself is bad — remove the row this add
                // created (a pre-existing sub stays: a failed re-fetch
                // must not delete the user's subscription).
                if (createdNow) {
                    synchronized(fileLock) {
                        saveSubscriptions(loadSubscriptions().filter { it.id != ownerId })
                    }
                }
                fetched
            }
        }
        // Audit (#9).
        clearStaleSelection(removedIds)
        return result
    }

    /**
     * One-time migration (1.0.3): the built-in "Psiphon" group is
     * removed — delete its subscription (marker URL
     * "builtin://psiphon") and every standalone Psiphon profile
     * (proto "psiphon", whatever group it sits in), and prune chains
     * the same way [removeSubscription] does. Safe to run on every
     * launch: a second run finds nothing to delete.
     */
    fun removeBuiltInPsiphon() {
        // The built-in group's marker URL (was BuiltInPsiphon.URL).
        val builtinUrl = "builtin://psiphon"
        var removedIds = emptySet<String>()
        synchronized(fileLock) {
            val psiphonId = loadSubscriptions()
                .firstOrNull { it.url == builtinUrl }?.id.orEmpty()
            saveSubscriptions(loadSubscriptions().filter { it.url != builtinUrl })
            val before = loadProfiles()
            val remaining = before.filter {
                it.proto != "psiphon" &&
                    (psiphonId.isEmpty() || it.subscriptionId != psiphonId)
            }
            removedIds = (before - remaining.toSet()).map { it.id }.toSet()
            saveProfiles(remaining)
            val alive = remaining.map { it.id }.toSet()
            val pruned = loadChains().mapNotNull { chain ->
                val members = chain.memberIds.filter { it in alive }
                if (members.size < 2) null else chain.copy(memberIds = members)
            }
            saveChains(pruned)
        }
        // Audit (#9): after the lock is released.
        clearStaleSelection(removedIds)
    }

    /** Per-subscription results of a [refreshAll] run. */
    data class RefreshAllResult(
        /** Profiles newly added across all subscriptions. */
        val added: Int,
        /** The fetch result per subscription id. */
        val perSub: Map<String, FetchResult>,
    )

    /** Re-fetch every stored subscription that has auto-update on and merge (dedupe by link).
     * Background semantics: a manual "update all" must use [refreshAllDetailed] with
     * manual = true instead, so subscriptions with auto-update off are not skipped. */
    fun refreshAll(): Int = refreshAllDetailed().added

    /**
     * [refreshAll], also reporting each subscription's fetch result (issue #98).
     * 1.0.9 (ZedSecure `updateDueSubscriptions`): with [onlyDue],
     * only subscriptions whose interval has elapsed are refreshed —
     * the background worker's path; a manual "update all" passes
     * false. [globalHours] is the global update interval (Settings).
     * Manual vs background: [manual] = true ignores the per-sub
     * auto-update flag (a manual tap means "update them all"); false
     * keeps it, so background/due refreshes only touch auto-update
     * subscriptions. Groups are excluded either way.
     */
    fun refreshAllDetailed(onlyDue: Boolean = false, globalHours: Int = 12, manual: Boolean = false): RefreshAllResult {
        // Fetch everything first (network, OUTSIDE the lock), then
        // merge once under the lock (3.1.1).
        val now = System.currentTimeMillis()
        val subs = loadSubscriptions()
            .filter { (manual || it.autoUpdate) && !it.isGroup }
            .filter { !onlyDue || SubscriptionSchedule.isDue(it, globalHours, now) }
        val fetched = subs.map { it to fetchSubscription(it) }
        // Audit (#3): the fresh link set of EVERY subscription, so a
        // link still served by another sub is never deleted by this
        // sub's replace-merge just because of processing order.
        val freshLinksBySub: Map<String, Set<String>> = fetched.mapNotNull { (sub, result) ->
            (result as? FetchResult.Ok)?.let { sub.id to it.profiles.map { pr -> pr.link }.toSet() }
        }.toMap()
        var removedIds = emptySet<String>()
        val result = synchronized(fileLock) {
            var added = 0
            val existing = loadProfiles()
            val existingLinks = existing.map { it.link }.toHashSet()
            val blocked = loadDeletedLinkIds()
            // Audit (#8): canonical profile wins the lookup.
            val byLink = canonicalByLink(existing)
            val merged = existing.toMutableList()
            val mergedLinks = merged.map { it.link }.toMutableSet()
            // 1.0.1.18 (M3): the subscriptions list is re-read under
            // the lock — a sub deleted while the fetches ran must not
            // have its servers merged back from the stale fetch list.
            // (The same fresh list is used for the subscriptions
            // write-back below, so a concurrent add/rename is not
            // undone either.)
            val currentSubs = loadSubscriptions()
            val currentIds = currentSubs.map { it.id }.toSet()
            for ((sub, result) in fetched) {
                if (result !is FetchResult.Ok) continue
                if (sub.id !in currentIds) continue
                // 1.0.1.2 (#90): REPLACE this subscription's profiles
                // instead of appending — removed/renamed servers on
                // the panel used to linger and duplicate.
                // 1.0.20: keep user duplicates of links the panel
                // still serves (same rule as refreshOne).
                val freshLinksAll = result.profiles.map { it.link }.toSet()
                // Audit (#3): keep a profile whose link is still
                // served by ANOTHER subscription's fresh set, even
                // when this sub dropped it.
                val otherSubsLinks = freshLinksBySub
                    .filterKeys { it != sub.id }.values.flatten().toSet()
                merged.removeAll {
                    it.subscriptionId == sub.id &&
                        it.link !in otherSubsLinks &&
                        !(it.link in freshLinksAll && it.id != Profile.idFor(it.link))
                }
                mergedLinks.retainAll(merged.map { it.link }.toSet())
                for (p in result.profiles) {
                    if (isDeletedLink(blocked, p.link)) continue
                    // 1.0.1.18 (H4): skip a link another subscription
                    // already contributed — same id, duplicate key crash.
                    // 1.0.20: ...unless the only copy is a user
                    // duplicate, which must not block the canonical one.
                    if (p.link in mergedLinks &&
                        merged.any { it.link == p.link && it.id == Profile.idFor(p.link) }
                    ) continue
                    if (p.link !in existingLinks) added++
                    val old = byLink[p.link]
                    merged.add(
                        if (old == null) p else p.copy(
                            lastPingMs = if (old.lastPingMs >= 0) old.lastPingMs else p.lastPingMs,
                            lastTestedAt = old.lastTestedAt,
                            name = if (old.userRenamed) old.name else p.name,
                            userRenamed = old.userRenamed,
                        )
                    )
                    mergedLinks.add(p.link)
                }
            }
            // 1.0.1.18 (M2): save whenever the content changed, not
            // only on size/add count — a pure panel rename (same links,
            // same count) never landed before. Compared by id so the
            // refresh's order churn alone does not force a write.
            // 1.0.20: two different links sharing one hash id would
            // merge downstream — suffix the later one's id.
            // Audit (#6): freshIdFor must consult the ids already
            // fixed in this pass, not the original merged list.
            var mergedFixed: List<Profile> = mutableListOf()
            for (pr in merged) {
                mergedFixed += if (mergedFixed.none { it.id == pr.id }) pr
                else pr.copy(id = freshIdFor(pr.link, mergedFixed))
            }
            removedIds = existing.map { it.id }.toSet() -
                mergedFixed.map { it.id }.toSet()
            // Audit-1029 (M19): same exit-node re-point/clear as
            // refreshOne, before the changed comparison and save.
            mergedFixed = repointExitNodes(
                mergedFixed,
                existing.associateBy { it.id },
            )
            val changed = mergedFixed.map { it.id to it }.toMap() !=
                existing.map { it.id to it }.toMap()
            if (changed) saveProfiles(mergedFixed)
            // Prune chains whose members vanished with removed servers.
            val alive = mergedFixed.map { it.id }.toSet()
            val pruned = loadChains().mapNotNull { chain ->
                val members = chain.memberIds.filter { it in alive }
                if (members.size < 2) null else chain.copy(memberIds = members)
            }
            saveChains(pruned)
            if (currentSubs.isNotEmpty()) {
                val infoById = fetched.mapNotNull { (sub, result) ->
                    (result as? FetchResult.Ok)?.userInfo?.let { sub.id to it }
                }.toMap()
                // 1.0.1.2 (#97): only subscriptions whose fetch actually
                // succeeded get a new "last updated" stamp — failed
                // ones and auto-update-off ones kept being stamped
                // before, which hid that they had never refreshed.
                val okIds = fetched.filter { it.second is FetchResult.Ok }.map { it.first.id }.toSet()
                saveSubscriptions(currentSubs.map { sub ->
                    if (sub.id !in okIds) sub
                    else {
                        val info = infoById[sub.id]
                        val updated = if (info != null) sub.withMeta(info) else sub
                        updated.copy(
                            lastUpdated = System.currentTimeMillis(),
                            // Audit-1027 follow-up (serverCount, same
                            // as the other three sites): count the
                            // stored profiles with this subscriptionId
                            // after the merge — the per-fetch count
                            // missed cross-sub shared links and kept
                            // profiles, so it understated the total.
                            serverCount = mergedFixed.count { p -> p.subscriptionId == sub.id },
                        )
                    }
                })
            }
            RefreshAllResult(added, fetched.associate { it.first.id to it.second })
        }
        // Audit (#9).
        clearStaleSelection(removedIds)
        return result
    }

    /** Refresh every due subscription, sequentially (1.0.9, ZedSecure
     * `updateDueSubscriptions`) — the background worker's path.
     * Returns the number of profiles newly added. */
    fun updateDueSubscriptions(globalHours: Int): Int =
        refreshAllDetailed(onlyDue = true, globalHours = globalHours).added

    /** Refresh every subscription (1.0.9, ZedSecure
     * `updateAllSubscriptions`) — the manual "update all" path.
     * A manual tap refreshes every subscription, including ones
     * with auto-update off; only the background/due path honours
     * the auto-update flag. Returns the number of profiles newly added. */
    fun updateAllSubscriptions(): Int = refreshAllDetailed(manual = true).added
}
