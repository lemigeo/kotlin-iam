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
- **서비스와 플랜:** IAM을 사용하는 서비스를 `services`에 등록합니다. IAM 자신도 서비스 `IAM`으로 등록됩니다. 플랜은 포함하는 서비스와 서비스별 사용 시간 쿼터를 가집니다. 쿼터는 초 단위이며 1시간 쿼터(`plan_services.hourly_seconds`)와 1일 쿼터(`daily_seconds`)를 따로 두고 둘 다 적용합니다. NULL은 해당 구간 제한 없음이고, 1시간 쿼터는 1일 쿼터보다 클 수 없습니다.
- **사용 시간 차감:** 서비스는 사용 전에 사용 시작 시각과 사용할 시간(초)을 미리 계산해 `POST /api/usage/services/{serviceCode}`로 보냅니다(사용자 본인의 access token 사용). IAM은 구성원의 역할 권한, 활성 좌석(계약 플랜), 플랜의 서비스 쿼터를 확인하고 허용되면 `service_usage_events`에 기록합니다(선차감).
  - 쿼터는 계약 플랜 + 서비스 단위로 그 플랜의 구성원이 함께 씁니다.
  - 1시간 쿼터는 시작 시각 기준 최근 1시간(슬라이딩), 1일 쿼터는 시작 시각의 UTC 날짜(한국 시간 오전 9시 초기화) 합계로 판단합니다. 사용 시간은 시작 시각에 모두 속한 것으로 봅니다.
  - 시작 시각은 현재 기준 1시간 전부터 1분 뒤까지 받습니다.
  - 같은 계약 플랜의 동시 요청은 `contract_plans` 행 잠금(`SELECT ... FOR UPDATE`)으로 직렬화하고, `requestKey`가 같은 재시도는 한 번만 차감합니다.
  - 초과하면 429 `quota_exceeded`와 `Retry-After`(다시 쓸 수 있을 때까지 초), 어느 쿼터인지(`window`: `HOURLY`/`DAILY`)를 돌려줍니다. 요청 하나가 쿼터보다 크면 422 `request_exceeds_quota`입니다.
  - 사용에 실패하면 서비스가 차감 응답의 `usageId`로 `POST /api/usage/{usageId}/refund`를 호출해 사용량을 돌려받습니다. 실패 전까지 실제로 쓴 시간(`usedSeconds`, 생략 시 0)을 뺀 나머지를 환급합니다. 기록은 지우지 않고 `refunded_seconds`에 남기며, 쿼터에는 `seconds - refunded_seconds`만 셉니다. 한 기록은 한 번만 환급되고 다시 요청하면 이전 결과를 돌려줍니다. 본인 기록만 환급할 수 있습니다.
  - 실패 환급은 같은 `requestKey`에 대해 1회만 가능합니다. 환급된 키로 다시 차감하면 다음 시도(`attempt`)로 새로 기록하고, 그 시도는 본인이 환급할 수 없습니다(409 `refund_limit_exceeded`). 쿼터는 시간이 지나면 다시 생기므로 환급 기한은 없습니다.
  - IAM 관리자는 `POST /api/admin/usage/{usageId}/refund`로 어느 구성원의 기록이든 환급할 수 있으며, 같은 키 1회 제한을 적용받지 않습니다. 환급자는 `refunded_by`에 남습니다.
