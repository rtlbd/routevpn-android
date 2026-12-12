/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.ui

import org.amnezia.awg.R
import org.amnezia.awg.account.api.ApiResult
import org.amnezia.awg.account.api.ErrorCodes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.lang.reflect.Modifier

class ApiErrorMessagesTest {
    private val allCodes = ErrorCodes::class.java.declaredFields
        .filter { Modifier.isStatic(it.modifiers) && it.type == String::class.java }
        .map { it.get(null) as String }

    @Test
    fun everyContractCodeHasItsOwnMessage() {
        assertTrue(allCodes.size >= 19)
        for (code in allCodes) assertTrue(code, ApiErrorMessages.isKnown(code))
    }

    @Test
    fun outcomesWithoutACode() {
        assertEquals(R.string.api_error_network, ApiErrorMessages.forResult(ApiResult.NetworkError(IOException())))
        assertEquals(R.string.api_error_unexpected, ApiErrorMessages.forResult(ApiResult.UnexpectedResponse(500, null)))
        assertEquals(R.string.api_error_unexpected, ApiErrorMessages.forCode("SOMETHING_NEW"))
    }

    @Test
    fun retry() {
        assertTrue(ApiErrorMessages.isRetryable(ApiResult.NetworkError(IOException())))
        assertTrue(ApiErrorMessages.isRetryable(ApiResult.UnexpectedResponse(503, null)))
        assertTrue(ApiErrorMessages.isRetryable(ApiResult.Failure(0, ErrorCodes.CONNECTION_NOT_READY, null)))
        assertTrue(ApiErrorMessages.isRetryable(ApiResult.Failure(500, "internal", null)))
        assertFalse(ApiErrorMessages.isRetryable(ApiResult.Failure(401, ErrorCodes.INVALID_CREDENTIALS, null)))
        assertFalse(ApiErrorMessages.isRetryable(ApiResult.Failure(409, ErrorCodes.DEVICE_LIMIT_REACHED, null)))
    }
}
