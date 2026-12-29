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
- 같은 쿠키로 `GET /room?page=1&size=6`을 호출하면 로컬 공개방 **열린 자습실** 한 곳만 보인다. 정원은 시험용 12명이다. `dev/member.sql`과 `application-local.yml`의 방 UUID를 일치시킨다. 서버가 다시 시작할 때 기존 방과 참여 인원을 유지한다.
- SockJS `/ws` 연결 후 게스트는 회원 Authorization 헤더를 보내지 않는다. `/user/queue/join` 구독 후 `/app/room/{roomId}/join`에 `{}`를 보낸다. `OK` 또는 `ALREADY`를 받으면 해당 방의 msg, leave, notification, expiration을 구독한다. 게스트는 ping과 leave를 보낼 수 있다. 같은 게스트가 새 탭에서 입장하면 이전 연결은 닫힌다.
- 기본 유효기간은 발급 후 7일이다. 만료를 시험하려면 `APP_GUEST_LIFETIME=20s bash dev/local.sh run`으로 실행하고 새 브라우저 프로필을 사용한다. 기존 쿠키의 유효기간은 바뀌지 않는다. 만료되면 소켓이 닫히고 목록 조회가 401이 된다. 다시 세션을 발급한 뒤 입장한다.
- 회원은 기존 Bearer 토큰을 사용하며 `POST /room`으로 생성한 방 ID를 `data.roomId`에서 읽는다. 같은 이름의 활성 방을 다시 생성하면 409다. 게스트 쿠키와 회원 토큰을 같이 보내면 회원 토큰을 우선 검사한다.
- `bash dev/local.sh test`는 로컬 PostgreSQL·Redis에 연결하고 임시 포트에서 HTTP·SockJS를 시험한다. 별도의 브라우저 통합 점검은 테스트가 끝난 뒤 진행한다.
