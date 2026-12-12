/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.account.api

import retrofit2.Call
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.HTTP
import retrofit2.http.POST
import retrofit2.http.Path

/**
 * The RouteVPN API (docs/api/backend-prompt.md). Paths are relative to the `/v1/` base URL.
 * Requests under `auth/` are sent without the access token; every other request gets it from
 * [org.amnezia.awg.account.session.SessionManager].
 */
interface RouteApi {
    @POST("auth/identify")
    suspend fun identify(@Body body: IdentifyRequest): IdentifyResponse

    @POST("auth/login")
    suspend fun login(@Body body: LoginRequest): TokenPairDto

    @POST("auth/card")
    suspend fun loginWithCard(@Body body: CardLoginRequest): TokenPairDto

    @POST("auth/register")
    suspend fun register(@Body body: RegisterRequest)

    @POST("auth/resend-otp")
    suspend fun resendOtp(@Body body: ResendOtpRequest)

    @POST("auth/verify-email")
    suspend fun verifyEmail(@Body body: VerifyEmailRequest): TokenPairDto

    @POST("auth/logout")
    suspend fun logout(@Body body: LogoutRequest)

    @POST("auth/forgot-password")
    suspend fun forgotPassword(@Body body: ForgotPasswordRequest)

    @POST("auth/reset-password")
    suspend fun resetPassword(@Body body: ResetPasswordRequest)

    @GET("me")
    suspend fun me(): MeDto

    @POST("account/redeem-card")
    suspend fun redeemCard(@Body body: RedeemCardRequest): SubscriptionDto

    @HTTP(method = "DELETE", path = "account", hasBody = true)
    suspend fun deleteAccount(@Body body: DeleteAccountRequest)

    @GET("subscription")
    suspend fun subscription(): SubscriptionDto

    @GET("locations")
    suspend fun locations(): LocationsDto

    @POST("vpn/config")
    suspend fun vpnConfig(@Body body: VpnConfigRequest): VpnConfigDto

    @GET("devices")
    suspend fun devices(): DevicesDto

    @HTTP(method = "DELETE", path = "devices/{id}")
    suspend fun removeDevice(@Path("id") id: String)

    @GET("app/config")
    suspend fun appConfig(): AppConfigDto
}

/** Blocking refresh call, used from OkHttp's authenticator thread. */
interface RefreshApi {
    @POST("auth/refresh")
    fun refresh(@Body body: RefreshRequest): Call<TokenPairDto>
}
