-- kotlin-iam 스키마 (수동 관리). MySQL 8 기준.
-- 서비스 적용 전이라 변경 이력 스크립트 없이 이 파일을 최종 스키마로 유지한다. 스키마가 바뀌면 DB 를 다시 만든다.

CREATE TABLE users (
    id              CHAR(36)     NOT NULL,            -- UUID 문자열. 토큰의 sub
    email           VARCHAR(254) NOT NULL,            -- 소문자로 정규화해서 저장
    password_hash   VARCHAR(255) NOT NULL,            -- BCrypt
    enabled         BOOLEAN      NOT NULL DEFAULT TRUE,
    email_verified  BOOLEAN      NOT NULL DEFAULT FALSE,  -- 이메일 인증 완료 여부 (미인증이면 로그인 불가)
    failed_attempts INT          NOT NULL DEFAULT 0,
    locked_until    DATETIME(6)  NULL,
    tokens_valid_after DATETIME(6) NULL,              -- 이 시각 이전에 발급된 access token 은 거부 (전체 로그아웃, 비밀번호 재설정 때 갱신). UTC
    created_at      DATETIME(6)  NOT NULL,            -- UTC
    PRIMARY KEY (id),
    CONSTRAINT uk_users_email UNIQUE (email)
);

CREATE TABLE refresh_tokens (
    id          BIGINT      NOT NULL AUTO_INCREMENT,
    user_id     CHAR(36)    NOT NULL,
    token_hash  CHAR(64)    NOT NULL,                 -- SHA-256 hex. 원문은 저장하지 않는다
    family      CHAR(36)    NOT NULL,                 -- 로그인 1회에 대응하는 토큰 계열
    expires_at  DATETIME(6) NOT NULL,                 -- UTC
    revoked     BOOLEAN     NOT NULL DEFAULT FALSE,
    PRIMARY KEY (id),
    CONSTRAINT uk_refresh_tokens_token_hash UNIQUE (token_hash),
    CONSTRAINT fk_refresh_tokens_user FOREIGN KEY (user_id) REFERENCES users (id)
);

CREATE INDEX idx_refresh_tokens_family ON refresh_tokens (family);
CREATE INDEX idx_refresh_tokens_user_id ON refresh_tokens (user_id);
CREATE INDEX idx_refresh_tokens_expires_at ON refresh_tokens (expires_at);

CREATE TABLE email_tokens (
    id          BIGINT      NOT NULL AUTO_INCREMENT,
    user_id     CHAR(36)    NOT NULL,
    purpose     VARCHAR(20) NOT NULL,                 -- VERIFY_EMAIL | RESET_PASSWORD
    token_hash  CHAR(64)    NOT NULL,                 -- SHA-256 hex. 원문은 메일 링크로만 전달하고 저장하지 않는다
    expires_at  DATETIME(6) NOT NULL,                 -- UTC
    created_at  DATETIME(6) NOT NULL,                 -- UTC. 재발송 대기 시간 계산에 사용
    used_at     DATETIME(6) NULL,                     -- 사용(또는 무효화)된 시각. NULL 이면 미사용
    PRIMARY KEY (id),
    CONSTRAINT uk_email_tokens_token_hash UNIQUE (token_hash),
    CONSTRAINT fk_email_tokens_user FOREIGN KEY (user_id) REFERENCES users (id)
);

CREATE INDEX idx_email_tokens_user_purpose ON email_tokens (user_id, purpose);
CREATE INDEX idx_email_tokens_expires_at ON email_tokens (expires_at);

-- ---------------------------------------------------------------------------
-- 조직 / 구성원 / 초대
-- 한 사용자가 여러 조직에 속할 수 있다. (organization_members 의 유니크 키는 org_id + user_id)
-- ---------------------------------------------------------------------------

CREATE TABLE organizations (
    id          CHAR(36)     NOT NULL,                    -- UUID 문자열
    name        VARCHAR(200) NOT NULL,
    kind        VARCHAR(20)  NOT NULL DEFAULT 'CUSTOMER', -- CUSTOMER | SYSTEM (서비스 운영 조직. internal_only 서비스 권한은 이 조직의 역할로만 준다)
    status      VARCHAR(20)  NOT NULL DEFAULT 'ACTIVE',   -- ACTIVE | SUSPENDED | CLOSED
    created_at  DATETIME(6)  NOT NULL,                    -- UTC
    updated_at  DATETIME(6)  NOT NULL,                    -- UTC
    PRIMARY KEY (id)
);

