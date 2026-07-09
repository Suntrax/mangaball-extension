package com.blissless.mangaball

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Empty BroadcastReceiver that exists only to be discovered by the
 * MangaClient app. MangaClient scans installed packages for receivers
 * registered with the `com.blissless.mangaclient.EXTENSION_BEACON`
 * action; finding one tells MangaClient that this package is a manga
 * scraper extension.
 */
class ExtensionBeaconReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
        // No-op — exists only to be discoverable.
    }
}
