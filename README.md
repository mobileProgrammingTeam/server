# 근로자 안전 관리 서버

근로자 안전 이벤트, 근로자 계정, 관리자 기능을 제공하는 REST API 서버입니다.

- Java 17, Maven, Spring Boot, Spring Security, Thymeleaf, Spring Data JPA, PostgreSQL
- 근로자 계정 생성, 로그인, 프로필 관리, 안전 이벤트 보고 및 관리자 콘솔 제공

## 로컬 Docker 실행

Docker와 Docker Compose를 설치하고 Docker를 실행합니다. 프로젝트 루트에 `.env` 파일이 없다면 예제 파일을 복사합니다.

```powershell
Copy-Item .env.example .env
```

`.env`에서 다음 값을 설정합니다.

- `POSTGRES_PASSWORD`: 사용할 데이터베이스 비밀번호로 변경합니다.
- `ADMIN_LOGIN_ID`, `ADMIN_INITIAL_PASSWORD`: 초기 관리자 계정을 설정합니다.
- `SPRING_PROFILES_ACTIVE=local`: 로컬 HTTP 접속에 사용합니다. `.env.example`의 기본값입니다.
- `DOCKER_SERVER_PORT=8081`: 서버에 접속할 호스트 포트입니다.

다음 명령어로 서버 이미지를 빌드하고 PostgreSQL과 서버를 백그라운드에서 실행합니다. JDK와 Maven은 Docker 이미지 내부에서 사용하므로 별도로 설치할 필요가 없습니다.

```powershell
docker compose up -d --build
```

기본 설정에서 관리자 콘솔은 `http://localhost:8081/admin/login`, 서버 상태 확인 주소는 `http://localhost:8081/health`입니다. `DOCKER_SERVER_PORT`를 변경했다면 해당 포트로 접속합니다.

서버 로그를 확인하려면 다음 명령어를 실행합니다.

```powershell
docker compose logs -f server
```

종료할 때는 다음 명령어를 실행합니다. 데이터베이스 데이터는 `postgres-data` 볼륨에 유지됩니다.

```powershell
docker compose down
```

## GCP Compute Engine에서 HTTPS로 실행

Linux VM 1대에 Git, Docker Engine, Docker Compose 플러그인을 준비하고 저장소를 클론합니다. 승인된 릴리스 태그로 체크아웃한 뒤 `.env`를 만들고 운영 비밀값을 설정합니다.

```bash
git clone https://github.com/mobileProgrammingTeam/server.git
cd server
git checkout v1.0.0
cp .env.example .env
chmod 600 .env
```

`.env`에서 `POSTGRES_PASSWORD`, `ADMIN_LOGIN_ID`, `ADMIN_INITIAL_PASSWORD`를 안전한 값으로 설정하고 `HTTPS_DOMAIN`을 DuckDNS 호스트명(예: `workersafety.duckdns.org`), `ACME_EMAIL`을 인증서 운영 연락처로 지정합니다. `SPRING_PROFILES_ACTIVE=prod`도 설정합니다. 날씨 조회를 쓸 때는 현장의 위도와 경도를 설정합니다. `.env`를 저장소에 커밋하거나 로그에 출력하지 않습니다.

```bash
docker compose -f compose.yaml -f compose.https.yaml config --quiet
docker compose -f compose.yaml -f compose.https.yaml up -d --build
docker compose -f compose.yaml -f compose.https.yaml ps
docker compose -f compose.yaml -f compose.https.yaml logs --tail=100 caddy server
curl --fail --show-error "https://${HTTPS_DOMAIN}/health"
```

DuckDNS A 레코드는 VM의 고정 외부 IPv4 주소를 가리켜야 합니다. 서비스하지 않는 IPv6의 잘못된 AAAA 레코드는 제거합니다. GCP와 VM 방화벽에서 TCP 80·443을 Caddy에 허용하고 8081, DB, Caddy 관리 포트 2019는 외부에 열지 않습니다. HTTP 요청은 Caddy가 HTTPS로 전환합니다. 클라이언트는 인증 정보와 토큰을 처음부터 `https://${HTTPS_DOMAIN}`으로 보내야 합니다. Caddy의 인증서 데이터는 `caddy-data` 볼륨에 보관하므로 `docker compose down -v`를 실행하지 않습니다. 관리자 SSE는 25초 heartbeat와 5분 연결 만료·재연결을 점검합니다. Docker Compose v2.24.4 이상을 사용합니다.

서버를 갱신할 때 새 태그를 체크아웃하고 같은 두 Compose 파일을 지정해 다시 빌드합니다. `docker compose down`은 DB와 Caddy 인증서 볼륨을 유지합니다. `docker compose down -v`는 운영 데이터와 인증서 저장소를 삭제하므로 사용하지 않습니다. 이전 이미지로 롤백하기 전에 새 스키마와 호환되는지 확인하고, DB 복원은 백업과 복원 범위를 확인한 뒤 수행합니다.