CREATE TABLE organization_members (
    id          CHAR(36)    NOT NULL,                     -- UUID 문자열. 좌석 할당이 참조하는 구성원 키
    org_id      CHAR(36)    NOT NULL,
    user_id     CHAR(36)    NOT NULL,
    role        VARCHAR(20) NOT NULL,                     -- OWNER | ADMIN | MEMBER (조직 안에서 무엇을 관리할 수 있는가)
    status      VARCHAR(20) NOT NULL DEFAULT 'ACTIVE',    -- ACTIVE | REMOVED (삭제 대신 상태로 남겨 이력 유지)
    joined_at   DATETIME(6) NOT NULL,                     -- UTC
    removed_at  DATETIME(6) NULL,                         -- UTC
    PRIMARY KEY (id),
    CONSTRAINT uk_org_members_org_user UNIQUE (org_id, user_id),
    CONSTRAINT fk_org_members_org FOREIGN KEY (org_id) REFERENCES organizations (id),
    CONSTRAINT fk_org_members_user FOREIGN KEY (user_id) REFERENCES users (id)
);

CREATE INDEX idx_org_members_user_id ON organization_members (user_id);

CREATE TABLE organization_invitations (
    id          BIGINT       NOT NULL AUTO_INCREMENT,
    org_id      CHAR(36)     NOT NULL,
    email       VARCHAR(254) NOT NULL,                    -- 소문자로 정규화해서 저장
    role        VARCHAR(20)  NOT NULL,                    -- 수락 시 부여할 조직 역할
    token_hash  CHAR(64)     NOT NULL,                    -- SHA-256 hex. 원문은 메일 링크로만 전달한다
    invited_by  CHAR(36)     NOT NULL,                    -- 초대한 사용자
    expires_at  DATETIME(6)  NOT NULL,                    -- UTC
    created_at  DATETIME(6)  NOT NULL,                    -- UTC
    accepted_at DATETIME(6)  NULL,                        -- 수락 시각. NULL 이면 미수락
    revoked_at  DATETIME(6)  NULL,                        -- 취소 시각. NULL 이면 유효
    PRIMARY KEY (id),
    CONSTRAINT uk_org_invitations_token_hash UNIQUE (token_hash),
    CONSTRAINT fk_org_invitations_org FOREIGN KEY (org_id) REFERENCES organizations (id),
    CONSTRAINT fk_org_invitations_invited_by FOREIGN KEY (invited_by) REFERENCES users (id)
);

CREATE INDEX idx_org_invitations_org_email ON organization_invitations (org_id, email);
CREATE INDEX idx_org_invitations_expires_at ON organization_invitations (expires_at);

-- ---------------------------------------------------------------------------
-- 플랜 카탈로그 (회사가 판매하는 상품 정의. 조직과 무관)
-- ---------------------------------------------------------------------------

CREATE TABLE plans (
    id          BIGINT       NOT NULL AUTO_INCREMENT,
    code        VARCHAR(50)  NOT NULL,                    -- 코드에서 참조하는 안정적인 식별자. 예: BASIC, PRO
    name        VARCHAR(200) NOT NULL,
    status      VARCHAR(20)  NOT NULL DEFAULT 'ACTIVE',   -- ACTIVE | RETIRED (신규 계약만 막고 기존 계약은 유지)
    created_at  DATETIME(6)  NOT NULL,                    -- UTC
    PRIMARY KEY (id),
    CONSTRAINT uk_plans_code UNIQUE (code)
);

CREATE TABLE plan_features (
    id            BIGINT      NOT NULL AUTO_INCREMENT,
    plan_id       BIGINT      NOT NULL,
    feature_code  VARCHAR(50) NOT NULL,                   -- 기능 식별자. 예: REPORT_EXPORT
    limit_value   BIGINT      NULL,                       -- 한도. NULL 이면 한도 없음(허용 여부만 의미)
    PRIMARY KEY (id),
    CONSTRAINT uk_plan_features_plan_feature UNIQUE (plan_id, feature_code),
    CONSTRAINT fk_plan_features_plan FOREIGN KEY (plan_id) REFERENCES plans (id)
);

