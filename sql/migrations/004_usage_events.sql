-- 이미 003 까지 적용한 DB 에 사용 이력 테이블을 추가한다. (새 DB 는 schema.sql 만 실행)
--   mysql -h127.0.0.1 -P3306 -uroot -p iam < sql/migrations/004_usage_events.sql
-- 시간별 한도(USAGE_HOURLY)는 sql/seed/plans.sql 을 다시 실행해 넣는다.
-- 이전 버전의 004(usage_hourly_counters)를 이미 적용했다면 먼저 실행: DROP TABLE usage_hourly_counters;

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
