# kotlin-iam

외부 인증 도구(IdP) 없이 Kotlin/Spring Boot로 직접 구현하는 계정·인증 서비스입니다.
고객사(조직) 단위 계약과 플랜 관리를 최종 목표로 합니다.

## 기술 스택

- Kotlin 2.0, Spring Boot 3.3, JDK 21, Gradle (wrapper 포함)
- Spring Security (stateless), Spring Data JPA
- MySQL 8 (`localhost:3306`), 스키마는 SQL 파일로 수동 관리 (Hibernate가 DDL을 실행하지 않음)
- API 문서/테스트: springdoc-openapi (Swagger UI)
- 메일: Spring Mail (SMTP). 기본값은 메일을 보내지 않고 로그에 링크를 출력하는 개발 모드
- JWT: jjwt 0.12 (HS256)

## 아키텍처 요약

- **식별자:** 사용자는 UUID `id`로 식별하며 access token의 `sub`에 담깁니다. 이메일은 바뀔 수 있어서 식별자로 쓰지 않습니다. 이후 조직·구성원 모델도 이 `sub`를 기준으로 연결합니다.
- **Access token:** 수명 15분의 JWT입니다. 권한과 플랜은 토큰에 넣지 않습니다. 요청마다 DB에서 사용자 상태를 확인하므로 비활성화가 이미 발급된 토큰에도 즉시 반영되고, 이후 플랜 변경도 토큰 만료를 기다리지 않고 반영할 수 있습니다.
- **Refresh token:** 랜덤 값이며 DB에는 SHA-256 해시만 저장합니다. 갱신할 때마다 새 토큰으로 교체(회전)합니다.
- **재사용 감지:** 이미 교체된 refresh token이 다시 들어오면 탈취로 보고 같은 로그인 계열(family)의 토큰을 모두 폐기합니다. 같은 토큰으로 동시에 두 번 갱신해도 한 번만 성공하고, 두 번째는 재사용으로 취급합니다.
- **비밀번호:** BCrypt로 저장합니다. BCrypt는 72바이트를 넘는 입력을 무시하므로 72바이트 초과는 가입 단계에서 거절합니다.
- **계정 잠금:** 연속 5회 실패하면 15분간 잠급니다. 없는 계정도 같은 비용의 해시 비교를 해서 응답 시간으로 계정 존재 여부가 드러나지 않게 했습니다.
- **이메일 인증:** 가입하면 인증 메일을 보내고, 인증 전에는 로그인할 수 없습니다. 비밀번호가 맞은 사용자에게만 `email_not_verified`를 알려서 계정 존재 여부가 드러나지 않게 했습니다.
- **이메일 토큰:** 256비트 랜덤 값이며 DB에는 해시만 저장합니다. 1회용이고 인증 링크는 24시간, 재설정 링크는 30분 유효합니다(`iam.token.*`). 같은 종류의 새 링크를 발급하면 이전 링크는 무효가 되고, 같은 사용자에게는 60초 안에 다시 발급하지 않습니다. 토큰이 틀렸는지, 만료인지, 이미 썼는지는 구분해서 알려주지 않습니다.
- **비밀번호 재설정:** `forgot-password`와 `resend-verification`은 계정이 있든 없든 항상 204를 돌려줍니다. 재설정에 성공하면 모든 기기의 refresh token을 폐기하고 계정 잠금을 풀며, 메일 링크로 소유가 확인되었으므로 이메일 인증도 완료로 처리합니다.
- **메일 발송:** 트랜잭션이 커밋된 뒤에 별도 스레드에서 보냅니다 (`iam.mail.async`). 롤백되면 보내지 않고, 발송 지연이나 실패가 API 응답에 영향을 주지 않습니다. 발송에 실패해도 사용자는 `resend-verification`/`forgot-password`로 다시 요청할 수 있습니다.
- **CSRF:** 쿠키 세션을 쓰지 않는 Bearer 토큰 API이므로 비활성화했습니다. 브라우저 클라이언트가 붙을 때는 CORS 설정을 추가해야 합니다.

### 엔드포인트

