package com.lemigeo.iam.mail

import com.lemigeo.iam.config.IamProperties
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.mail.SimpleMailMessage
import org.springframework.mail.javamail.JavaMailSender
import org.springframework.mail.javamail.JavaMailSenderImpl
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import jakarta.annotation.PreDestroy

interface MailService {
    fun sendVerificationEmail(to: String, link: String)
    fun sendPasswordResetEmail(to: String, link: String)
    fun sendInvitationEmail(to: String, organization: String, link: String)
}

/** iam.mail.mode=log (기본). 메일을 보내지 않고 링크를 로그에 출력한다. 개발 전용: 링크에 토큰이 포함된다. */
@Service
@ConditionalOnProperty(name = ["iam.mail.mode"], havingValue = "log", matchIfMissing = true)
class LoggingMailService : MailService {
    private val log = LoggerFactory.getLogger(LoggingMailService::class.java)

    init {
        log.warn("iam.mail.mode=log: 메일을 발송하지 않고 링크를 로그에 출력합니다 (개발 전용)")
    }

    override fun sendVerificationEmail(to: String, link: String) {
        log.info("[DEV MAIL] 이메일 인증 to={} link={}", to, link)
    }

    override fun sendPasswordResetEmail(to: String, link: String) {
        log.info("[DEV MAIL] 비밀번호 재설정 to={} link={}", to, link)
    }

    override fun sendInvitationEmail(to: String, organization: String, link: String) {
        log.info("[DEV MAIL] 조직 초대 to={} organization={} link={}", to, organization, link)
    }
}

/** iam.mail.mode=smtp. iam.mail.smtp.* 설정으로 실제 발송한다. */
@Service
@ConditionalOnProperty(name = ["iam.mail.mode"], havingValue = "smtp")
class SmtpMailService(
    private val sender: JavaMailSender,
    private val props: IamProperties,
) : MailService {

    override fun sendVerificationEmail(to: String, link: String) = send(
        to,
        "[kotlin-iam] 이메일 인증",
        "아래 링크에서 이메일 인증을 완료하세요. 링크는 ${props.token.verifyEmailTtlHours}시간 동안 유효합니다.\n\n$link\n\n본인이 가입하지 않았다면 이 메일을 무시하세요.",
    )

    override fun sendPasswordResetEmail(to: String, link: String) = send(
        to,
        "[kotlin-iam] 비밀번호 재설정",
        "아래 링크에서 비밀번호를 재설정하세요. 링크는 ${props.token.resetPasswordTtlMinutes}분 동안 유효합니다.\n\n$link\n\n본인이 요청하지 않았다면 이 메일을 무시하세요. 비밀번호는 바뀌지 않습니다.",
    )

    override fun sendInvitationEmail(to: String, organization: String, link: String) = send(
        to,
        "[kotlin-iam] $organization 조직 초대",
        "$organization 조직에 초대되었습니다. 아래 링크에서 수락하세요. 링크는 ${props.token.invitationTtlDays}일 동안 유효합니다.\n\n$link\n\n초대를 원하지 않으면 이 메일을 무시하세요.",
    )

    private fun send(to: String, subject: String, text: String) {
        val message = SimpleMailMessage()
        message.from = props.mail.from
        message.setTo(to)
        message.subject = subject
        message.text = text
        sender.send(message)
    }
}

@Configuration
class MailConfig {

    @Bean
    @ConditionalOnProperty(name = ["iam.mail.mode"], havingValue = "smtp")
    fun javaMailSender(props: IamProperties): JavaMailSender {
        val smtp = props.mail.smtp
        val sender = JavaMailSenderImpl()
        sender.host = smtp.host
        sender.port = smtp.port
        val useAuth = smtp.username.isNotBlank()
        if (useAuth) {
            sender.username = smtp.username
            sender.password = smtp.password
        }
        sender.javaMailProperties.setProperty("mail.smtp.auth", useAuth.toString())
        sender.javaMailProperties.setProperty("mail.smtp.starttls.enable", smtp.starttls.toString())
        return sender
    }
}

/**
 * 메일 발송을 요청 스레드와 분리한다. 발송 지연이나 실패가 응답 시간과 결과에 영향을 주지 않게 하고,
 * 비밀번호 재설정 요청에서 계정 존재 여부가 응답 시간으로 드러나는 것을 줄인다.
 * iam.mail.async=false 이면 호출 스레드에서 바로 실행한다 (테스트용).
 */
@Component
class MailDispatcher(private val props: IamProperties) {
    private val log = LoggerFactory.getLogger(MailDispatcher::class.java)
    private val executor: ExecutorService = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "mail-dispatch").apply { isDaemon = true }
    }

    fun dispatch(task: () -> Unit) {
        val safe = {
            try {
                task()
            } catch (e: Exception) {
                log.error("메일 발송 실패", e)
            }
        }
        if (props.mail.async) executor.execute { safe() } else safe()
    }

    @PreDestroy
    fun shutdown() {
        executor.shutdown()
    }
}
