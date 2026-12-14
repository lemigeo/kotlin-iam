package com.lemigeo.iam.config

import org.springframework.boot.context.properties.ConfigurationProperties

@ConfigurationProperties(prefix = "iam")
data class IamProperties(val jwt: Jwt, val token: Token, val mail: Mail) {

    data class Jwt(
        val issuer: String,
        val secret: String,
        val accessTtlMinutes: Long,
        val refreshTtlDays: Long,
    )

    /** 이메일 인증/비밀번호 재설정 토큰 */
    data class Token(
        val verifyEmailTtlHours: Long,
        val resetPasswordTtlMinutes: Long,
        /** 같은 사용자에게 같은 종류의 메일을 다시 보내기까지 대기 시간(초) */
        val resendCooldownSeconds: Long,
        /** 조직 초대 링크 유효 기간(일) */
        val invitationTtlDays: Long = 7,
    )

    data class Mail(
        /** log: 메일 대신 로그에 링크 출력(개발용), smtp: 실제 발송 */
        val mode: String,
        /** true 면 메일 발송을 별도 스레드에서 처리한다 (응답 시간에 영향 없음) */
        val async: Boolean,
        val from: String,
        /** {token} 이 토큰으로 치환된다. 프론트엔드 화면 주소를 지정한다. */
        val verifyUrlTemplate: String,
        val resetUrlTemplate: String,
        /** 조직 초대 링크 형식. {token} 이 토큰으로 치환된다. */
        val inviteUrlTemplate: String = "http://localhost:3000/invite?token={token}",
        val smtp: Smtp,
    ) {
        data class Smtp(
            val host: String,
            val port: Int,
            val username: String,
            val password: String,
            val starttls: Boolean,
        )
    }
}
