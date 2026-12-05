package io.github.jerryskywalker.ainotify.wear

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class MockPushReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == "io.github.jerryskywalker.ainotify.WEAR_PUSH_WAKEUP") {
            WatchSyncWorker.enqueue(context)
        }
    }
}
