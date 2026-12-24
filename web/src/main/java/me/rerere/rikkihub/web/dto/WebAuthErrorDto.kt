package me.rerere.rikkihub.web.dto

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable

@Serializable
data class WebAuthTokenRequest(
    val password: String,
)

@Serializable
data class WebAuthTokenResponse(
    val token: String,
    val expiresAt: Long,
)

@Serializable
data class ErrorResponse(
    val error: String,
    val code: Int,
    val errorCode: String? = null,
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val messageId: String? = null,
)
