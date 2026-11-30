# 작업 계획서 2 운영 담당자의 도메인 준비와 HTTPS 적용

작성일 2026-11-30 (KST)

운영 담당자는 DuckDNS 도메인, GCP 고정 IP와 방화벽, 운영 비밀값을 준비하고, [작업 계획서 1](caddy-https-plan-1-agent.md)의 구현 결과를 VM에 적용한다. 목표는 모바일 앱과 관리자 브라우저가 공개적으로 신뢰되는 HTTPS 주소로 접속하고, HTTP 요청은 같은 주소의 HTTPS로 전환되도록 하는 것이다.

계정·클라우드 작업을 사람이 맡는 것은 이번 작업 분담이다. 이후 별도로 접근 권한과 작업을 위임하면 자동화할 수 있다. Let’s Encrypt 웹사이트에서 인증서를 수동으로 내려받는 절차는 필요하지 않다.

## 1 전체 순서와 담당

| 단계 | 담당 | 선행 조건 | 완료 기준 |
| --- | --- | --- | --- |
| 도메인과 VM 준비 | 운영 담당자 | DuckDNS 및 GCP 계정 접근 | 도메인이 VM의 고정 공인 IP를 가리킴 |
| 저장소 구현 | AI 에이전트 | 계획서 1 | Caddy·운영 Compose·문서·검증 결과 인계 |
| 운영 적용 | 운영 담당자 | 앞의 두 단계 완료 | 같은 DB 볼륨을 유지하며 Caddy와 서버 실행 |
| 외부 인수 | 운영 담당자 및 모바일 담당자 | 인증서 발급 성공 | 리다이렉트·로그인·API·SSE·포트 차단 확인 |
| 운영 유지 | 운영 담당자 | 외부 인수 완료 | 인증서 만료와 갱신 실패, 장애를 확인할 담당자 지정 |

도메인·VM 준비와 저장소 구현은 병행할 수 있다. 아래 배포 명령은 계획서 1에서 `compose.https.yaml`과 `deploy/caddy/Caddyfile`을 구현한 뒤에만 실행한다. Linux VM의 기존 저장소 디렉터리를 기준으로 한다.

## 2 DuckDNS 도메인과 GCP VM 준비

### 도메인과 공인 IP

