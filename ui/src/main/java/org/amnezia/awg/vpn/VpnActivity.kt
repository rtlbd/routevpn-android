/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.vpn

import android.os.Bundle
import org.amnezia.awg.R
import org.amnezia.awg.ui.RouteVpnActivity

/**
 * VPN home: connect button, status, server location (Vpn/Connecting/Connected/Expired/Countries designs).
 *
 * STUB from the foundation step: shows only its title until the feature is built.
 */
class VpnActivity : RouteVpnActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_vpn)
        applySystemBarInsets(findViewById(R.id.vpn_root))
    }
}