-- ---------------------------------------------------------------------------
-- 계약 / 계약 플랜 / 좌석 할당
-- 조직은 계약을 맺고, 계약은 여러 플랜을 좌석 수와 함께 포함한다. 좌석은 구성원에게 할당한다.
-- ---------------------------------------------------------------------------

CREATE TABLE contracts (
    id           CHAR(36)     NOT NULL,                   -- UUID 문자열
    org_id       CHAR(36)     NOT NULL,
    contract_no  VARCHAR(50)  NOT NULL,                   -- 계약서/청구서와 맞추는 번호
    status       VARCHAR(20)  NOT NULL DEFAULT 'DRAFT',   -- DRAFT | ACTIVE | EXPIRED | TERMINATED
    starts_at    DATETIME(6)  NOT NULL,                   -- UTC
    ends_at      DATETIME(6)  NULL,                       -- UTC. NULL 이면 종료일 없음
    note         VARCHAR(500) NULL,
    created_at   DATETIME(6)  NOT NULL,                   -- UTC
    updated_at   DATETIME(6)  NOT NULL,                   -- UTC
    PRIMARY KEY (id),
    CONSTRAINT uk_contracts_contract_no UNIQUE (contract_no),
    CONSTRAINT fk_contracts_org FOREIGN KEY (org_id) REFERENCES organizations (id)
);

CREATE INDEX idx_contracts_org_id ON contracts (org_id);

CREATE TABLE contract_plans (
    id           BIGINT      NOT NULL AUTO_INCREMENT,
    contract_id  CHAR(36)    NOT NULL,
    plan_id      BIGINT      NOT NULL,
    seat_count   INT         NOT NULL,                    -- 계약한 좌석 수. 활성 할당 수가 이 값을 넘지 않아야 한다
    starts_at    DATETIME(6) NOT NULL,                    -- UTC
    ends_at      DATETIME(6) NULL,                        -- UTC. NULL 이면 계약 종료일을 따른다
    status       VARCHAR(20) NOT NULL DEFAULT 'ACTIVE',   -- ACTIVE | CANCELED | EXPIRED
    created_at   DATETIME(6) NOT NULL,                    -- UTC
    PRIMARY KEY (id),
    CONSTRAINT fk_contract_plans_contract FOREIGN KEY (contract_id) REFERENCES contracts (id),
    CONSTRAINT fk_contract_plans_plan FOREIGN KEY (plan_id) REFERENCES plans (id)
);

CREATE INDEX idx_contract_plans_contract_id ON contract_plans (contract_id);
CREATE INDEX idx_contract_plans_plan_id ON contract_plans (plan_id);

CREATE TABLE seat_assignments (
    id               BIGINT      NOT NULL AUTO_INCREMENT,
    contract_plan_id BIGINT      NOT NULL,
    member_id        CHAR(36)    NOT NULL,
    assigned_by      CHAR(36)    NULL,                    -- 할당한 사용자 (시스템 작업이면 NULL)
    assigned_at      DATETIME(6) NOT NULL,                -- UTC
    released_at      DATETIME(6) NULL,                    -- UTC. NULL 이면 사용 중
    active           TINYINT     NULL,                    -- 사용 중이면 1, 해제하면 NULL 로 바꾼다 (아래 유니크 키용)
    PRIMARY KEY (id),
    -- 한 구성원은 플랜(좌석)을 하나만 사용한다: 구성원당 활성 할당은 계약/플랜과 무관하게 1건만 허용한다.
    -- (MySQL 은 부분 유니크 인덱스가 없어, 해제 시 active 를 NULL 로 바꾸면 유니크 검사에서 빠지는 점을 이용)
    CONSTRAINT uk_seat_assignments_member_active UNIQUE (member_id, active),
    CONSTRAINT fk_seat_assignments_contract_plan FOREIGN KEY (contract_plan_id) REFERENCES contract_plans (id),
    CONSTRAINT fk_seat_assignments_member FOREIGN KEY (member_id) REFERENCES organization_members (id),
    CONSTRAINT fk_seat_assignments_assigned_by FOREIGN KEY (assigned_by) REFERENCES users (id)
);

