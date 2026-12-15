package com.lemigeo.iam.security

import com.lemigeo.iam.domain.AccessCodes
import com.lemigeo.iam.repo.AppServiceRepository
import com.lemigeo.iam.repo.UserRepository
import com.fasterxml.jackson.databind.ObjectMapper
import jakarta.servlet.http.HttpServletResponse
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.security.config.annotation.web.builders.HttpSecurity
import org.springframework.security.config.http.SessionCreationPolicy
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.security.web.SecurityFilterChain
import org.springframework.web.cors.CorsConfiguration
import org.springframework.web.cors.CorsConfigurationSource
import org.springframework.web.cors.UrlBasedCorsConfigurationSource
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter

/**
 * passwordEncoder 는 웹 서버 없이 실행하는 bootstrap 프로필에서도 필요하다.
 * HttpSecurity 가 필요한 필터 체인과 CORS 설정은 서블릿 웹 애플리케이션일 때만 만든다
 * (web-application-type: none 이면 HttpSecurity 빈이 없어 기동이 실패한다).
 */
@Configuration
class SecurityConfig {

    @Bean
    fun passwordEncoder(): PasswordEncoder = BCryptPasswordEncoder()

    /**
     * 브라우저 클라이언트(다른 출처의 웹 페이지)가 IAM API 를 부를 수 있게 허용할 출처. 쉼표로 구분한다.
     * 비어 있으면 CORS 를 허용하지 않는다(같은 출처 또는 개발 서버 프록시만 사용).
     * Bearer 토큰 API 라 쿠키를 쓰지 않으므로 credentials 는 허용하지 않는다.
     */
    @Bean
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    fun corsConfigurationSource(@Value("\${iam.cors.allowed-origins:}") originsProperty: String): CorsConfigurationSource {
        val origins = originsProperty.split(",").map { it.trim() }.filter { it.isNotEmpty() }
        val source = UrlBasedCorsConfigurationSource()
        if (origins.isNotEmpty()) {
            val cors = CorsConfiguration().apply {
                allowedOrigins = origins
                allowedMethods = listOf("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS")
                allowedHeaders = listOf("Authorization", "Content-Type")
                exposedHeaders = listOf("Retry-After")
                allowCredentials = false
                maxAge = 3600
            }
            source.registerCorsConfiguration("/api/**", cors)
        }
        return source
    }

    @Bean
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    fun filterChain(
        http: HttpSecurity,
        jwt: JwtService,
        users: UserRepository,
        services: AppServiceRepository,
        mapper: ObjectMapper,
    ): SecurityFilterChain {
        fun writeError(res: HttpServletResponse, status: HttpStatus, code: String) {
            res.status = status.value()
            res.contentType = MediaType.APPLICATION_JSON_VALUE
            res.writer.write(mapper.writeValueAsString(mapOf("error" to code)))
        }
        http
            .cors { } // 출처 허용은 corsConfigurationSource (iam.cors.allowed-origins)
            .csrf { it.disable() } // 쿠키 세션을 쓰지 않는 Bearer 토큰 API
            .httpBasic { it.disable() }
            .formLogin { it.disable() }
            .logout { it.disable() }
            .sessionManagement { it.sessionCreationPolicy(SessionCreationPolicy.STATELESS) }
            .authorizeHttpRequests {
                it.requestMatchers(
                    "/api/auth/register", "/api/auth/login", "/api/auth/refresh", "/api/auth/logout",
                    "/api/auth/verify-email", "/api/auth/resend-verification",
                    "/api/auth/forgot-password", "/api/auth/reset-password",
                    "/api/invitations/preview", "/api/invitations/accept",
                ).permitAll()
                    .requestMatchers("/error").permitAll()
                    .requestMatchers("/swagger-ui.html", "/swagger-ui/**", "/v3/api-docs/**").permitAll()
                    // 관리 API 는 IAM 서비스 권한이 있어야 한다 (조직, 유저, 서비스, 플랜 등 IAM 의 모든 관리 기능)
                    .requestMatchers("/api/admin/**").hasAuthority(AccessCodes.authority(AccessCodes.IAM_SERVICE))
                    .anyRequest().authenticated()
            }
            .exceptionHandling {
                it.authenticationEntryPoint { _, res, _ -> writeError(res, HttpStatus.UNAUTHORIZED, "unauthorized") }
                it.accessDeniedHandler { _, res, _ -> writeError(res, HttpStatus.FORBIDDEN, "forbidden") }
            }
            .addFilterBefore(JwtAuthFilter(jwt, users, services), UsernamePasswordAuthenticationFilter::class.java)
        return http.build()
    }
}
