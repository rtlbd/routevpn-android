/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.accountui

import android.os.Bundle
import org.amnezia.awg.R
import org.amnezia.awg.ui.RouteVpnActivity

/**
 * Devices of the account with Remove (Devices design).
 *
 * STUB from the foundation step: shows only its title until the feature is built.
 */
class DevicesActivity : RouteVpnActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_devices)
        applySystemBarInsets(findViewById(R.id.devices_root))
    }
}
