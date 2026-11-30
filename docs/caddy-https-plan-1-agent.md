# 작업 계획서 1 AI 에이전트의 Caddy HTTPS 구성

작성일 2026-11-30 (KST)

목표는 GCP Compute Engine Linux VM 한 대에서 실행하는 서버에 Caddy를 추가하여, DuckDNS 도메인의 HTTPS 접속과 HTTP에서 HTTPS로의 자동 리다이렉트를 제공하는 것이다. AI 에이전트는 저장소의 설정 변경과 재현 가능한 검증까지 수행하고, 계정 설정과 운영 VM 적용은 [작업 계획서 2](caddy-https-plan-2-operator.md)에 따라 운영 담당자가 수행한다.

저장소에 설정과 운영 절차를 반영했다. 공개 도메인 및 운영 VM 인수는 계획서 2에서 진행한다.

## 1 전제와 완료 기준

| 항목 | 작업 기준 |
| --- | --- |
| 운영 환경 | GCP Linux VM 한 대, 기존 Docker Compose의 서버 한 개와 PostgreSQL 유지 |
| 공개 주소 | 운영 담당자가 확보한 `이름.duckdns.org` 한 개 |
| 인증서 | Caddy가 Let’s Encrypt의 서버 TLS 인증서를 자동 발급하고 갱신 |
| 도메인 인증 | Caddy 기본 HTTP-01 및 TLS-ALPN-01 사용. DNS-01과 와일드카드는 범위 밖 |
| 외부 진입점 | TCP 80과 443은 Caddy에만 연결. 서버 8081의 호스트 포트 공개 제거 |
| 내부 통신 | Caddy → `server:8080`은 같은 VM의 Docker 네트워크에서 HTTP 사용 |
| 로컬 개발 | 기존 `docker compose up -d --build`와 HTTP 개발 흐름 유지 |
| 데이터 | DB 스키마 변경 없음. 기존 Compose 프로젝트 이름과 `postgres-data` 볼륨 유지 |

성공 기준은 HTTP 요청이 경로와 쿼리를 유지한 HTTPS 주소로 전환되고, HTTPS에서 `/health`, 관리자 로그인과 세션, 근로자 API, 관리자 SSE가 동작하는 것이다. 외부에서는 8081과 DB 포트로 직접 접근할 수 없어야 한다. 실제 공개 인증서와 GCP 네트워크 검증은 계획서 2의 운영 인수 항목으로 남긴다.