| 메서드 | 경로 | 인증 | 설명 |
|---|---|---|---|
| POST | `/api/auth/register` | 없음 | 가입. 201 + 사용자 정보. 인증 메일이 발송됨 |
| POST | `/api/auth/login` | 없음 | 로그인. access/refresh token 발급. 이메일 인증 완료 계정만 가능 |
| POST | `/api/auth/verify-email` | 없음 | 메일 링크의 token으로 이메일 인증. 204 |
| POST | `/api/auth/resend-verification` | 없음 | 인증 메일 재발송. 항상 204 |
| POST | `/api/auth/forgot-password` | 없음 | 비밀번호 재설정 메일 요청. 항상 204 |
| POST | `/api/auth/reset-password` | 없음 | token과 새 비밀번호로 재설정. 204 |
| POST | `/api/auth/refresh` | 없음 | refresh token으로 토큰 재발급 (회전) |
| POST | `/api/auth/logout` | 없음 | 제시한 refresh token의 로그인 계열 폐기. 204 |
| POST | `/api/auth/logout-all` | Bearer | 모든 기기에서 로그아웃. 204 |
| GET | `/api/me` | Bearer | 내 정보 |

각 엔드포인트의 요청·응답 형식은 Swagger UI에서 확인합니다.

## 환경변수

모두 선택이며, 지정하지 않으면 개발용 기본값(`application.yml`)으로 동작합니다. 운영에서는 DB 접속 정보와 `IAM_JWT_SECRET`을 반드시 지정해야 합니다.

| 이름 | 용도 | 필수 | 예시 형식 |
|---|---|---|---|
| `IAM_DB_URL` | JDBC URL | 운영 필수 | `jdbc:mysql://<host>:3306/iam?connectionTimeZone=UTC` |
| `IAM_DB_USERNAME` | DB 계정 | 운영 필수 | `iam` |
| `IAM_DB_PASSWORD` | DB 비밀번호 | 운영 필수 | `<password>` |
| `IAM_JWT_SECRET` | JWT 서명 키. 32바이트 이상 | 운영 필수 | `<32바이트 이상 랜덤 문자열>` |
| `IAM_SWAGGER_ENABLED` | Swagger UI와 API 문서 노출 여부 | 선택 | `true` / `false` |
| `IAM_MAIL_MODE` | 메일 방식. `log`는 발송 없이 로그에 링크를 출력(개발 전용), `smtp`는 실제 발송 | 선택 | `log` / `smtp` |
| `IAM_MAIL_FROM` | 발신 주소 | 선택 | `no-reply@<domain>` |
| `IAM_VERIFY_URL_TEMPLATE` | 이메일 인증 링크 형식. `{token}`이 토큰으로 치환됨 | 선택 | `https://<front>/verify-email?token={token}` |
| `IAM_RESET_URL_TEMPLATE` | 비밀번호 재설정 링크 형식 | 선택 | `https://<front>/reset-password?token={token}` |
| `IAM_SMTP_HOST`, `IAM_SMTP_PORT` | SMTP 서버. `smtp` 모드에서만 사용 | `smtp` 모드에서 필수 | `smtp.<domain>`, `587` |
| `IAM_SMTP_USERNAME`, `IAM_SMTP_PASSWORD` | SMTP 계정. 비워 두면 인증 없이 연결 | 선택 | `<username>`, `<password>` |
| `IAM_SMTP_STARTTLS` | STARTTLS 사용 여부 | 선택 | `true` / `false` |

환경변수는 프로젝트 루트의 `.env` 파일로도 지정할 수 있습니다 (서버 기동 시 자동으로 읽음).

```bash
cp .env.example .env     # 값을 수정해서 사용. .env 는 git 에 올라가지 않음
```

- `.env.example`에 모든 변수가 적혀 있습니다. `.env`가 없거나 해당 줄을 지우면 `application.yml`의 기본값으로 동작합니다. 값을 비워 둔 줄(`IAM_DB_PASSWORD=`)은 기본값이 아니라 빈 문자열로 적용되니 줄째로 지우세요.
- 우선순위: OS 환경변수 > `.env` > `application.yml`
- 운영에서는 `.env`를 쓰지 말고 배포 환경의 시크릿 관리로 주입하세요.

JWT 설정(issuer, access token 15분, refresh token 14일)은 `src/main/resources/application.yml`의 `iam.jwt.*`에 있습니다.


## 실행

### 1. 데이터베이스 준비

MySQL이 `localhost:3306`에서 실행 중이어야 합니다. 스키마는 자동 생성되지 않고 `sql/` 의 스크립트로 직접 적용합니다.

| 파일 | 용도 | 실행 계정 |
|---|---|---|
| `sql/init.sql` | `iam` 데이터베이스와 애플리케이션 계정 생성 (최초 1회) | root 등 관리자 |
| `sql/schema.sql` | 테이블, 제약, 인덱스 생성 | 관리자 (DDL 권한 필요) |
| `sql/migrations/` | 이미 만든 DB에 적용할 변경 스크립트 (순번 붙여 추가) | 관리자 |
| `sql/seed/plans.sql` | 기본 플랜(MAX, PRO, BASIC)과 기능 한도 입력. 여러 번 실행해도 안전 | 관리자 |

