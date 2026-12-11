package com.lemigeo.iam.web

import com.lemigeo.iam.repo.AppServiceRepository
import com.lemigeo.iam.repo.UserRepository
import com.lemigeo.iam.security.AuthPrincipal
import com.lemigeo.iam.service.AccountService
import com.lemigeo.iam.service.ApiException
import com.lemigeo.iam.service.AuthService
import com.lemigeo.iam.service.TokenPair
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.tags.Tag
import jakarta.validation.Valid
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.http.converter.HttpMessageNotReadableException
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.MethodArgumentNotValidException
import org.springframework.web.bind.annotation.*

@Tag(name = "Auth", description = "가입, 로그인, 토큰 갱신, 로그아웃")
@RestController
@RequestMapping("/api/auth")
class AuthController(private val auth: AuthService, private val accounts: AccountService) {

    @Operation(summary = "가입", description = "가입 후 인증 메일이 발송된다. 이메일 인증 전에는 로그인할 수 없다.")
    @PostMapping("/register")
    @ResponseStatus(HttpStatus.CREATED)
    fun register(@Valid @RequestBody req: RegisterRequest): UserResponse =
        UserResponse.of(auth.register(req.email, req.password))

    @Operation(summary = "로그인", description = "이메일 인증이 완료된 계정만 로그인할 수 있다(403 email_not_verified). 응답의 accessToken 을 Swagger 우측 상단 Authorize 에 입력하면 보호된 API 를 호출할 수 있다.")
    @PostMapping("/login")
    fun login(@Valid @RequestBody req: LoginRequest): TokenPair = auth.login(req.email, req.password)

    @Operation(summary = "이메일 인증", description = "메일 링크의 token 값을 전달한다. 토큰은 1회용이다.")
    @PostMapping("/verify-email")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun verifyEmail(@Valid @RequestBody req: TokenRequest) = accounts.verifyEmail(req.token)

    @Operation(summary = "인증 메일 재발송", description = "계정 존재 여부와 관계없이 항상 204 를 반환한다. 이전 링크는 무효가 된다.")
    @PostMapping("/resend-verification")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun resendVerification(@Valid @RequestBody req: EmailRequest) = accounts.resendVerification(req.email)

    @Operation(summary = "비밀번호 재설정 메일 요청", description = "계정 존재 여부와 관계없이 항상 204 를 반환한다.")
    @PostMapping("/forgot-password")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun forgotPassword(@Valid @RequestBody req: EmailRequest) = accounts.forgotPassword(req.email)

    @Operation(summary = "비밀번호 재설정", description = "성공하면 모든 기기에서 로그아웃되고 계정 잠금이 해제된다. 토큰은 1회용이다.")
    @PostMapping("/reset-password")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun resetPassword(@Valid @RequestBody req: ResetPasswordRequest) = accounts.resetPassword(req.token, req.newPassword)

    @Operation(summary = "토큰 갱신", description = "refresh token 은 1회용이다. 응답의 새 refresh token 으로 교체해야 한다.")
    @PostMapping("/refresh")
    fun refresh(@Valid @RequestBody req: RefreshRequest): TokenPair = auth.refresh(req.refreshToken)

    @Operation(summary = "로그아웃", description = "제시한 refresh token 의 로그인 계열을 폐기한다.")
    @PostMapping("/logout")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun logout(@Valid @RequestBody req: RefreshRequest) = auth.logout(req.refreshToken)

    @Operation(summary = "모든 기기에서 로그아웃")
    @SecurityRequirement(name = "bearerAuth")
    @PostMapping("/logout-all")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun logoutAll(@Parameter(hidden = true) @AuthenticationPrincipal principal: AuthPrincipal) = auth.logoutAll(principal.id)
}

@Tag(name = "Me", description = "내 정보")
@RestController
@RequestMapping("/api")
class MeController(private val users: UserRepository, private val services: AppServiceRepository) {

    @Operation(summary = "내 정보")
    @SecurityRequirement(name = "bearerAuth")
    @GetMapping("/me")
    fun me(@Parameter(hidden = true) @AuthenticationPrincipal principal: AuthPrincipal): UserResponse =
        UserResponse.of(users.findById(principal.id).orElseThrow { ApiException(HttpStatus.UNAUTHORIZED, "unauthorized") })

    @Operation(summary = "내 서비스 권한", description = "역할로 받은 서비스 코드 목록. IAM 이 있으면 /api/admin 을 사용할 수 있다.")
    @SecurityRequirement(name = "bearerAuth")
    @GetMapping("/me/services")
    fun myServices(@Parameter(hidden = true) @AuthenticationPrincipal principal: AuthPrincipal): List<String> =
        services.findGrantedServiceCodes(principal.id.toString()).sorted()
}

@RestControllerAdvice
class ErrorHandler {

    @ExceptionHandler(ApiException::class)
    fun api(e: ApiException): ResponseEntity<Map<String, String>> =
        ResponseEntity.status(e.status).body(mapOf("error" to e.code))

    @ExceptionHandler(MethodArgumentNotValidException::class, HttpMessageNotReadableException::class)
    fun invalid(e: Exception): ResponseEntity<Map<String, String>> =
        ResponseEntity.badRequest().body(mapOf("error" to "invalid_request"))
}