CREATE INDEX idx_seat_assignments_member_id ON seat_assignments (member_id);

-- ---------------------------------------------------------------------------
-- 사용량 (계약 플랜 단위로 구성원이 공유한다. 구성원별 한도가 아니다)
-- 한도는 plan_features 의 USAGE 값이며 일별 제한이다. 날짜가 바뀌면 새 행에서 0부터 다시 센다.
-- ---------------------------------------------------------------------------

CREATE TABLE usage_counters (
    id                BIGINT      NOT NULL AUTO_INCREMENT,
    contract_plan_id  BIGINT      NOT NULL,
    usage_date        DATE        NOT NULL,               -- 사용량을 세는 날짜. UTC 기준 (UTC 자정에 날짜가 바뀐다)
    used              BIGINT      NOT NULL DEFAULT 0,     -- 해당 날짜의 누적 사용량
    updated_at        DATETIME(6) NOT NULL,               -- UTC
    PRIMARY KEY (id),
    CONSTRAINT uk_usage_counters_plan_date UNIQUE (contract_plan_id, usage_date),
    CONSTRAINT fk_usage_counters_contract_plan FOREIGN KEY (contract_plan_id) REFERENCES contract_plans (id)
);

-- ---------------------------------------------------------------------------
-- 사용 이력 (시간별 한도를 슬라이딩 방식으로 판단하는 데 쓴다. 한도는 plan_features 의 USAGE_HOURLY)
-- 현재 시각 기준 최근 1시간 동안의 amount 합계가 한도 이내여야 한다. 계약 플랜 단위로 구성원이 공유한다.
-- 한도를 넘으면 오래된 이력부터 1시간이 지나 빠지는 시각을 계산해 다시 사용할 수 있을 때까지 남은 시간을 안내한다.
-- 한도 검사와 기록은 계약 플랜 행(contract_plans)을 SELECT ... FOR UPDATE 로 잠근 트랜잭션에서 한다.
-- ---------------------------------------------------------------------------

CREATE TABLE usage_events (
    id                BIGINT      NOT NULL AUTO_INCREMENT,
    contract_plan_id  BIGINT      NOT NULL,
    member_id         CHAR(36)    NULL,                   -- 사용한 구성원 (구성원을 특정하지 않는 사용이면 NULL)
    amount            BIGINT      NOT NULL,               -- 차감량. 단위는 사용하는 서비스가 정한다
    occurred_at       DATETIME(6) NOT NULL,               -- UTC. 슬라이딩 구간 계산 기준
    request_key       VARCHAR(64) NULL,                   -- 서비스가 넘기는 요청 키. 같은 키의 재시도는 한 번만 차감한다 (NULL 은 중복 검사 안 함)
    PRIMARY KEY (id),
    CONSTRAINT uk_usage_events_plan_request UNIQUE (contract_plan_id, request_key),
    CONSTRAINT fk_usage_events_contract_plan FOREIGN KEY (contract_plan_id) REFERENCES contract_plans (id),
    CONSTRAINT fk_usage_events_member FOREIGN KEY (member_id) REFERENCES organization_members (id)
);

CREATE INDEX idx_usage_events_plan_occurred ON usage_events (contract_plan_id, occurred_at);

-- ---------------------------------------------------------------------------
-- 서비스 카탈로그 (IAM 을 사용하는 서비스. IAM 자신도 서비스 IAM 으로 등록한다)
-- internal_only 서비스(IAM 등)는 운영 조직(organizations.kind = 'SYSTEM')의 역할로만 권한을 줄 수 있고 플랜에 넣을 수 없다.
-- ---------------------------------------------------------------------------

CREATE TABLE services (
    id             BIGINT       NOT NULL AUTO_INCREMENT,
    code           VARCHAR(50)  NOT NULL,                  -- 코드에서 참조하는 식별자. 예: IAM. 권한 이름은 SERVICE_<code>
    name           VARCHAR(200) NOT NULL,
    internal_only  BOOLEAN      NOT NULL DEFAULT FALSE,    -- TRUE 면 운영 조직 전용 (고객 조직 역할과 플랜에 넣을 수 없음)
    status         VARCHAR(20)  NOT NULL DEFAULT 'ACTIVE', -- ACTIVE | DISABLED (DISABLED 면 권한이 부여되지 않음)
    created_at     DATETIME(6)  NOT NULL,                  -- UTC
    PRIMARY KEY (id),
    CONSTRAINT uk_services_code UNIQUE (code)
);