```bash
mysql -h127.0.0.1 -P3306 -uroot -p < sql/init.sql
mysql -h127.0.0.1 -P3306 -uroot -p iam < sql/schema.sql
mysql -h127.0.0.1 -P3306 -uroot -p iam < sql/seed/plans.sql   # 기본 플랜 입력

# 이미 schema.sql 을 적용한 DB 라면 새 기능의 변경분만 적용한다 (새 DB 는 위 schema.sql 만 실행)
mysql -h127.0.0.1 -P3306 -uroot -p iam < sql/migrations/001_email_verification_password_reset.sql
```

### 2. 서버 실행

```bash
chmod +x gradlew            # 실행 권한이 없는 경우
./gradlew test              # 컴파일과 테스트 (H2 MySQL 모드, 같은 sql/schema.sql 적용)
./gradlew bootRun           # 서버 기동 (포트 8080)
```

### 3. Swagger로 테스트

서버를 띄운 뒤 <http://localhost:8080/swagger-ui.html> 을 엽니다. (OpenAPI 문서: `/v3/api-docs`)

1. `POST /api/auth/register` 로 계정을 만듭니다. (예시 값이 채워져 있음)
2. 이메일 인증을 합니다. 메일 모드가 `log`(기본)이면 서버 로그의 `[DEV MAIL] 이메일 인증 ... link=...` 줄에서 링크의 `token=` 뒤 값을 복사해 `POST /api/auth/verify-email` 의 `token` 에 넣고 실행합니다. (인증 전에는 로그인이 403 `email_not_verified` 로 거부됩니다.)
3. `POST /api/auth/login` 을 실행하고 응답의 `accessToken` 을 복사합니다.
4. 화면 우측 상단 **Authorize** 에 토큰만 붙여 넣습니다 (`Bearer ` 접두어는 입력하지 않음).
5. 자물쇠 표시가 있는 `GET /api/me`, `POST /api/auth/logout-all` 을 호출합니다.
6. `POST /api/auth/refresh` 는 응답의 `refreshToken` 을 요청 본문에 넣어 호출합니다. refresh token은 1회용이므로 응답으로 받은 새 값으로 바꿔서 다시 사용해야 하고, 이미 쓴 값을 다시 넣으면 401이 되며 같은 로그인 계열이 모두 폐기됩니다.

비밀번호 재설정도 같은 방식입니다. `POST /api/auth/forgot-password` 를 실행하고, 서버 로그의 `[DEV MAIL] 비밀번호 재설정 ... link=...` 에서 토큰을 복사해 `POST /api/auth/reset-password` 에 `token` 과 `newPassword` 를 넣어 실행합니다.

### 4. 디버그

**디버그 프로필** (`application-debug.yml`): 로그인/갱신 흐름, Spring Security 필터 체인, 요청 매핑, 실행 SQL(포맷 적용)을 DEBUG로 출력합니다. 바인딩 파라미터 로그는 비밀번호 해시와 토큰 해시가 노출되므로 기본은 꺼져 있고, 파일의 주석을 해제하면 켜집니다. 로컬 전용이며 운영에서는 사용하지 않습니다.

```bash
SPRING_PROFILES_ACTIVE=debug ./gradlew bootRun
# 또는
./gradlew bootRun --args='--spring.profiles.active=debug'
```

**원격 디버거 접속** (브레이크포인트):

```bash
SPRING_PROFILES_ACTIVE=debug ./gradlew bootRun --debug-jvm   # 5005 포트에서 디버거 접속을 기다린 뒤 시작
```

- IntelliJ: Run > Edit Configurations > **Remote JVM Debug** (host `localhost`, port `5005`)를 만들어 실행합니다.
- IntelliJ에서 직접 실행할 때는 `Application`의 Run Configuration에 Active profiles `debug`를 지정하고 Debug 모드로 실행하면 됩니다.
- 접속 대기 없이 바로 시작하려면 `JAVA_TOOL_OPTIONS='-agentlib:jdwp=transport=dt_socket,server=y,suspend=n,address=*:5005'` 환경변수를 지정합니다.

참고: 프로필은 `.env`가 아니라 OS 환경변수나 실행 인자로 지정해야 합니다 (프로필 활성화가 `.env`를 읽기 전에 결정됨).

**보안 이벤트 로그** (프로필과 무관하게 항상 출력): 로그인 성공(INFO), 계정 잠금과 refresh token 재사용 감지(WARN). 이메일과 비밀번호는 로그에 남기지 않고 사용자 UUID만 남깁니다.