HTTP에서 HTTPS로의 전환, 공개 인증서 발급, 관리자 로그인·쿠키, 근로자 앱 HTTPS 요청, SSE 자동 갱신을 외부 클라이언트에서 확인합니다. Caddy 갱신 로그를 주기적으로 확인하고 인증서 만료 시각을 점검합니다. 로컬 개발은 기존 기본 Compose 파일만 사용하며 `http://localhost:8081`로 접속합니다.

## API

근로자는 `POST /api/worker/auth/login`으로 로그인합니다. 근로자 API를 호출할 때는 반환된 토큰을 `Authorization: Bearer <accessToken>` 헤더에 담아 전송합니다. 관리자 API는 관리자 로그인 세션과 CSRF 토큰을 사용합니다.

### 로그인한 근로자 프로필 조회

`GET /api/worker/me`는 Bearer 토큰으로 식별된 근로자의 프로필을 반환합니다. 근로자 ID를 매개변수로 받지 않습니다. 인증되지 않았거나 토큰이 만료, 폐기 또는 그 밖의 사유로 유효하지 않은 경우 HTTP 401을 반환합니다. 응답에는 `Cache-Control: no-store` 헤더가 적용됩니다.

요청 예시:

```http
GET /api/worker/me
Authorization: Bearer <accessToken>
```

응답 예시 (`200 OK`):

```json
{
  "workerId": 1024,
  "workerName": "홍길동",
  "sex": "M",
  "age": 25,
  "enabled": true
}
```

`workerId`는 숫자, `workerName`은 문자열, `sex`는 문자열(`M`, `F`, `U`) 또는 `null`, `age`는 숫자 또는 `null`, `enabled`는 불리언 값입니다. 근로자용 응답에는 관리자 화면 내부의 잠금·삭제 상태가 포함되지 않습니다.

그 밖의 API 오류는 기존 `{ "code": "...", "message": "..." }` 응답 형식을 사용합니다. `PATCH /api/worker/me`는 로그인한 근로자의 프로필을 수정하며, GET 엔드포인트는 저장된 값을 반환합니다.

- [근로자 API](src/main/java/org/example/workersafety_server/controller/api/WorkerController.java)
- [관리자 API](src/main/java/org/example/workersafety_server/controller/api/AdminApiController.java)
- [데이터베이스 스키마](src/main/resources/schema-postgresql.sql)

### 관리자 운영 기능

- 관리자 역할은 `ADMIN`(조회·변경)과 `VIEWER`(조회)로 나뉩니다. VIEWER의 쓰기 API는 HTTP 403으로 거부합니다. 메시지 읽음 표시는 VIEWER에게 허용됩니다. 관리자 계정 관리 API와 화면은 ADMIN 전용입니다.
- `GET/PUT /api/admin/settings`에서 통신 지연·오프라인 기준과 우선 알림 표시값을 관리합니다. 기본값은 지연 15분, 오프라인 60분, 위험도 `HIGH`이며, 지연 기준은 오프라인 기준보다 짧아야 합니다.
- `GET/POST /api/admin/zones`, `GET/PATCH/DELETE /api/admin/zones/{zoneId}`, `PATCH /api/admin/workers/{workerId}/zone`에서 구역 및 수동 작업자 배정을 관리합니다. 배정된 작업자가 있는 구역은 먼저 배정 해제해야 삭제할 수 있습니다. 이는 실시간 위치 정보가 아닙니다.
- `PATCH /api/admin/me/password`는 임시 비밀번호를 현재 비밀번호로 확인하고 새 비밀번호로 바꾸며, 성공하면 세션을 종료합니다. 신규 관리자는 최초 로그인에서 변경해야 합니다.
- `GET /api/admin/reports?q=&workerId=&from=&to=&page=&size=`는 처리 완료 이력을 검색합니다. `workerId`는 정확히 일치하며, `from`은 포함, `to`는 미포함입니다. API 날짜는 ISO-8601 Instant(UTC `Z` 포함)이고 관리자 화면은 한국 시각을 입력해 API 경계에서 UTC Instant로 변환합니다. `GET /api/admin/reports/export?q=&workerId=&from=&to=`는 같은 조건을 반복 읽기 스냅샷과 정렬 키 순회로 내보내며, 전체 결과를 메모리에 적재하지 않습니다.
- `POST /api/admin/weather/notices`, `GET /api/admin/weather/notices?beforeNoticeId=&size=`, `GET /api/admin/weather/notices/unread-count`, `PATCH /api/admin/weather/notices/{noticeId}/read`는 활성 관리자별 메시지 전달·페이지 이력·읽음 수를 관리합니다. 접속 중인 관리자는 SSE 알림을 받고, 공통 헤더 읽음 수는 60초 주기와 페이지 복귀 때도 갱신됩니다. 오프라인 관리자는 재접속 후 저장된 이력을 조회할 수 있습니다.
- 통신 상태는 마지막 서버 수신 시각 기준입니다. 워치 요약 수신은 앱이 전달한 시각이며, 이 계약만으로 워치 연결 여부·실시간 위치·심박 수치·산소포화도 수치를 알 수 없습니다.

## 테스트

테스트는 Testcontainers를 통해 임시 PostgreSQL 데이터베이스를 사용합니다. 다음 명령어로 실행합니다.

```powershell
.\mvnw.cmd clean verify
```
