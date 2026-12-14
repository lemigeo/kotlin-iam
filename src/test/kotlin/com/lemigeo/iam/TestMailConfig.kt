package com.lemigeo.iam

import com.lemigeo.iam.mail.MailService
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import java.util.concurrent.CopyOnWriteArrayList

/** 발송된 메일을 기록해 테스트에서 링크의 토큰을 꺼낼 수 있게 한다. */
class RecordingMailService : MailService {
    enum class Kind { VERIFY, RESET, INVITE }

    data class Sent(val to: String, val kind: Kind, val link: String)

    val sent = CopyOnWriteArrayList<Sent>()

    override fun sendVerificationEmail(to: String, link: String) {
        sent.add(Sent(to, Kind.VERIFY, link))
    }

    override fun sendPasswordResetEmail(to: String, link: String) {
        sent.add(Sent(to, Kind.RESET, link))
    }

    override fun sendInvitationEmail(to: String, organization: String, link: String) {
        sent.add(Sent(to, Kind.INVITE, link))
    }

    fun count(to: String, kind: Kind) = sent.count { it.to == to && it.kind == kind }

    /** 해당 주소로 마지막에 발송된 메일 링크의 token 값 */
    fun lastToken(to: String, kind: Kind): String =
        sent.last { it.to == to && it.kind == kind }.link.substringAfter("token=")
}

@TestConfiguration
class TestMailConfig {
    @Bean
    @Primary
    fun recordingMailService() = RecordingMailService()
}