-- 플랜에 포함된 서비스와 서비스별 사용 시간 쿼터 (초 단위)
-- 1시간 쿼터와 1일 쿼터를 따로 두고 둘 다 적용한다. NULL 이면 해당 구간은 제한 없음.
-- 1시간 쿼터가 1일 쿼터보다 클 수 없다 (서비스에서 검사).
CREATE TABLE plan_services (
    id              BIGINT      NOT NULL AUTO_INCREMENT,
    plan_id         BIGINT      NOT NULL,
    service_id      BIGINT      NOT NULL,
    hourly_seconds  BIGINT      NULL,                      -- 1시간 사용 시간 쿼터(초). NULL 이면 제한 없음
    daily_seconds   BIGINT      NULL,                      -- 1일 사용 시간 쿼터(초). NULL 이면 제한 없음
    updated_at      DATETIME(6) NOT NULL,                  -- UTC
    PRIMARY KEY (id),
    CONSTRAINT uk_plan_services_plan_service UNIQUE (plan_id, service_id),
    CONSTRAINT fk_plan_services_plan FOREIGN KEY (plan_id) REFERENCES plans (id),
    CONSTRAINT fk_plan_services_service FOREIGN KEY (service_id) REFERENCES services (id)
);

CREATE INDEX idx_plan_services_service_id ON plan_services (service_id);

-- ---------------------------------------------------------------------------
-- 역할 (조직 구성원에게 특정 서비스의 사용 권한만 위임한다)
-- organization_members.role(OWNER|ADMIN|MEMBER) 은 조직 관리 권한이고, 이 역할은 서비스 사용 권한이다.
-- 역할은 조직에 속하며 같은 조직의 구성원에게만 할당한다. 한 구성원은 여러 역할을 가질 수 있다(권한은 합집합).
-- ---------------------------------------------------------------------------

CREATE TABLE roles (
    id          BIGINT       NOT NULL AUTO_INCREMENT,
    org_id      CHAR(36)     NOT NULL,
    code        VARCHAR(50)  NOT NULL,                     -- 조직 안에서 유일. 예: IAM_ADMIN
    name        VARCHAR(200) NOT NULL,
    created_at  DATETIME(6)  NOT NULL,                     -- UTC
    updated_at  DATETIME(6)  NOT NULL,                     -- UTC
    PRIMARY KEY (id),
    CONSTRAINT uk_roles_org_code UNIQUE (org_id, code),
    CONSTRAINT fk_roles_org FOREIGN KEY (org_id) REFERENCES organizations (id)
);

CREATE TABLE role_services (
    id          BIGINT NOT NULL AUTO_INCREMENT,
    role_id     BIGINT NOT NULL,
    service_id  BIGINT NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_role_services_role_service UNIQUE (role_id, service_id),
    CONSTRAINT fk_role_services_role FOREIGN KEY (role_id) REFERENCES roles (id),
    CONSTRAINT fk_role_services_service FOREIGN KEY (service_id) REFERENCES services (id)
);

CREATE INDEX idx_role_services_service_id ON role_services (service_id);

CREATE TABLE member_roles (
    id           BIGINT      NOT NULL AUTO_INCREMENT,
    member_id    CHAR(36)    NOT NULL,
    role_id      BIGINT      NOT NULL,
    assigned_by  CHAR(36)    NULL,                         -- 할당한 사용자 (초기화 스크립트 등 시스템 작업이면 NULL)
    assigned_at  DATETIME(6) NOT NULL,                     -- UTC
    PRIMARY KEY (id),
    CONSTRAINT uk_member_roles_member_role UNIQUE (member_id, role_id),
    CONSTRAINT fk_member_roles_member FOREIGN KEY (member_id) REFERENCES organization_members (id),
    CONSTRAINT fk_member_roles_role FOREIGN KEY (role_id) REFERENCES roles (id),
    CONSTRAINT fk_member_roles_assigned_by FOREIGN KEY (assigned_by) REFERENCES users (id)
);

