-- 최초 1회, 관리자 계정(root 등)으로 실행한다.
CREATE DATABASE IF NOT EXISTS iam DEFAULT CHARACTER SET utf8mb4;

CREATE USER IF NOT EXISTS 'iam'@'%' IDENTIFIED BY 'iam';
GRANT SELECT, INSERT, UPDATE, DELETE ON iam.* TO 'iam'@'%';
-- 애플리케이션 계정에는 DDL 권한을 주지 않는다. 스키마 변경은 sql/ 의 스크립트로만 수행한다.