1. DuckDNS에 로그인하여 사용할 서브도메인 하나를 등록한다. 실제 접속 주소는 `https://선택한이름.duckdns.org`로 정한다.
2. GCP에서 현재 VM의 외부 IP를 고정 주소로 승격하거나 고정 외부 IP를 예약해 연결한다. 임시 외부 IP는 VM 중지 후 시작 시 바뀔 수 있다. 주소 예약·사용에 따른 비용도 확인한다. [GCP 고정 IP](https://docs.cloud.google.com/compute/docs/ip-addresses/configure-static-external-ip-address), [외부 IP 요금](https://cloud.google.com/vpc/network-pricing)
3. DuckDNS의 IPv4 주소를 해당 VM의 고정 공인 IP로 설정한다. IPv6를 실제 서비스하지 않는다면 잘못된 IPv6 주소를 등록하지 않는다.
4. VM 외부 PC에서 다음 조회 결과가 VM 주소와 일치하는지 확인한다. Windows에서는 `Resolve-DnsName` 또는 `nslookup`을 사용해도 된다.

```bash
dig +short A 선택한이름.duckdns.org
dig +short AAAA 선택한이름.duckdns.org
```

IPv6 레코드가 존재하면 Caddy까지 IPv6 접속이 가능해야 한다. 그렇지 않으면 DuckDNS에서 해당 값을 정리한다. Let’s Encrypt가 잘못된 IPv6 서버에 접근하면 IPv4 접속이 정상이어도 인증이 실패할 수 있다. [IPv6 인증 주의점](https://letsencrypt.org/docs/ipv6-support/)

고정 IP를 쓰는 이번 구성에는 주기적인 DDNS 갱신 작업이 필요하지 않다. 추후 동적 IP를 사용한다면 DuckDNS HTTPS API로 자동 갱신하고 실패를 확인하는 절차를 추가한다. IP 갱신 토큰을 Git·로그·공유 문서에 넣지 않는다. HTTP-01 또는 TLS-ALPN-01을 사용하는 Caddy에는 DuckDNS 토큰이 필요하지 않다. [DuckDNS API](https://www.duckdns.org/spec.jsp)

### 방화벽과 포트

GCP VPC 방화벽과 VM의 OS 방화벽을 모두 확인한다. GCP 허용 규칙의 대상 태그 또는 서비스 계정이 해당 VM에 실제로 적용되어야 한다. 현재 SSH 연결과 관리 접근은 유지한 상태에서 변경한다.

| 포트 | 운영 정책 | 확인 사항 |
| --- | --- | --- |
| TCP 80 | 인터넷 → Caddy 허용 | HTTP 접속의 HTTPS 전환과 HTTP-01 인증에 사용 |
| TCP 443 | 인터넷 → Caddy 허용 | HTTPS 서비스와 TLS-ALPN-01 인증에 사용 |
| TCP 8081 | 외부 허용 규칙 제거 | 운영 Compose에서도 서버의 호스트 포트 매핑 제거 |
| TCP 5432 또는 별도 DB 호스트 포트 | 인터넷 차단 | 기존 loopback 매핑 유지 |
| TCP 2019 | 인터넷 차단 | Caddy 관리 API를 호스트에 공개하지 않음 |
| SSH 관리 포트 | 기존 제한된 관리 경로 유지 | HTTPS 적용 때문에 광범위하게 개방하지 않음 |

인증서 발급·갱신을 위해 DNS 조회와 외부 ACME 서버로의 HTTPS 통신도 가능해야 한다. 80·443을 이미 사용하는 프록시나 프로세스가 있으면 역할을 확인한 뒤 충돌을 해소한다. 이름을 모르는 프로세스를 임의로 종료하지 않는다.

이 계획은 HTTP 리다이렉트를 제공하므로 80과 443을 모두 연다. 인증 자체는 HTTP-01의 80 또는 TLS-ALPN-01의 443 중 하나로 가능하다. DNS-01로 전환해도 사용자의 공개 HTTPS 접속에는 443이 필요하다. [Let’s Encrypt 인증 방식](https://letsencrypt.org/docs/challenge-types/)

## 3 배포 전 확인과 백업

운영 담당자는 에이전트로부터 구현 커밋 SHA, 검증 결과, 이미지 버전과 필수 도구 버전을 받는다. 기존 릴리스 태그가 새 HTTPS 설정을 포함한다고 가정하지 않고 실제 배포 커밋을 대조한다.

VM에서 다음을 확인한다.

```bash
git status --short
git rev-parse HEAD
docker version
docker compose version
docker compose ls
docker compose -f compose.yaml ps
```

Docker Compose v2.24.4 이상을 프로젝트 기준으로 사용하며, 에이전트가 검증한 버전과 `!reset` 지원 여부를 확인한다. 현재 Compose 프로젝트 이름, DB 볼륨 이름, 서버 컨테이너와 이미지 ID, 배포 커밋 및 `.env`를 안전한 운영 기록에 남긴다. 기존 서비스가 다른 `-p` 또는 `COMPOSE_PROJECT_NAME`을 사용했다면 이후 모든 명령에도 같은 값을 유지한다. 프로젝트 이름이나 디렉터리를 바꿔 빈 DB 볼륨을 새로 생성하지 않도록 주의한다.

기존 DB가 있으면 적용 전에 백업한다. 아래 명령은 기존 PostgreSQL 컨테이너가 실행 중인 상태에서 사용하며, 현재 프로젝트 이름에 맞는 동일한 Compose 명령을 사용한다.

```bash
umask 077
mkdir -p backups
BACKUP_FILE="backups/workersafety-before-https-$(date +%Y%m%d-%H%M%S).dump"
docker compose -f compose.yaml exec -T database sh -c 'exec pg_dump -U "$POSTGRES_USER" -d "$POSTGRES_DB" -Fc' > "$BACKUP_FILE"
```

명령 종료 코드가 0인지 확인하고 다음 단계로 진행한다. 파일 크기와 목록을 확인한다.

```bash
test -s "$BACKUP_FILE"
docker compose -f compose.yaml exec -T database pg_restore --list < "$BACKUP_FILE" > /dev/null
```

이 검사는 백업 파일 목록 확인이다. 복원 가능성은 격리 DB에서의 복원 절차로 별도 확인한다. 백업은 VM 장애에 대비해 접근이 제한된 별도 저장소에도 보관한다. 비밀번호가 들어 있는 `.env` 백업을 Git이나 공개 저장소에 올리지 않는다.

## 4 구현 코드와 운영 환경값 적용

1. 현재 작업 트리가 깨끗한지 확인하고, 인계받은 HTTPS 구현 커밋을 적용한다. 기존 사용자 변경이 있으면 보존한 뒤 진행한다.
2. 기존 `.env`를 유지하면서 다음 값을 추가하거나 수정한다. 아래 도메인과 이메일은 실제 값으로 교체한다.

```properties
HTTPS_DOMAIN=선택한이름.duckdns.org
ACME_EMAIL=운영담당자이메일
SPRING_PROFILES_ACTIVE=prod
```

`HTTPS_DOMAIN`에는 `https://`, 포트, 경로를 넣지 않는다. 기존 DB 비밀번호와 관리자 초기 설정을 예제 값으로 덮어쓰지 않는다. `.env`는 현재 프로젝트에서 Java Properties로도 읽을 수 있으므로 기존 예제처럼 `KEY=value` 형식을 유지한다.

```bash
chmod 600 .env
docker compose -f compose.yaml -f compose.https.yaml config --quiet
```

구문 검사 실패 시 기동하지 않는다. 전체 `config` 출력을 채팅이나 티켓에 붙이지 않는다. 실제 비밀값이 포함될 수 있다.

## 5 운영 서버 적용

재기동 중 관리자 세션·SSE 연결이 끊기고 짧은 중단이 발생할 수 있으므로 적용 시간을 정한다. 기존 서버를 먼저 내리지 않고 이미지를 준비하고 Caddy 설정부터 검사한다.

```bash
docker compose -f compose.yaml -f compose.https.yaml pull caddy
docker compose -f compose.yaml -f compose.https.yaml build server
docker compose -f compose.yaml -f compose.https.yaml run --rm --no-deps caddy caddy validate --config /etc/caddy/Caddyfile --adapter caddyfile
```

모든 명령 성공을 확인한 뒤 적용한다.

```bash
docker compose -f compose.yaml -f compose.https.yaml up -d
docker compose -f compose.yaml -f compose.https.yaml ps
docker compose -f compose.yaml -f compose.https.yaml logs --tail=100 caddy server
```

Caddy 로그에서 인증서 발급 성공을 확인하고 실제 HTTPS 요청이 성공할 때까지 준비 상태를 확인한다. 컨테이너가 실행 중이라는 사실만으로 인증서 발급 완료를 판정하지 않는다. 발급 오류가 있으면 DNS와 포트부터 확인하고 컨테이너·볼륨을 지우며 반복 재발급하지 않는다.

`ps`에서 서버의 `8080/tcp` 표시는 컨테이너 내부 포트일 수 있다. `0.0.0.0:8081->8080/tcp` 또는 `[::]:8081->8080/tcp` 같은 호스트 매핑이 없어야 한다. DB 포트는 loopback에만 연결되어야 한다.

`docker compose down -v`나 볼륨 정리 명령은 사용하지 않는다. 기존 `postgres-data`와 새 Caddy `/data` 볼륨을 보존한다. [Caddy 데이터 영속화](https://hub.docker.com/_/caddy)

## 6 외부 접속 인수

테스트는 VM 외부 PC와 모바일 네트워크에서도 수행한다. Linux 또는 macOS의 `curl` 예시는 다음과 같다. Windows PowerShell에서는 `curl.exe`를 사용한다.

```bash
curl -sS -D - -o /dev/null 'http://선택한이름.duckdns.org/health?probe=1'
curl --fail --show-error 'https://선택한이름.duckdns.org/health'
curl -sS -D - -o /dev/null 'https://선택한이름.duckdns.org/admin/dashboard'
```

| 항목 | 합격 기준 |
| --- | --- |
| HTTP 접속 | 첫 응답 308, `Location: https://선택한이름.duckdns.org/health?probe=1` |
| HTTPS 상태 | 인증서 오류 없이 HTTP 200, 응답의 `status=UP` |
| 인증서 | 도메인이 SAN과 일치하고 발급 체인이 유효. 만료 전이며 staging·사설 인증서가 아님 |
| 관리자 리다이렉트 | 미로그인 보호 페이지가 HTTPS 로그인 페이지로 연결됨. 내부 `server:8080` 주소 노출 없음 |
| 관리자 로그인 | 로그인·페이지 이동·상태 변경·로그아웃 정상. 세션 쿠키 Secure·HttpOnly 확인 |
| SSE | 개발자 도구에서 `/api/admin/stream` 연결과 heartbeat 확인. 테스트 이벤트가 새로고침 없이 반영되고 5분 만료 후 재연결됨 |
| 근로자 앱 | 실제 기기에서 HTTPS 로그인·프로필 조회·테스트 이벤트 전송 성공 |
| 외부 포트 | VM 공인 IP의 8081·DB 포트·2019 접속 불가. 다른 네트워크에서도 확인 |
| 데이터 유지 | 기존 근로자와 이벤트가 유지되고 새 테스트 이벤트가 저장됨 |
| 재기동 | 합의된 점검 시간에 Caddy 재생성 후 기존 인증서 볼륨으로 다시 정상 접속 |

인증서 검증을 끄는 `curl -k`, 모바일의 모든 인증서 신뢰 설정, HTTP로의 우회를 합격 방법으로 사용하지 않는다. 의도적인 이벤트 전송은 식별 가능한 테스트 계정으로 수행한다.

HTTP 리다이렉트는 최초 HTTP 요청의 평문 전송을 되돌리지 못한다. 따라서 모바일 담당자는 API 기본 주소를 처음부터 `https://선택한이름.duckdns.org`로 변경하고, 모든 인증정보·토큰 요청이 HTTPS인지 확인한다. 앱이 HTTP 리다이렉트를 따라가는지에 의존하지 않는다.

## 7 장애 시 확인과 복구

| 증상 | 먼저 확인할 내용 |
| --- | --- |
| 도메인이 다른 IP로 연결됨 | DuckDNS IPv4·IPv6 값, VM 고정 IP, DNS 전파 |
| 인증서 발급 실패 | Caddy 발급 로그, A·AAAA, GCP와 OS 방화벽, TCP 80·443 충돌, 외부 DNS·HTTPS 통신 |
| HTTPS에서 502 | 서버 기동과 DB 상태, Caddy의 대상 `server:8080`, 같은 Docker 네트워크 연결 |
| HTTP로 잘못 리다이렉트됨 | 운영 프로필, 전달 헤더 처리 설정, 이전 이미지 실행 여부 |
| 로그인 사용자가 함께 제한됨 | Tomcat의 실제 클라이언트 IP 인식, 에이전트의 프록시 검증 결과 |
| 로그인 후 세션이 사라짐 | HTTPS 사용 여부, 쿠키, 프록시 설정, 서버 재기동 여부 |
| 실시간 갱신 지연 | SSE 응답 타입·버퍼링·heartbeat·타임아웃, 재연결 시 세션 상태 |
| 기존 데이터가 사라져 보임 | Compose 프로젝트 이름과 DB 볼륨 매핑. 새 빈 볼륨으로 연결됐는지 우선 확인 |

복구는 다음 순서로 진행한다.

1. 적용한 커밋·이미지 ID와 오류 로그를 기록한다. 인증서 개인키·비밀번호·쿠키·토큰은 공유 로그에서 제외한다.
2. Caddy 설정만 문제라면 검증한 이전 Caddyfile로 복구하고 `caddy validate` 성공 후 같은 운영 Compose로 Caddy를 재생성한다. 이번 최초 도입에서 정상 설정이 없다면 원인을 수정한 설정을 검증한다.
3. 서버 변경 문제라면 이전 서버 이미지와 해당 버전에서 검증한 프록시 구성을 함께 복구한다. 이전 서버가 프록시 설정을 지원하지 않아 HTTPS 기능을 보장할 수 없다면 외부 서비스를 일시 중지하고 SSH 경유 내부 진단으로 전환한다.
4. 기존 HTTP 실행 구성으로 돌아가더라도 외부 8081·DB 포트를 다시 열지 않는다. `prod`의 Secure 쿠키를 해제해 HTTP 관리자 서비스를 공개하지 않는다.
5. DB 스키마를 바꾸지 않는 작업이므로 DB 복원은 기본 복구 절차가 아니다. 실제 데이터 손상이 확인된 경우에만 쓰기를 중지하고 복원 범위를 결정한다.

기존 Compose 프로젝트 이름과 DB·인증서 볼륨을 유지한다. 복구를 위해 운영 디렉터리에 `git reset --hard`를 실행하거나 볼륨을 삭제하지 않는다.

## 8 적용 후 유지보수

Caddy가 인증서 갱신을 자동 처리하므로 별도 Certbot 갱신 작업을 중복 설치하지 않는다. DNS·인증 포트·외부 ACME 통신과 `/data` 저장소를 유지하고, 갱신 오류와 실제 인증서 만료를 정기적으로 확인한다. 자동 갱신 성공 확인은 첫 갱신 시점의 후속 운영 점검으로 남긴다. [Caddy 자동 HTTPS](https://caddyserver.com/docs/automatic-https)

서버 변경 후에는 운영 Compose 파일 두 개를 함께 사용하는 명령을 유지한다. HTTPS 적용 후 README의 운영 예시도 이 명령과 일치해야 한다. 잘못된 기본 Compose 실행으로 8081 포트가 다시 공개되지 않게 한다.

장기 서비스로 전환하면 소유 도메인 사용을 검토한다. 변경 시 앱에 배포한 API 주소와 관리자 북마크도 함께 전환해야 하므로 주소가 정착되기 전에 결정하는 편이 좋다.

## 9 적용 결과 기록

| 항목 | 운영 담당자 기록 |
| --- | --- |
| 적용 일시와 담당자 | 적용 시 기입 |
| 도메인과 VM 식별자 | 적용 시 기입 |
| 배포 커밋 SHA와 서버 이미지 ID | 적용 시 기입 |
| Caddy 이미지와 Compose 버전 | 적용 시 기입 |
| Compose 프로젝트와 DB 볼륨 이름 | 적용 시 기입 |
| Caddy 데이터 볼륨 이름 | 적용 시 기입 |
| 백업 위치와 복원 검증 결과 | 적용 시 기입 |
| 인증서 발급·HTTPS·HTTP 전환 | 미실행 |
| 관리자·근로자 앱·SSE·포트 차단 | 미실행 |
| 첫 자동 갱신 확인 | 갱신 시점에 기록 |

외부 인수표를 모두 통과하면 HTTPS 적용을 완료한다. 비밀번호, DuckDNS 토큰, 개인키, 세션 쿠키는 이 기록에 포함하지 않는다.