- **조직과 구성원:** IAM 관리자가 고객 조직을 만들고 구성원을 추가합니다. 구성원 추가는 이메일로 계정을 찾아 연결하고, 계정이 없으면 함께 만든 뒤 인증 메일을 보냅니다(인증 전 로그인 불가). 제거된 구성원을 다시 추가하면 같은 행을 다시 활성화합니다. 운영 조직(SYSTEM)은 초기 설정 스크립트로만 만듭니다.
- **역할:** 조직 구성원에게 서비스 중 특정 서비스의 사용 권한만 위임합니다. 역할은 조직에 속하고 서비스 목록을 가지며, 같은 조직의 구성원에게 할당합니다. 구성원은 여러 역할을 가질 수 있고 권한은 합집합입니다. 조직 구성원의 `role`(OWNER/ADMIN/MEMBER)은 조직 관리 권한이고, 역할은 서비스 사용 권한으로 서로 다릅니다.
- **위임 범위:** 고객 조직의 역할에는 그 조직의 활성 계약 플랜에 포함된 서비스만 넣을 수 있습니다. `internal_only` 서비스(IAM)는 운영 조직(`organizations.kind = 'SYSTEM'`)의 역할에만 넣을 수 있고 플랜에는 넣을 수 없습니다.
- **권한 검사:** 요청마다 사용자가 역할로 받은 서비스를 조회해 `SERVICE_<서비스 코드>` 권한으로 설정합니다. 권한은 토큰에 넣지 않으므로 역할 변경이 즉시 반영됩니다. `/api/admin/**`은 `SERVICE_IAM` 권한이 필요하며, IAM 서비스 권한은 조직, 유저, 서비스, 플랜 등 IAM API 서버의 모든 관리 기능을 담당합니다.
- **관리자 보호:** IAM 권한을 가진 사용자가 한 명도 남지 않게 되는 변경(역할 해제, 역할 삭제, 역할에서 IAM 제외)은 409 `last_iam_admin`으로 거부하고, IAM 서비스는 비활성화할 수 없습니다.
- **초기 설정:** `scripts/bootstrap.sh`가 IAM 서비스, 운영 조직, 기본 관리자 계정을 만들고 관리자에게 IAM 서비스 권한(운영 조직의 `IAM_ADMIN` 역할)을 부여합니다. 비밀번호를 BCrypt로 저장해야 해서 SQL이 아니라 애플리케이션의 `bootstrap` 프로필(웹 서버 없이 실행 후 종료)로 처리합니다. 여러 번 실행해도 결과가 같고, 이미 있는 계정의 비밀번호는 바꾸지 않습니다.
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
| GET | `/api/me/services` | Bearer | 역할로 받은 서비스 코드 목록 |
| POST | `/api/usage/services/{serviceCode}` | Bearer | 서비스 사용 시간 차감 (`startedAt`, `seconds`, `orgId`, `requestKey`). 응답에 `usageId` |
| POST | `/api/usage/{usageId}/refund` | Bearer | 사용 실패 시 사용량 환급 (`usedSeconds`, `reason`) |
| GET | `/api/admin/usage/{usageId}` | IAM | 사용 기록 조회 (시도 번호, 환급 여부·사유·환급자) |
| POST | `/api/admin/usage/{usageId}/refund` | IAM | 관리자 환급 |
| GET, POST | `/api/admin/services` | IAM | 서비스 목록, 등록 |
| PATCH | `/api/admin/services/{code}` | IAM | 서비스 이름, 상태(ACTIVE/DISABLED) 변경 |
| GET | `/api/admin/plans` | IAM | 플랜 목록과 포함 서비스·사용 시간 |
| PUT, DELETE | `/api/admin/plans/{planCode}/services/{serviceCode}` | IAM | 플랜에 서비스 추가·사용 시간 쿼터(`hourlySeconds`, `dailySeconds`) 변경, 제외 |
| GET, POST | `/api/admin/organizations` | IAM | 조직 목록, 고객 조직 생성 |
| GET | `/api/admin/organizations/{orgId}` | IAM | 조직 조회 |
| GET, POST | `/api/admin/organizations/{orgId}/members` | IAM | 구성원 목록, 구성원 생성 (계정이 없으면 `password`로 계정도 생성) |
| GET, POST | `/api/admin/organizations/{orgId}/roles` | IAM | 조직의 역할 목록, 생성 |
| PATCH, DELETE | `/api/admin/roles/{roleId}` | IAM | 역할 이름·서비스 변경, 삭제 |
| GET | `/api/admin/members/{memberId}/roles` | IAM | 구성원의 역할 목록 |
| PUT, DELETE | `/api/admin/members/{memberId}/roles/{roleId}` | IAM | 구성원에게 역할 할당, 해제 |

인증 열의 IAM은 Bearer 토큰과 `SERVICE_IAM` 권한이 필요하다는 뜻입니다 (없으면 403 `forbidden`).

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
| `IAM_ADMIN_EMAIL` | 초기 설정 스크립트가 만드는 관리자 로그인 이메일. 기본값 `admin@iam.local` | 선택 | `admin@<domain>` |
| `IAM_ADMIN_PASSWORD` | 초기 설정 스크립트가 관리자 계정을 새로 만들 때 쓰는 비밀번호 (10자 이상, 72바이트 이하). 계정이 이미 있으면 사용하지 않음 | 관리자 계정 생성 시 필수 | `<password>` |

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
| `sql/seed/plans.sql` | 기본 플랜(MAX, PRO, BASIC)과 기능 한도 입력. 여러 번 실행해도 안전 | 관리자 |
| `scripts/bootstrap.sh` | IAM 서비스, 운영 조직, 기본 관리자 계정 생성과 IAM 권한 부여. 여러 번 실행해도 안전 | 애플리케이션 계정 (`IAM_DB_*`) |

```bash
mysql -h127.0.0.1 -P3306 -uroot -p < sql/init.sql
mysql -h127.0.0.1 -P3306 -uroot -p iam < sql/schema.sql
mysql -h127.0.0.1 -P3306 -uroot -p iam < sql/seed/plans.sql   # 기본 플랜 입력
```

스키마를 적용한 뒤 초기 설정 스크립트로 IAM 서비스와 기본 관리자 계정을 만듭니다.

```bash
IAM_ADMIN_PASSWORD='<10자 이상>' ./scripts/bootstrap.sh
# 이메일을 바꾸려면 IAM_ADMIN_EMAIL=admin@<domain> 을 함께 지정 (기본값 admin@iam.local)
```

완료되면 `IAM 초기 설정 완료` 로그를 남기고 종료합니다. 만든 관리자 계정은 이메일 인증이 완료된 상태라 바로 로그인할 수 있습니다.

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

관리 API는 초기 설정 스크립트로 만든 관리자 계정으로 로그인한 토큰을 Authorize에 넣고 호출합니다. `GET /api/me/services` 응답에 `IAM`이 있으면 `/api/admin/**`을 쓸 수 있습니다.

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
