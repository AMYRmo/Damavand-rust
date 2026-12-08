package com.amyrmo.damavand.lite.root

import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit

/**
 * Owns one bounded root command. Neither inherited stdout nor output volume
 * extends its deadline. Ported verbatim from PattNG's RootProcessRunner
 * (3.2.10); only the package changed.
 */
internal object RootProcessRunner {
    data class Outcome(val code: Int, val output: String)

    /**
     * 1.0.20 (audit): Kotlin cannot resolve java.lang.Process.pid() /
     * Process.toHandle() from this codebase, so the pid comes from
     * reflection on the public pid() method (Android API 26+).
     */
    private fun processPid(process: Process): Long? = runCatching {
        (process.javaClass.getMethod("pid").invoke(process) as? Number)?.toLong()
    }.getOrNull()

    /** pgrp of [pid] from /proc/<pid>/stat (field 5 after the comm parens), or null. */
    private fun processGroup(pid: Int): Int? {
        val stat = runCatching { java.io.File("/proc/$pid/stat").readText() }.getOrNull()
            ?: return null
        val rest = stat.substringAfterLast(')').trim().split(' ')
        // rest[0] = state (3), rest[1] = ppid (4), rest[2] = pgrp (5)
        return rest.getOrNull(2)?.toIntOrNull()
    }

    /**
     * 1.0.20 (audit): android.system.Os.killpg does not exist, so the
     * group is killed by scanning /proc for members of [pgid] and
     * signalling each with the public Os.kill. The group leader
     * itself is a member, so it dies with the group.
     * 1.0.21 (audit): this only ever worked for app-UID processes —
     * after su elevates to root, /proc/<pid>/stat is unreadable from
     * the app (hidepid plus root-owned) and Os.kill to a root-owned
     * process fails with EPERM, so this silently killed nothing for
     * the only callers (RootShell, RootManager, both su -c ...).
     * The timeout path below therefore falls back to a fresh `su`
     * ([killProcessGroupAsRoot]); this stays as the first attempt
     * because it can still reach the app-UID su client itself.
     */
    private fun killProcessGroup(pgid: Int, sig: Int) {
        val pids = java.io.File("/proc").listFiles()
            ?.mapNotNull { it.name.toIntOrNull() } ?: return
        for (pid in pids) {
            if (processGroup(pid) == pgid) {
                runCatching { android.system.Os.kill(pid, sig) }
            }
        }
    }

    /**
     * Kill process group [pgid] as root: a fresh `su` runs the kill,
     * so hidepid and the app UID's EPERM do not apply. `kill -s TERM
     * -- -<pgid>` signals the whole group (the leading dash is the
     * group, `--` keeps it from parsing as an option). Bounded — a
     * su that never answers is destroyed instead of hanging the
     * caller. Returns true when the su kill command itself ran
     * (exit 0); whether the group actually died is the caller's
     * waitFor check, as with the app-UID attempt above.
     */
    private fun killProcessGroupAsRoot(pgid: Int, sig: Int): Boolean {
        val sigName = if (sig == android.system.OsConstants.SIGKILL) "KILL" else "TERM"
        return try {
            val proc = ProcessBuilder(listOf("su", "-c", "kill -s $sigName -- -$pgid"))
                .redirectErrorStream(true).start()
            if (!proc.waitFor(5, TimeUnit.SECONDS)) {
                proc.destroyForcibly()
                proc.waitFor(2, TimeUnit.SECONDS)
                false
            } else {
                proc.exitValue() == 0
            }
        } catch (_: Exception) {
            false
        }
    }

    fun run(command: List<String>, timeoutMillis: Long, outputLimit: Int = 65536): Outcome {
        // 1.0.20 (audit): run `su` in its own session (setsid), so a
        // timeout can kill the WHOLE root process group — the old code
        // only destroyed the su client and orphaned the root shell,
        // hev and the OOM-guard loop. If setsid is missing, fall back
        // to the plain command (and never group-kill — the child would
        // share OUR process group then).
        var inOwnSession = false
        val process = try {
            ProcessBuilder(listOf("setsid") + command).redirectErrorStream(true).start()
                .also { inOwnSession = true }
        } catch (_: Exception) {
            ProcessBuilder(command).redirectErrorStream(true).start()
        }
        val captured = ByteArrayOutputStream()
        val buffer = ByteArray(4096)
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        var code = -1
        try {
            // Process.waitFor(timeout, unit) is API 26. Polling supports API 24–25 too.
            // Read only available bytes: a detached helper may retain stdout after su exits.
            while (System.nanoTime() < deadline) {
                val available = process.inputStream.available()
                if (available > 0) {
                    val size = process.inputStream.read(buffer, 0, minOf(buffer.size, available))
                    val remaining = outputLimit - captured.size()
                    if (size > 0 && remaining > 0) captured.write(buffer, 0, minOf(size, remaining))
                }
                try {
                    code = process.exitValue()
                    if (process.inputStream.available() == 0) break
                } catch (_: IllegalThreadStateException) {
                    if (available == 0) Thread.sleep(10)
                }
            }
        } finally {
            // The timeout was hit: kill it, and confirm it died.
            // 1.0.7 (A-12): the old code only destroyed it — a process
            // that ignores SIGTERM stayed alive as a zombie, holding
            // the listener and the iptables rules the root proxy was
            // meant to clean up.
            if (code == -1 && process.isAlive) {
                var groupDead = false
                if (inOwnSession) {
                    // setsid made su the group leader: its pid IS the
                    // pgid. SIGTERM the whole group first.
                    val pid = processPid(process)
                    if (pid != null && pid > 0) {
                        killProcessGroup(pid.toInt(), android.system.OsConstants.SIGTERM)
                        groupDead = process.waitFor(2, TimeUnit.SECONDS)
                        if (!groupDead) {
                            killProcessGroup(pid.toInt(), android.system.OsConstants.SIGKILL)
                            groupDead = process.waitFor(2, TimeUnit.SECONDS)
                        }
                        // 1.0.21 (audit): the app-UID kills above
                        // cannot reach the root members of the group
                        // (unreadable /proc, EPERM) — a hung root
                        // script survived the 30 s runner timeout and
                        // the setup raced on into a rollback. Retry
                        // the group kill as root, where it can land.
                        if (!groupDead) {
                            killProcessGroupAsRoot(pid.toInt(), android.system.OsConstants.SIGTERM)
                            groupDead = process.waitFor(2, TimeUnit.SECONDS)
                            if (!groupDead) {
                                killProcessGroupAsRoot(pid.toInt(), android.system.OsConstants.SIGKILL)
                                groupDead = process.waitFor(2, TimeUnit.SECONDS)
                            }
                        }
                        if (!groupDead) {
                            android.util.Log.w(
                                "RootProcessRunner",
                                "root process group $pid survived SIGTERM and SIGKILL; " +
                                    "only the inner toybox timeout can still end it",
                            )
                        }
                    }
                }
                if (!groupDead) {
                    process.destroy()
                    if (!process.waitFor(2, TimeUnit.SECONDS)) {
                        process.destroyForcibly()
                        if (!process.waitFor(2, TimeUnit.SECONDS)) {
                            android.util.Log.w("RootProcessRunner", "process survived SIGKILL")
                        }
                    }
                }
            }
            process.inputStream.close()
            process.outputStream.close()
            process.errorStream.close()
        }
        return Outcome(code, captured.toString("UTF-8"))
    }
}
