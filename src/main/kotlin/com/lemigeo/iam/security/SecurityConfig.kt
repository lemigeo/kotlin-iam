package com.lemigeo.iam.security

import com.lemigeo.iam.domain.AccessCodes
import com.lemigeo.iam.repo.AppServiceRepository
import com.lemigeo.iam.repo.UserRepository
import com.fasterxml.jackson.databind.ObjectMapper
import jakarta.servlet.http.HttpServletResponse
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.security.config.annotation.web.builders.HttpSecurity
import org.springframework.security.config.http.SessionCreationPolicy
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.security.web.SecurityFilterChain
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter

@Configuration
class SecurityConfig {

    @Bean
    fun passwordEncoder(): PasswordEncoder = BCryptPasswordEncoder()

    @Bean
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
