package de.wlanbruecke.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Startet den Hintergrund-Empfang nach Handy-Neustart und App-Update wieder. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED &&
            intent.action != Intent.ACTION_MY_PACKAGE_REPLACED
        ) return
        val config = BridgeConfig(context)
        if (config.backgroundServiceEnabled && config.isPaired) {
            // Verweigert Android den Start, holt ihn das nächste Öffnen der App nach.
            runCatching { BridgeBackgroundService.start(context) }
        }
    }
}