Let’s Encrypt는 인증기관이며, 발급 대상은 해당 서버 도메인의 TLS 인증서다. 사용자 기기에 사설 루트 CA를 설치하거나 별도 Certbot을 함께 운영하지 않는다. [Caddy 자동 HTTPS](https://caddyserver.com/docs/automatic-https)

## 2 현재 구성과 변경 대상

현재 [compose.yaml](../compose.yaml)은 서버를 `${DOCKER_SERVER_PORT:-8081}:8080`으로 호스트에 공개한다. DB는 loopback에만 공개한다. [운영 설정](../src/main/resources/application-prod.properties)은 이미 `server.servlet.session.cookie.secure=true`를 사용한다.

[관리자 SSE](../src/main/java/org/example/workersafety_server/controller/api/AdminSseController.java)는 `/api/admin/stream`에서 `text/event-stream`을 반환한다. [로그인 시도 제한](../src/main/java/org/example/workersafety_server/security/LoginAttemptFilter.java)은 `request.getRemoteAddr()`를 사용하므로, 프록시 적용 후에도 실제 클라이언트 IP를 올바르게 인식해야 한다.

| 파일 | 예정 작업 |
| --- | --- |
| `compose.https.yaml` 신규 | 운영용 덮어쓰기 설정. Caddy 추가, 서버 호스트 포트 제거, `prod` 프로필 지정 |
| `deploy/caddy/Caddyfile` 신규 | 도메인, Let’s Encrypt issuer, 자동 HTTPS와 내부 프록시 설정 |
| `.env.example` | `HTTPS_DOMAIN`, `ACME_EMAIL`의 용도와 운영 입력 예시 추가 |
| `src/main/resources/application-prod.properties` | 전달 헤더 처리와 Tomcat 리다이렉트 설정 추가 |
| `README.md` | 운영 전용 Compose 명령, 접속 주소, 검증과 유지보수 절차 추가 |
| 기존 테스트 또는 필요한 최소 검증 코드 | 실제 HTTP 프록시 경유 시 HTTPS 인식과 클라이언트 IP 처리가 회귀하지 않도록 검증 |

기존 API 응답 계약, 인증 정책, DB 스키마 및 화면 기능은 변경하지 않는다. 모바일 저장소 수정은 별도 담당자 작업으로 연결한다.

## 3 구현 순서와 검증

| 순서 | AI 에이전트 작업 | 검증 및 산출물 |
| --- | --- | --- |
| 1 | 작업 트리, 적용 지침, Spring Boot 버전, Docker와 Compose 실행 가능 여부 확인 | 기존 사용자 변경과 충돌하지 않는 변경 범위 확정. 도구 제한은 검증 결과에 기록 |
| 2 | 운영용 Compose 덮어쓰기 작성 | 병합 결과에서 서버 호스트 포트가 없고 Caddy에 TCP 80·443만 공개됨을 확인 |
| 3 | Caddyfile과 입력값 작성 | `caddy adapt`, `caddy validate` 성공. 도메인 입력 누락 시 실행 전에 실패 |
| 4 | Spring Boot 프록시 설정 적용 | HTTPS 리다이렉트, Secure 쿠키, 실제 클라이언트 IP와 위조 헤더 처리 확인 |
| 5 | 임시 DB와 분리된 테스트 환경에서 프록시 검증 | 아래 검증표의 자동화 가능한 항목 통과. 운영 DB·인증서 볼륨 사용 금지 |
| 6 | README와 계획서 2의 적용 명령을 구현 결과에 맞게 확정 | 운영자가 실행할 명령, 고정 이미지 버전, 필수 도구 버전, 미검증 항목 전달 |

### 운영용 Compose

`compose.yaml`을 기본 파일로 두고 `compose.https.yaml`을 명시적으로 함께 사용한다. `compose.override.yaml`처럼 로컬 실행에도 자동 적용되는 파일명은 사용하지 않는다.

운영 명령의 형태는 다음으로 통일한다.

```bash
docker compose -f compose.yaml -f compose.https.yaml up -d --build
```

구현 조건은 다음과 같다.

- `server.ports`를 `!reset []`로 제거한다. 단순히 `ports: []`를 추가하면 기존 공개 포트가 병합 결과에 남을 수 있다. 프로젝트의 도구 기준은 Docker Compose v2.24.4 이상으로 두고, 실제 사용하는 버전에서 `!reset` 파싱과 결과를 확인한다. [Compose 병합 규칙](https://docs.docker.com/reference/compose-file/merge/)
- 운영 덮어쓰기에서 `SPRING_PROFILES_ACTIVE: prod`를 명시하여 기존 로컬 `.env` 값이 운영에 그대로 적용되지 않게 한다.
- Caddy는 공식 이미지의 검증한 패치 버전을 고정한다. 적용 시점의 태그와 이미지 식별자를 인수 기록에 남기며 `latest`를 사용하지 않는다.
- Caddy에는 `HTTPS_DOMAIN`, `ACME_EMAIL`만 전달한다. 도메인은 스킴·포트·경로가 없는 호스트명이며 Compose 필수값 검사로 누락을 차단한다.
- 설정 디렉터리를 `/etc/caddy`에 읽기 전용 마운트하고, `/data`와 `/config`는 각각 named volume으로 둔다. `/data`는 인증서와 개인키를 저장하므로 삭제하지 않는다. [공식 Docker 이미지](https://hub.docker.com/_/caddy)
- 기존 DB loopback 포트와 볼륨은 유지한다. Caddy 관리 API 포트 2019는 호스트에 공개하지 않는다. HTTP/3용 UDP 443은 이번 필수 범위에 포함하지 않는다.
- 자동 재시작을 설정한다. `depends_on`만으로 서버의 준비 완료를 보장한다고 간주하지 않고, 기동 후 `/health`로 준비 상태를 확인한다.

`docker compose ... config --quiet`로 구문을 검사한다. 전체 `config` 출력에는 DB 비밀번호가 포함될 수 있으므로 공유하지 않는다. 포트와 볼륨 검증은 필요한 필드만 추출하거나 비밀값을 가린 결과로 남긴다.

### 인증서와 HTTP 리다이렉트

`{$HTTPS_DOMAIN}` 사이트 블록에서 `reverse_proxy server:8080`을 설정한다. HTTP 전용 사이트 주소를 사용하거나 `auto_https off`를 지정하지 않는다. HTTP에서 HTTPS로의 전환은 Caddy 자동 HTTPS에 맡기며 경로별 수동 리다이렉트 규칙은 추가하지 않는다.

사용자가 Let’s Encrypt를 지정했으므로 `tls`의 `issuer acme`와 production 디렉터리 `https://acme-v02.api.letsencrypt.org/directory`를 명시한다. 기본 다중 CA 동작에 의존해 발급기관이 달라지는 것을 피한다. `ACME_EMAIL`은 ACME 계정 연락용으로 사용한다. [TLS issuer 설정](https://caddyserver.com/docs/caddyfile/directives/tls)

공개 ACME 검증을 반복해야 할 때는 별도 테스트 도메인·격리된 프로젝트와 인증서 볼륨에서 staging을 사용한다. staging 인증서는 사용자 기기가 신뢰하지 않으며, production 볼륨에 섞거나 운영 인증서로 인수하지 않는다. [Let’s Encrypt 발급 제한](https://letsencrypt.org/docs/rate-limits/)

### Spring Boot 프록시와 실시간 연결

현재 Spring Boot 4.1 계열에 맞춰 다음 운영 설정을 적용하고, 실제 의존성 버전의 설정 메타데이터와 실행 결과로 지원 여부를 확인한다.

```properties
server.forward-headers-strategy=native
server.tomcat.redirect-context-root=false
```

Caddy가 설정하는 `X-Forwarded-For`, `X-Forwarded-Proto`, `X-Forwarded-Host`를 사용한다. Tomcat의 신뢰 프록시 범위에 실제 Docker 프록시 주소가 포함되는지 확인하고, 모든 주소를 무조건 신뢰하도록 범위를 비우지 않는다. 별도 `ForwardedHeaderFilter`를 중복 등록하지 않는다. [Spring Boot 4.1 프록시 설정](https://docs.spring.io/spring-boot/4.1/how-to/webserver.html)

외부에서 들어온 `Forwarded` 등 충돌하는 전달 헤더가 서버에 영향을 주지 않도록 Caddy에서 제거하고, Caddy가 재설정하는 헤더를 기준으로 검증한다. 공격자가 임의의 전달 헤더를 보내 IP 제한을 우회하거나 HTTP 주소로 리다이렉트시킬 수 없어야 한다. [Caddy 전달 헤더](https://caddyserver.com/docs/caddyfile/directives/reverse_proxy)

Caddy는 `text/event-stream` 응답을 즉시 전달한다. 처음부터 전역 `flush_interval -1` 같은 추가 설정을 넣지 않고 실제 SSE로 동작을 확인한다. 연결을 끊는 프록시 타임아웃을 추가하지 않으며, 기존 25초 heartbeat와 5분 SSE 만료 후 재연결을 검증한다. 세션과 CSRF 보호는 유지한다. [Caddy 스트리밍 처리](https://caddyserver.com/docs/caddyfile/directives/reverse_proxy)

## 4 검증표

테스트 환경에서는 사설 인증서나 테스트 CA를 사용할 수 있지만, 공용 인증서 발급 성공과 구분한다. 운영 인수는 신뢰 저장소 검증을 켠 실제 클라이언트로 수행한다.

| 검증 항목 | 방법 | 통과 기준 |
| --- | --- | --- |
| 로컬 개발 유지 | 기본 Compose만으로 기존 `/health` 호출 | 기존 HTTP 주소에서 정상 응답 |
| 운영 포트 | 병합 설정 및 기동 컨테이너 확인 | 서버 호스트 포트 없음. Caddy 80·443, DB loopback만 유지 |
| HTTP 전환 | 인증정보 없이 `/health?probe=1`에 HTTP GET | 기본 308과 정확한 HTTPS `Location`, 경로·쿼리 유지 |
| POST 전환 | 본문 없는 비인증 테스트 요청으로 확인 | POST를 GET으로 바꾸는 규칙이 없고 308 반환 |
| HTTPS 상태 | 테스트 CA를 신뢰하는 클라이언트로 `/health` 호출 | HTTP 200, `status=UP`, 인증서 검증 성공 |
| 관리자 | 로그인·보호 페이지·CSRF 요청·로그아웃 | 세션 유지, HTTPS 주소 유지, Secure·HttpOnly 쿠키, CSRF 정상 |
| 클라이언트 IP | 실제 프록시 경유 요청과 조작한 전달 헤더 비교 | 서버가 Caddy 주소로 모든 사용자를 묶지 않으며 외부 임의 IP를 신뢰하지 않음 |
| 근로자 API | 테스트 계정으로 HTTPS 로그인·프로필 조회·이벤트 저장 | 기존 상태 코드와 응답 계약 유지 |
| SSE | 로그인 세션으로 스트림 열고 테스트 이벤트 생성 | 이벤트 지연 버퍼링 없음, heartbeat 수신, 만료·재시작 후 재연결 |
| 인증서 영속화 | Caddy 컨테이너를 재생성한 뒤 재접속 | 같은 데이터 볼륨 사용, 불필요한 재발급 없이 정상 접속 |
| 기존 회귀 검사 | Docker 실행 상태에서 `./mvnw -B clean verify` 또는 Windows의 `.\mvnw.cmd -B clean verify` | 기존 Testcontainers 검사 통과 |

기존 MockMvc 테스트만으로 실제 Caddy와 Tomcat의 전달 헤더 처리를 검증했다고 판정하지 않는다. 실제 HTTP 경유 검사를 수행한다. 자동화 코드는 프록시 때문에 달라지는 동작을 확인하는 최소 범위로 추가한다.

## 5 운영 담당자에게 전달할 항목

- 변경 파일 목록과 검토 가능한 diff, 검증한 커밋 SHA.
- 고정한 Caddy 이미지 버전·식별자, 검증한 Docker 및 Compose 버전.
- `.env`에 추가할 항목과 운영용 명령. 실제 비밀번호와 DuckDNS 토큰은 포함하지 않는다.
- 검증표의 통과·실패·미실행 결과와 이유. 실제 도메인이 필요한 검사는 계획서 2로 연결한다.
- 기존 Compose 프로젝트와 DB 볼륨을 유지하는 배포·복구 절차.

에이전트의 인계 완료는 저장소 산출물과 가능한 검증이 준비된 시점이다. 운영 HTTPS 완료는 계획서 2의 외부 접속 인수를 통과한 시점이다.

## 6 실행 결과 기록

| 항목 | 구현 후 기록 |
| --- | --- |
| 구현 커밋 SHA | 작업 트리 변경분, 커밋 전 |
| Caddy 이미지 버전 | `caddy:2.11.9-alpine` |
| Docker 및 Compose 검증 버전 | Compose v5.5.1로 병합 설정 검사. Docker 엔진 접근 불가 |
| Compose 병합 | 예시 환경변수로 성공. 서버 host ports 제거, Caddy TCP 80·443과 데이터 볼륨 확인 |
| 필수 입력값 누락 검사 | `HTTPS_DOMAIN`, `ACME_EMAIL`가 없으면 Compose가 오류로 종료함을 확인 |
| Caddy 설정 문법 및 컨테이너 경유 | `caddy` 실행 파일과 Docker 엔진이 없어 미실행 |
| 로컬 및 실제 프록시 검증 | Docker 엔진 접근 불가로 미실행 |
| Maven 회귀 검사 | 사용자 요청 범위에서 테스트 실행 안 함 |
| 공개 도메인과 운영 인수 | 계획서 2에서 기록 |
