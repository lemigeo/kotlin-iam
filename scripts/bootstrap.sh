#!/usr/bin/env bash
# IAM 초기 설정: IAM 서비스 생성, 기본 관리자(admin) 계정 생성, 관리자에게 IAM 서비스 권한 부여.
# 여러 번 실행해도 같은 결과가 된다. 이미 있는 계정의 비밀번호는 바꾸지 않는다.
#
#   IAM_ADMIN_PASSWORD='<10자 이상>' ./scripts/bootstrap.sh
#   IAM_ADMIN_EMAIL=admin@example.com IAM_ADMIN_PASSWORD='<10자 이상>' ./scripts/bootstrap.sh
#
# 환경변수(.env 에 적어도 된다)
#   IAM_ADMIN_EMAIL     관리자 로그인 이메일. 기본값 admin@iam.local
#   IAM_ADMIN_PASSWORD  관리자 비밀번호. 계정을 새로 만들 때만 필요 (10자 이상, 72바이트 이하)
#   IAM_DB_URL / IAM_DB_USERNAME / IAM_DB_PASSWORD  서버와 같은 DB 접속 정보
#
# 미리 sql/init.sql, sql/schema.sql 이 적용되어 있어야 한다.
set -euo pipefail

cd "$(dirname "$0")/.."

./gradlew -q bootRun --args='--spring.profiles.active=bootstrap'
