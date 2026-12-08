-- 이미 002 까지 적용한 DB 에 사용량 테이블을 추가한다. (새 DB 는 schema.sql 만 실행)
--   mysql -h127.0.0.1 -P3306 -uroot -p iam < sql/migrations/003_usage_counters.sql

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