CREATE INDEX idx_member_roles_role_id ON member_roles (role_id);

-- ---------------------------------------------------------------------------
-- 서비스 사용 시간 이력 (plan_services 의 hourly_seconds / daily_seconds 쿼터 판단에 쓴다)
-- 서비스가 사용 전에 시작 시각과 사용할 시간(초)을 미리 계산해 보내면, 허용된 경우에만 한 행을 기록한다(선차감).
-- 쿼터는 계약 플랜 + 서비스 단위로 구성원이 함께 쓴다 (구성원별 쿼터가 아니다).
--   1시간 쿼터: 요청의 시작 시각 기준 최근 1시간(슬라이딩) 동안 시작된 사용의 seconds 합계
--   1일 쿼터  : 요청의 시작 시각이 속한 UTC 날짜에 시작된 사용의 seconds 합계 (한국 시간 오전 9시에 초기화)
-- 사용 시간은 시작 시각에 모두 속한 것으로 본다 (구간에 걸친 사용을 나누지 않음).
-- 사용에 실패하면 서비스가 환급을 요청한다. 행은 지우지 않고 refunded_seconds 를 기록하며 쿼터에서 그만큼 빠진다.
-- 실패 환급은 같은 request_key 에 대해 1회만 가능하다 (관리자 환급은 예외). 환급 기한은 없다.
-- request_key 는 구성원 단위다. 같은 키로 시작 시각이나 시간이 다른 요청이 오면 409 로 거부한다.
-- 검사와 기록은 계약 플랜 행(contract_plans)을 SELECT ... FOR UPDATE 로 잠근 READ COMMITTED 트랜잭션에서 한다.
-- ---------------------------------------------------------------------------

CREATE TABLE service_usage_events (
    id                BIGINT      NOT NULL AUTO_INCREMENT,
    contract_plan_id  BIGINT      NOT NULL,
    service_id        BIGINT      NOT NULL,
    member_id         CHAR(36)    NOT NULL,               -- 사용한 구성원 (조회용. 쿼터는 계약 플랜 공유)
    started_at        DATETIME(6) NOT NULL,               -- UTC. 서비스가 보낸 사용 시작 시각. 쿼터 구간 계산 기준
    seconds           BIGINT      NOT NULL,               -- 서비스가 미리 계산한 사용 시간(초)
    request_key       VARCHAR(64) NULL,                   -- 구성원 단위 요청 키. 같은 키의 재시도는 한 번만 차감한다 (NULL 은 중복 검사 안 함)
    attempt           INT         NOT NULL DEFAULT 1,     -- 같은 request_key 의 시도 번호. 환급된 키로 다시 차감하면 다음 번호로 새 행을 만든다
    refunded_seconds  BIGINT      NOT NULL DEFAULT 0,     -- 사용 실패로 돌려준 시간(초). 쿼터에는 seconds - refunded_seconds 만 센다
    refunded_at       DATETIME(6) NULL,                   -- UTC. 환급 시각. NULL 이면 환급 안 됨 (한 기록은 한 번만 환급)
    refund_reason     VARCHAR(200) NULL,                  -- 실패 사유
    refunded_by       CHAR(36)    NULL,                   -- 환급한 사용자 (본인 환급이면 사용자, 관리자 환급이면 관리자)
    created_at        DATETIME(6) NOT NULL,               -- UTC. 기록 시각
    PRIMARY KEY (id),
    CONSTRAINT uk_service_usage_events_request UNIQUE (contract_plan_id, service_id, member_id, request_key, attempt),
    CONSTRAINT fk_service_usage_events_contract_plan FOREIGN KEY (contract_plan_id) REFERENCES contract_plans (id),
    CONSTRAINT fk_service_usage_events_service FOREIGN KEY (service_id) REFERENCES services (id),
    CONSTRAINT fk_service_usage_events_member FOREIGN KEY (member_id) REFERENCES organization_members (id),
    CONSTRAINT fk_service_usage_events_refunded_by FOREIGN KEY (refunded_by) REFERENCES users (id)
);

CREATE INDEX idx_service_usage_events_plan_service_started ON service_usage_events (contract_plan_id, service_id, started_at);
