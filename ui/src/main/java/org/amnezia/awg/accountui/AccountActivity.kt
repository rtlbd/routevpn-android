/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.accountui

import android.os.Bundle
import org.amnezia.awg.R
import org.amnezia.awg.ui.RouteVpnActivity

/**
 * Account menu: user, subscription, Devices, Settings, Help, Log out, Delete account (Account design).
 *
 * STUB from the foundation step: shows only its title until the feature is built.
 */
class AccountActivity : RouteVpnActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_account)
        applySystemBarInsets(findViewById(R.id.account_root))
    }
}
