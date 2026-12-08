-- 이미 schema.sql 로 만든 DB 에 조직/계약/플랜 테이블을 추가한다. (새 DB 는 schema.sql 만 실행)
--   mysql -h127.0.0.1 -P3306 -uroot -p iam < sql/migrations/002_organizations_contracts_plans.sql
-- 새 테이블만 추가하며 기존 테이블은 변경하지 않는다.

-- ---------------------------------------------------------------------------
-- 조직 / 구성원 / 초대
-- 한 사용자가 여러 조직에 속할 수 있다. (organization_members 의 유니크 키는 org_id + user_id)
-- ---------------------------------------------------------------------------

CREATE TABLE organizations (
    id          CHAR(36)     NOT NULL,                    -- UUID 문자열
    name        VARCHAR(200) NOT NULL,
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
