package com.treader.pdf.ui.settings

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import android.widget.Toast

/**
 * "Allow all files access" (`MANAGE_EXTERNAL_STORAGE`).
 *
 * Some providers (Chrome downloads, WhatsApp media, third-party file managers) only hand
 * out a temporary, non-persistable read grant. All-files access lets T-reader read those
 * documents straight from storage, so they keep opening — and keep rendering — after the
 * app that sent them has been closed. It is granted from a system screen, not a runtime
 * dialog, so this helper opens the right one and reports the current state.
 */
object AllFilesAccess {

    /** True when T-reader may read arbitrary storage. Always true before Android 11. */
    fun isGranted(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.R || Environment.isExternalStorageManager()

    /** Opens the system screen where the user allows (or revokes) all-files access. */
    fun request(activity: Activity) {
        val candidates = ArrayList<Intent>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            candidates.add(
                Intent(
                    Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                    Uri.parse("package:${activity.packageName}")
                )
            )
            candidates.add(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
        }
        candidates.add(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.fromParts("package", activity.packageName, null)
            }
        )
        for (intent in candidates) {
            try {
                activity.startActivity(intent)
                return
            } catch (_: Exception) {
                // Try the next, less specific screen.
            }
        }
        Toast.makeText(activity, "Open Android Settings → Apps → T-reader", Toast.LENGTH_LONG).show()
    }
}
