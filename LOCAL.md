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
