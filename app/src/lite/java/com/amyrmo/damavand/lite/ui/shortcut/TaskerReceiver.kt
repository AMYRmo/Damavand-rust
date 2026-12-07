package com.amyrmo.damavand.lite.ui.shortcut

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.text.TextUtils
import com.amyrmo.damavand.lite.AppLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * The Tasker plugin's receiver (3.2.11, PattNG receiver/TaskerReceiver):
 * Tasker fires the setting, and this starts or stops the service for
 * the profile the setting names — the default guid means the selected
 * one, any other guid the profile with that id.
 */
class TaskerReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        // 1.0.7 (D-1): no runBlocking on the receiver thread —
        // onReceive has a ~10 s ANR budget and the DataStore reads
        // in TaskerLauncher.start can block it. goAsync() + an IO
        // coroutine instead.
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val bundle = intent?.getBundleExtra(TaskerLauncher.TASKER_EXTRA_BUNDLE)
                // 1.0.20 (audit): getBoolean(key, false) returns false
                // for a MISSING key — the old null check never fired
                // and a bundle without the switch key stopped the
                // tunnel. A missing key means "do nothing".
                if (bundle == null || !bundle.containsKey(TaskerLauncher.TASKER_EXTRA_BUNDLE_SWITCH)) {
                    return@launch
                }
                val switch = bundle.getBoolean(TaskerLauncher.TASKER_EXTRA_BUNDLE_SWITCH, false)
                val guid = bundle.getString(TaskerLauncher.TASKER_EXTRA_BUNDLE_GUID).orEmpty()

                if (TextUtils.isEmpty(guid)) {
                    return@launch
                } else if (switch) {
                    TaskerLauncher.start(
                        context,
                        if (guid == TaskerLauncher.TASKER_DEFAULT_GUID) null else guid
                    )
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
