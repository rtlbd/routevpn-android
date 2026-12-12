/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.ui

import android.app.Activity
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.amnezia.awg.R
import org.amnezia.awg.navigation.Navigation

/**
 * The "update required" dialog of the RouteVPN screens (`/app/config` `min_version_code` above this
 * build). It cannot be dismissed: Update opens [url] (https only) and closes the screen, because
 * this version is no longer supported.
 */
object UpdatePrompt {
    fun show(activity: Activity, url: String?): AlertDialog =
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.routevpn_update_required_title)
            .setMessage(R.string.routevpn_update_required_message)
            .setCancelable(false)
            .setPositiveButton(R.string.routevpn_update_action) { _, _ ->
                if (!Navigation.openUrl(activity, url)) {
                    Toast.makeText(activity, R.string.routevpn_open_link_failed, Toast.LENGTH_LONG).show()
                }
                activity.finish()
            }
            .show()
}
