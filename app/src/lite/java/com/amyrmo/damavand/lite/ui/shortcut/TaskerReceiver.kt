package com.amyrmo.damavand.lite.ui.shortcut

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.text.TextUtils
import com.amyrmo.damavand.lite.AppLog
import java.util.concurrent.Executors

/**
 * The Tasker plugin's receiver (3.2.11, PattNG receiver/TaskerReceiver):
 * Tasker fires the setting, and this starts or stops the service for
 * the profile the setting names — the default guid means the selected
 * one, any other guid the profile with that id.
 */
class TaskerReceiver : BroadcastReceiver() {

    companion object {
        // 1.0.20 (audit): each onReceive used to launch an independent
        // coroutine under a fresh scope, so two broadcasts (start
        // then stop) could execute in either order. One single thread
        // serialises them in arrival order.
        private val executor = Executors.newSingleThreadExecutor()
    }

    override fun onReceive(context: Context, intent: Intent?) {
        // 1.0.7 (D-1): no runBlocking on the receiver thread —
        // onReceive has a ~10 s ANR budget and the DataStore reads
        // in TaskerLauncher.start can block it. goAsync() + a worker
        // thread instead.
        val pending = goAsync()
        executor.execute {
            try {
                val bundle = intent?.getBundleExtra(TaskerLauncher.TASKER_EXTRA_BUNDLE)
                // 1.0.20 (audit): getBoolean(key, false) returns false
                // for a MISSING key — the old null check never fired
                // and a bundle without the switch key stopped the
                // tunnel. A missing key means "do nothing".
                if (bundle == null || !bundle.containsKey(TaskerLauncher.TASKER_EXTRA_BUNDLE_SWITCH)) {
                    return@execute
                }
                val switch = bundle.getBoolean(TaskerLauncher.TASKER_EXTRA_BUNDLE_SWITCH, false)
                val guid = bundle.getString(TaskerLauncher.TASKER_EXTRA_BUNDLE_GUID).orEmpty()

                // 1.0.20 (audit): an empty guid used to drop the
                // whole task — including a Stop task, which needs no
                // profile at all. Stop anyway; only a Start needs
                // a guid (and then empty means "use selected", the
                // same as TaskerLauncher.start("") does).
                if (TextUtils.isEmpty(guid)) {
                    if (!switch) TaskerLauncher.stop(context)
                    return@execute
                } else if (switch) {
                    // runBlocking on this worker thread: start() is
                    // suspend (DataStore reads), and the single
                    // executor thread is the serialiser — blocking
                    // it is what keeps start-then-stop in order.
                    kotlinx.coroutines.runBlocking {
                        TaskerLauncher.start(
                            context,
                            if (guid == TaskerLauncher.TASKER_DEFAULT_GUID) null else guid
                        )
                    }
                } else {
                    TaskerLauncher.stop(context)
                }
            } catch (e: Exception) {
                AppLog.w("TaskerReceiver", "error processing Tasker broadcast: ${e.message}")
            } finally {
                pending.finish()
            }
        }
    }
}
