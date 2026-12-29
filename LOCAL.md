# ON 서버 로컬 실행

JDK 21, Docker Compose v2, Node.js 22 이상, OpenSSL이 필요하다. 검증 환경은 Java 21.0.11, Node 26.3.0이다. 저장소 루트에서 아래 순서로 진행한다.

```sh
bash dev/local.sh up
bash dev/local.sh test
bash dev/local.sh oauth
```

마지막 명령은 로컬 로그인용 모의 서버다. 이 터미널을 유지하고 새 터미널에서 서버를 시작한다.

```sh
bash dev/local.sh run
```

- API는 `http://localhost:8080`, SockJS는 `http://localhost:8080/ws`다. 미인증 `GET /room`의 정상 응답은 401이다.
- ON-FE를 `http://localhost:3000`에서 열고 **깃허브 로그인**을 선택한다. local 프로필에서는 127.0.0.1의 모의 공급자(18080)와 가상 회원 ‘로컬감자’ 한 명을 사용한다. 실제 GitHub·카카오 로그인이나 여러 사용자의 동시 접속은 이 방법으로 검증할 수 없다.
- 시작하기 → Join Room에서 초기 목록을 확인한다. Create Room으로 방을 만든 뒤 목록과 입장 인원을 확인한다.
- PostgreSQL(15432)과 Redis(16379)는 Docker의 별도 볼륨에 저장된다. Spring이 로컬 스키마를 갱신하고 `dev/member.sql`로 가상 회원을 한 번 등록한다.
- `up`이 생성한 `local.env`는 로컬 비밀값과 DB 암호를 담는다. 커밋하거나 공유하지 않는다. 볼륨을 재사용할 때 이 파일도 유지한다. 외부 DB·운영 자격 증명·포트 공개·터널과 함께 사용하지 않는다.
- 종료할 때 서버와 모의 공급자 터미널에서 각각 Ctrl+C를 누르고 `bash dev/local.sh down`을 실행한다. 데이터 볼륨은 유지된다.

기존 운영 설정과 독립적인 개발 환경이다. 운영 설정의 프런트 주소는 `app.frontend-uri`를 생략하면 기존 기본값을 사용한다.

## 게스트 입장 점검

- FE와 API 호스트를 모두 `localhost`로 맞춘다. 웹에서 `POST /guest/session`을 빈 본문, `X-ON-Guest: 1`, `credentials: "include"`로 호출한다. 닉네임, 아바타와 게스트 ID를 응답에서 읽는다. 세션 쿠키는 브라우저가 관리한다.
- 같은 쿠키로 `GET /room?page=1&size=6`을 호출한다. `dev/member.sql`과 `application-local.yml`에 지정한 상시 공개 자습실 세 곳은 각 40명 정원이다. 기존 참여 방을 우선하고, 빈자리가 있는 사용 중인 방은 인원 내림차순으로, 이어 빈 방과 만석인 방을 보여 준다. 자동 입장에서 `FULL`이면 목록을 다시 읽고 다른 여유 방에 한 번 더 시도한다. 직접 선택과 복구에서는 다른 방으로 바꾸지 않는다.
- 회원용 임시 방은 기존 Phaser 좌표계를 유지한다. 공개 목록과 입장 권한은 학교와 분리한다. PostgreSQL에 등록된 자습실은 Redis 방 정보가 사라지면 목록 조회 또는 재입장 시 복구한다. 유실된 좌표나 인원은 추정하지 않는다.
- 게스트는 SockJS `/ws` 연결에 회원 Authorization 헤더를 보내지 않는다. `/user/queue/join`을 먼저 구독하고 `/app/room/{roomId}/join`에 `{}`를 보낸다. `OK` 또는 `ALREADY`와 방·사용자 ID를 확인한다.
- 승인 뒤 `/topic/room/{roomId}/` 아래의 `pos`, `msg`, `leave`와 개인 `/user/queue/pos-snapshot`, `/user/queue/move-ack`를 구독한다. `/app/room/{roomId}/sync`로 받은 `positions`에서 자신의 마지막 좌표와 순번을 읽는다. 게스트의 첫 위치는 3120×992 맵의 (2200, 536)이며 아래를 본다. 회원은 첫 좌표가 없을 때 기존 맵의 시작 위치를 쓴다.
- `/app/room/{roomId}/move`에 `x, y, direction, seq, isMoving, jumping`을 보낸다. 방향은 `up/down/left/right`, 순번은 마지막 승인 `seq + 1`부터다. 걷기는 초당 10회, 점프·착지 전환은 별도로 초당 5회를 기준으로 짧은 전송 지연을 허용한다. 점프 시작·착지와 정지는 즉시 전달한다. 승인 실패는 `ok=false`와 `code`로 구분한다. `STALE`의 `appliedSeq`는 저장된 순번이다.
- 위치 변경은 `updates`로 전달한다. 같은 방에서 사용자별로 최신 `version`을 기억해 늦게 도착한 좌표와 퇴장을 무시한다. 같은 신원으로 재입장하면 이전 소켓을 닫는다. 연결 중에는 주기적으로 `ping`을 보내고, 직접 퇴장할 때는 `leave`를 보낸다. 일시 단절 시 최대 60초까지 인원과 위치를 유지한다. 인증이 먼저 만료되면 즉시 복귀 권한을 잃는다.
- 기본 유효기간은 발급 후 7일이다. 만료를 시험하려면 `APP_GUEST_LIFETIME=20s bash dev/local.sh run`으로 실행하고 새 브라우저 프로필을 사용한다. 기존 쿠키의 유효기간은 바뀌지 않는다. 만료되면 소켓이 닫히고 목록 조회가 401이 된다. 다시 세션을 발급한 뒤 입장한다.
- 회원은 기존 Bearer 토큰을 사용하며 `POST /room`으로 생성한 방 ID를 `data.roomId`에서 읽는다. 같은 이름의 활성 방을 다시 생성하면 409다. 게스트 쿠키와 회원 토큰을 같이 보내면 회원 토큰을 우선 검사한다.
- `bash dev/local.sh test`는 로컬 PostgreSQL·Redis에 연결하고 임시 포트에서 HTTP·SockJS를 시험한다. 별도의 브라우저 통합 점검은 테스트가 끝난 뒤 진행한다.

## 다중 방 확인

`LocalSchoolCapacityTest`는 로컬 자습실의 기존 인원을 보존하면서 빈자리 100개를 사용한다. 브라우저 점검과 시간을 나눠 실행한다. Java 21, 단일 Spring 서버의 임시 포트, Docker PostgreSQL 16·Redis 7.2 환경에서 실제 SockJS 연결 100개를 유지했다. 초기 인원 0명에서 40·40·20명으로 나뉘었고, 마지막 한 자리는 동시 요청 중 한 명만 승인됐다. 각 연결이 약 100ms 간격으로 10회씩 보낸 이동 1,000건의 승인과 같은 방 전체의 최종 정지 위치 수신을 확인했다. 모두 퇴장한 뒤 0명으로 돌아왔다. 이 시험의 범위는 단일 호스트에서의 짧은 동시 접속이다. 장시간 부하와 브라우저 렌더링 성능은 별도로 확인한다.
