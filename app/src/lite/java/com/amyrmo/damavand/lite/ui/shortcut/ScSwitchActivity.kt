package com.amyrmo.damavand.lite.ui.shortcut

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.LaunchedEffect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Shortcut: toggle the VPN (3.2.11, PattNG ui/shortcut/ScSwitchActivity).
 * Runs, stops a running service or starts a stopped one, and ends —
 * nothing is shown. The translucent theme keeps it invisible.
 */
class ScSwitchActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            LaunchedEffect(Unit) {
                moveTaskToBack(true)
                if (TaskerLauncher.isRunning(this@ScSwitchActivity)) {
                    TaskerLauncher.stop(this@ScSwitchActivity)
                } else {
                    // 1.0.20 (audit): TaskerLauncher.start does
                    // DataStore + disk reads — off the main thread.
                    withContext(Dispatchers.IO) {
                        TaskerLauncher.start(this@ScSwitchActivity, null)
                    }
                }
                finish()
            }
        }
    }
}
