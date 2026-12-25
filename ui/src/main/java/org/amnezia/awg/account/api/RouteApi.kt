/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.account.api

import kotlinx.serialization.json.JsonElement
import retrofit2.Call
import retrofit2.Response
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.HTTP
import retrofit2.http.Header
import retrofit2.http.PATCH
import retrofit2.http.POST
import retrofit2.http.Path
import retrofit2.http.Query

/**
 * The RouteVPN Core API (docs/api/core-api.md). Paths are relative to the `/api/v1/` base URL.
 * Requests under `auth/` (except `auth/logout`), `app/config` and `app/pages/` are sent without the access
 * token; every other request gets it from [org.amnezia.awg.account.session.SessionManager].
 */
interface RouteApi {
    @POST("auth/identify")
    suspend fun identify(@Body body: IdentifyRequest): Envelope<IdentifyResponse>

    @POST("auth/login")
    suspend fun login(@Body body: Credentials): Envelope<LoginResult>

    @POST("auth/register")
    suspend fun register(@Body body: Credentials)

    @POST("auth/resend-code")
    suspend fun resendCode(@Body body: ResendCodeRequest)

    /** 200 with tokens, or 204 when the account must sign in with its password. */
    @POST("auth/verify-email/code")
    suspend fun verifyEmailCode(@Body body: EmailCodeRequest): Response<Envelope<TokenPairDto>>

    /** Revokes the session of the access token it is sent with. */
    @POST("auth/logout")
    suspend fun logout()

    @POST("auth/forgot-password")
    suspend fun forgotPassword(@Body body: ForgotPasswordRequest)

    @POST("auth/reset-password/code")
    suspend fun resetPassword(@Body body: ResetPasswordCodeRequest)

    @POST("cards/activate")
    suspend fun activateCard(@Body body: CardActivateRequest): Envelope<CardActivationDto>

    @GET("profile")
    suspend fun profile(): Envelope<ProfileDto>

    /** `GET /profile` with the access token of a sign-in that is not stored yet. */
    @GET("profile")
    suspend fun profileWith(@Header("Authorization") authorization: String): Envelope<ProfileDto>

    @PATCH("profile")
    suspend fun updateProfile(@Body body: ProfilePatch): Envelope<ProfileDto>

    @POST("profile/delete")
    suspend fun deleteAccount(@Body body: DeleteAccountRequest)

    @GET("subscriptions/current")
    suspend fun currentSubscription(): CurrentSubscriptionEnvelope

    /** Newest first; with `limit=1`, the last subscription, ended or not. */
    @GET("subscriptions")
    suspend fun subscriptions(@Query("limit") limit: Int): Envelope<List<CoreSubscriptionDto>>

    @POST("cards/redeem")
    suspend fun redeemCard(@Body body: CardRedeemRequest): Envelope<CardRedemptionDto>

    @GET("devices")
    suspend fun devices(): Envelope<List<CoreDeviceDto>>

    @POST("devices")
    suspend fun registerDevice(@Body body: DeviceCreateRequest): Envelope<CoreDeviceDto>

    @HTTP(method = "DELETE", path = "devices/{id}")
    suspend fun removeDevice(@Path("id") id: String)

    @GET("vpn/servers")
    suspend fun servers(): Envelope<List<VpnServerDto>>

    @POST("vpn/connect")
    suspend fun connect(@Body body: ConnectRequest): Envelope<ConnectionDto>

    @GET("vpn/connections/{id}")
    suspend fun connection(@Path("id") id: String): Envelope<ConnectionDto>

    /**
     * The device's fleet network profile. Answers `304` with no body when [ifNoneMatch] (the stored
     * `ETag`, left out when null) still matches. Call it only through
     * `org.amnezia.awg.account.network.NetworkProfileRepository` (single flight, rate budget).
     */
    @GET("devices/{id}/network")
    suspend fun deviceNetwork(
        @Path("id") deviceId: String,
        @Header("If-None-Match") ifNoneMatch: String?,
    ): Response<Envelope<NetworkProfileDto>>

    /** Public. Call it only through `org.amnezia.awg.appinfo.AppInfoRepository` (TTL, single flight). */
    @GET("app/config")
    suspend fun appConfig(@Query("platform") platform: String): Envelope<AppConfigDto>

    /**
     * Public: the FAQ, privacy policy or terms; `404` when it is not written. Checked by
     * `PageParser`. Call it only through `org.amnezia.awg.pages.PageRepository`.
     */
    @GET("app/pages/{page}")
    suspend fun appPage(@Path("page") page: String): Envelope<JsonElement>
}

/** Blocking refresh call, used from OkHttp's authenticator thread. */
interface RefreshApi {
    @POST("auth/refresh")
    fun refresh(@Body body: RefreshRequest): Call<Envelope<TokenPairDto>>
}
