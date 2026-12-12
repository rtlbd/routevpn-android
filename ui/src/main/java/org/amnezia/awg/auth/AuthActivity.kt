/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.auth

import android.os.Bundle
import org.amnezia.awg.R
import org.amnezia.awg.ui.RouteVpnActivity

/**
 * Login, registration, email code and password reset (Main/Password/CardError/Register/Otp/Forgot/Reset designs).
 *
 * STUB from the foundation step: shows only its title until the feature is built.
 */
class AuthActivity : RouteVpnActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_auth)
        applySystemBarInsets(findViewById(R.id.auth_root))
    }
}
