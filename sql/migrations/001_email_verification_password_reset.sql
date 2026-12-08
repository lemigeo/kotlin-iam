-- 이미 schema.sql 로 만든 DB 에 이메일 인증/비밀번호 재설정 기능을 추가한다. (새 DB 는 schema.sql 만 실행)
--   mysql -h127.0.0.1 -P3306 -uroot -p iam < sql/migrations/001_email_verification_password_reset.sql

ALTER TABLE users
    ADD COLUMN email_verified BOOLEAN NOT NULL DEFAULT FALSE AFTER enabled;

CREATE TABLE email_tokens (
    id          BIGINT      NOT NULL AUTO_INCREMENT,
    user_id     CHAR(36)    NOT NULL,
    purpose     VARCHAR(20) NOT NULL,
    token_hash  CHAR(64)    NOT NULL,
    expires_at  DATETIME(6) NOT NULL,
    created_at  DATETIME(6) NOT NULL,
    used_at     DATETIME(6) NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_email_tokens_token_hash UNIQUE (token_hash),
    CONSTRAINT fk_email_tokens_user FOREIGN KEY (user_id) REFERENCES users (id)
);

CREATE INDEX idx_email_tokens_user_purpose ON email_tokens (user_id, purpose);
CREATE INDEX idx_email_tokens_expires_at ON email_tokens (expires_at);

-- 기존 계정은 모두 미인증 상태가 되어 로그인할 수 없다.
-- 이미 사용 중인 개발용 계정을 인증된 것으로 처리하려면 아래 문장을 직접 실행한다. (운영 DB 에서는 실행하지 말 것)
-- UPDATE users SET email_verified = TRUE;
