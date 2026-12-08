-- 기본 플랜 정의: MAX, PRO, BASIC. 여러 번 실행해도 같은 결과가 되도록 작성했다. (MySQL 전용)
--   mysql -h127.0.0.1 -P3306 -uroot -p iam < sql/seed/plans.sql
--
-- 기능 코드
--   MAX_USERS : 플랜으로 계약할 수 있는 사용자(좌석) 수의 상한. NULL 이면 제한 없음
--   USAGE        : 하루(UTC 기준) 사용량 한도. NULL 이면 제한 없음. 계약 플랜 단위로 구성원이 공유한다(구성원별 한도 아님).
--                  단위와 차감량은 IAM 을 사용하는 서비스가 정한다
--   USAGE_HOURLY : 최근 1시간(슬라이딩) 최대 사용량. NULL 이면 제한 없음. 공유 방식은 USAGE 와 같다
--
--   플랜    MAX_USERS   USAGE    USAGE_HOURLY
--   MAX     제한 없음    제한 없음  제한 없음
--   PRO     100         10000    300
--   BASIC   5           100      30

INSERT INTO plans (code, name, status, created_at)
VALUES ('MAX',   'MAX',   'ACTIVE', UTC_TIMESTAMP(6)),
       ('PRO',   'PRO',   'ACTIVE', UTC_TIMESTAMP(6)),
       ('BASIC', 'BASIC', 'ACTIVE', UTC_TIMESTAMP(6))
ON DUPLICATE KEY UPDATE name = VALUES(name);

INSERT INTO plan_features (plan_id, feature_code, limit_value)
SELECT id, 'MAX_USERS', NULL FROM plans WHERE code = 'MAX'
UNION ALL SELECT id, 'USAGE', NULL FROM plans WHERE code = 'MAX'
UNION ALL SELECT id, 'MAX_USERS', 100 FROM plans WHERE code = 'PRO'
UNION ALL SELECT id, 'USAGE', 10000 FROM plans WHERE code = 'PRO'
UNION ALL SELECT id, 'MAX_USERS', 5 FROM plans WHERE code = 'BASIC'
UNION ALL SELECT id, 'USAGE', 100 FROM plans WHERE code = 'BASIC'
UNION ALL SELECT id, 'USAGE_HOURLY', NULL FROM plans WHERE code = 'MAX'
UNION ALL SELECT id, 'USAGE_HOURLY', 300 FROM plans WHERE code = 'PRO'
UNION ALL SELECT id, 'USAGE_HOURLY', 30 FROM plans WHERE code = 'BASIC'
ON DUPLICATE KEY UPDATE limit_value = VALUES(limit_value);
