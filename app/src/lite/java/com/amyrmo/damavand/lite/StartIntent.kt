package com.amyrmo.damavand.lite

import android.content.Context
import android.content.Intent

/**
 * Resolve a stored selected id — a profile id, `chain:<id>` or
 * `auto:…` — into the same ACTION_START intent the app's Connect
 * button sends (3.2.16, #50). The QS tile, Tasker and the boot
 * receiver used to look the id up among profiles only, so a selected
 * chain connected ONE server directly (the notification showed the
 * single server — a privacy surprise) and a selected Auto entry did
 * nothing at boot. Returns null when the selection cannot be
 * resolved; callers keep their own fallback (tile/Tasker: fastest
 * five, boot: do nothing).
 *
 * The Auto branch mirrors LiteViewModel.connectToAuto exactly: the
 * group's members minus Aether/custom profiles (buildAutoSelect
 * refuses the whole group when one member does not build); one
 * member is a plain direct connect, several go through the
 * autoselect session. A chain's Aether hop needs no flag — the
 * service spots the aether:// link in the list itself (3.2.13).
 */
object StartIntent {

    /**
     * 1.0.7 (D-1): suspend — the DataStore reads used to runBlocking
     * on the caller's thread (main, in the Tasker receiver path).
     */
    suspend fun build(context: Context, selectedId: String?): Intent? {
        if (selectedId.isNullOrEmpty()) return null
        val store = SettingsStore(context)
        val repo = ProfileRepository(context)
        val (testUrl, killSwitch) = store.testUrlNow() to store.killSwitchNow()
        val profiles = repo.loadProfiles()
        val links: List<String>
        var autoSelect = false
        var autoId: String? = null
        var aether = false
        var displayName: String? = null
        when {
            selectedId.startsWith("chain:") -> {
                val chain = repo.loadChains()
                    .firstOrNull { "chain:${it.id}" == selectedId } ?: return null
                // 1.0.6 (C-11): a missing member used to shorten the
                // chain silently (mapNotNull) — traffic then took
                // fewer hops than the user defined. Like
                // XrayConfig.buildChain, refuse the whole chain when
                // any hop cannot be resolved.
                val resolved = chain.memberIds.map { id ->
                    profiles.firstOrNull { it.id == id }?.link ?: return null
                }
                links = resolved
                if (links.size < 2) return null
            }
            AutoSelectIds.isAuto(selectedId) -> {
                val groupKey = try {
                    AutoSelectIds.groupKeyOf(selectedId)
                } catch (_: IllegalArgumentException) {
                    return null
                }
                // 1.0.11: a stored auto id may still carry the
                // pre-1.0.11 URL key (boot/tile paths run without the
                // ViewModel migration) — resolve it to the
                // subscription id first; the label lookup below
                // already accepts both forms.
                val resolvedKey = when (groupKey) {
                    "__all__", "" -> groupKey
                    else -> repo.loadSubscriptions()
                        .firstOrNull { it.id == groupKey }?.id
                        ?: repo.loadSubscriptions()
                            .firstOrNull { it.url == groupKey }?.id
                        ?: groupKey
                }
                val members = profilesForGroup(profiles, resolvedKey)
                    .filter { !it.isAether && it.proto != "custom" }
                if (members.isEmpty()) {
                    // 1.0.20: an Auto group holding only Aether
                    // profiles used to do nothing at boot/tile, while
                    // a single Aether profile connects fine — route
                    // the lone Aether member through the Aether path.
                    val aetherOnly = profilesForGroup(profiles, resolvedKey)
                        .filter { it.isAether }
                    if (aetherOnly.size == 1) {
                        links = listOf(aetherOnly[0].link)
                        aether = true
                    } else {
                        return null
                    }
                } else if (members.size == 1) {
                    links = listOf(members[0].link)
                } else {
                    links = members.map { it.link }
                    autoSelect = true
                    // 1.0.20: pass the RESOLVED (migrated) id — the
                    // stored one may still be the pre-1.0.11 URL key,
                    // and Auto picks/state keyed by it never matched.
                    autoId = AutoSelectIds.ofGroup(resolvedKey)
                    displayName = context.getString(
                        R.string.auto_card_title,
                        groupLabel(context, repo, groupKey),
                    )
                }
            }
            else -> {
                val profile = profiles.firstOrNull { it.id == selectedId } ?: return null
                links = listOf(profile.link)
                aether = profile.isAether
            }
        }
        return Intent(context, LiteVpnService::class.java).apply {
            action = LiteVpnService.ACTION_START
            if (links.size == 1) {
                putExtra(LiteVpnService.EXTRA_LINK, links[0])
            } else {
                putStringArrayListExtra(LiteVpnService.EXTRA_LINKS, ArrayList(links))
            }
            putExtra(LiteVpnService.EXTRA_TEST_URL, testUrl)
            putExtra(LiteVpnService.EXTRA_KILL_SWITCH, killSwitch)
            if (autoSelect) {
                putExtra(LiteVpnService.EXTRA_AUTO_SELECT, true)
                autoId?.let { putExtra(LiteVpnService.EXTRA_AUTO_ID, it) }
            }
            if (aether) putExtra(LiteVpnService.EXTRA_AETHER, true)
            displayName?.let { putExtra(LiteVpnService.EXTRA_NAME, it) }
        }
    }

    /** LiteViewModel.profilesForGroup, over a loaded list. */
    private fun profilesForGroup(profiles: List<Profile>, groupKey: String): List<Profile> =
        if (groupKey == "__all__") profiles
        else profiles.filter { it.subscriptionId == groupKey }

    /** LiteViewModel.groupLabel, over loaded subscriptions. */
    private fun groupLabel(context: Context, repo: ProfileRepository, groupKey: String): String =
        when (groupKey) {
            "__all__" -> context.getString(R.string.servers_group_all)
            "" -> context.getString(R.string.servers_group_manual)
            else -> repo.loadSubscriptions().firstOrNull { it.id == groupKey }?.displayName
                ?: repo.loadSubscriptions().firstOrNull { it.url == groupKey }?.displayName
                ?: groupKey.substringAfter("://").substringBefore("/")
        }
}
