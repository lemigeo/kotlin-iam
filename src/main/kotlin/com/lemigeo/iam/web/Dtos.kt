package com.lemigeo.iam.web

import com.lemigeo.iam.domain.User
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.constraints.Email
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Size
import java.time.Instant
import java.util.UUID

data class RegisterRequest(
    @field:Schema(example = "me@example.com") @field:NotBlank @field:Email @field:Size(max = 254) val email: String,
    @field:Schema(example = "password-1234", description = "10~72자") @field:Size(min = 10, max = 72) val password: String,
)

data class LoginRequest(
    @field:Schema(example = "me@example.com") @field:NotBlank val email: String,
    @field:Schema(example = "password-1234") @field:NotBlank val password: String,
)
data class RefreshRequest(@field:NotBlank val refreshToken: String)

data class EmailRequest(@field:Schema(example = "me@example.com") @field:NotBlank val email: String)

data class TokenRequest(@field:NotBlank val token: String)

data class ResetPasswordRequest(
    @field:NotBlank val token: String,
    @field:Schema(example = "new-password-1234", description = "10~72자") @field:Size(min = 10, max = 72) val newPassword: String,
)

data class UserResponse(val id: UUID, val email: String, val emailVerified: Boolean, val createdAt: Instant) {
    companion object {
        fun of(u: User) = UserResponse(u.id, u.email, u.emailVerified, u.createdAt)
    }
}
