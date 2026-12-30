# ON-BE 작업 하네스

**이슈 → 코드 작성 → 테스트 → 독립 코드 리뷰와 재검증 → PM 최종 통합 검증 → 커밋 → 푸시와 PR** 순서를 따른다. 조사와 리뷰는 바로 진행한다. 구현 전에는 열린 이슈와 해당 브랜치를 확인한다. BDD 시나리오나 별도 기획서 작성을 요구하지 않는다.

## 지침 파일 형식과 역할 분담 (D-061)

- **Antigravity Gemini 지침 기준**: Antigravity(App·CLI `agy`·IDE·Extensions)는 작업 디렉터리에서 Git 저장소 루트(`.git`)까지 올라가며 루트 `AGENTS.md`(및 `GEMINI.md`, `.agents/AGENTS.md`, `.agents/GEMINI.md`, YAML frontmatter를 둔 `.agents/rules/*.md`)를 자동으로 누적 로드한다. 탐색은 저장소 루트에서 멈추므로 Orca 워크트리에서 실행되는 세션은 상위 프로젝트 폴더의 `AGENTS.md`를 자동 로드하지 않고 이 저장소의 `AGENTS.md`를 직접 읽는다.
- **단일 기준 유지**: `AGENTS.md`와 `GEMINI.md`를 함께 두면 Antigravity가 경로 단위로 둘 다 누적 주입하므로, 이 저장소는 frontmatter 없이 항상 활성화(`always_on`)되고 Antigravity Gemini와 Codex가 공통으로 읽는 **`AGENTS.md`를 단일 기준 지침**으로 유지한다(단일 파일 24,000바이트 상한 이내 유지). 기존 [.gemini/config.yaml](.gemini/config.yaml)과 [.gemini/styleguide.me](.gemini/styleguide.me)는 GitHub Gemini Code Assist PR 리뷰 봇 설정이며 Antigravity 에이전트 규칙이 아니다.
- **역할 분담**:
  - **GPT(PM)**: 기획·설계·이슈 관리·작업 분배·최종 통합 검증·프로젝트 기록을 맡는다. 애플리케이션 코드를 작성하거나 직접 코드 리뷰하지 않는다.
  - **Gemini(BE 구현 담당)**: 이슈별 독립 Orca 워크트리와 `tag/이슈번호` 브랜치에서 구현·검증·요약 보고를 맡고, 리뷰와 PM 최종 검증 통과 뒤 허용된 범위에서 커밋·푸시·PR을 수행한다.
  - **Gemini(독립 리뷰어)**: 구현자와 별도 세션으로 파일 수정 없이 전체 변경과 실패 경로를 검토하고 판정한다.
- 사용자 지시가 기존 PM 직접 리뷰나 고정 모델 배정 규정보다 우선한다.

## 1. 이슈부터 확인한다

- 현재 저장소의 기존 이슈와 PR, `git status`를 살펴본다. 맞는 이슈가 있으면 재사용한다. BE와 FE를 함께 수정하면 각각 이슈를 만들고 본문에서 상호 연결한다.
- [.github/ISSUE_TEMPLATE](.github/ISSUE_TEMPLATE) 중 맞는 양식을 선택한다. 제목은 `tag: 한 줄 설명`으로 쓴다. 현재 동작, 기대하는 결과, 변경 범위와 검증 가능한 완료 조건을 적는다. 버그에는 재현 순서를 넣는다.
- `gh label list`에 있는 라벨만 사용한다. 본문은 UTF-8 파일로 준비하고 `gh issue create --title '태그: 설명' --body-file 경로`로 등록한다. 번호와 URL을 기록한다. 이슈 등록만 요청받으면 여기서 마친다.

## 2. 이슈별 Orca 워크트리와 브랜치에서 코드를 작성한다

```sh
git fetch origin develop
git switch --no-track -c feat/42 origin/develop
python3 tools/harness.py issue
```

- 이슈마다 분리된 Orca 워크트리를 사용하고, 예시의 `42`는 이 저장소의 실제 이슈 번호로 바꾼다.
- 작업 브랜치는 `tag/번호`다. 태그는 `feat fix refactor test docs chore design style perf build ci revert` 중 고른다. `main`, `develop`에 직접 커밋하지 않는다.
- 기존 작업을 보존하고 이슈 범위 밖의 수정은 섞지 않는다. 다른 작업이 필요하면 독립된 워크트리를 사용한다.

## 3. 검증하고 하네스 `test`를 통과한다

- 변경한 동작을 먼저 재현하고 **정상 경로와 실패·오류 경로, 회귀**를 함께 확인한다.
- Java 21에서 `bash dev/local.sh test`로 Spring 테스트를 실행한다(로컬 도구 도입 전에는 설정을 준비하고 `bash gradlew test`를 사용한다). 로컬 실행과 DB·Redis 환경은 [LOCAL.md](LOCAL.md)를 따른다.
- **BE 검증 기준**: 보안·인증·입장 권한, 방 사이 격리, 동시 입장·중복 처리·경합 조건, PostgreSQL 트랜잭션과 Redis 상태 일관성, 만료·단절·장애 복구와 부하·회귀 동작을 실제 응답과 테스트로 확인한다.
- 관련 파일만 `git add 경로`로 스테이징하고 `git diff --cached`에서 변경 범위와 비밀값·자격 증명·개인정보·로컬 경로 포함 여부를 직접 검토한다.
- `python3 tools/harness.py test`를 실행한다. 현재 이슈, 파일 경로, 공백과 변경 범위에 맞는 검사를 확인하고 통과한 Git 트리를 워크트리별 로컬 Git 디렉터리(`on-verified.json`)에 기록한다. 이어 `git write-tree`로 전체 검증 트리 해시를 확인한다.
- 문서만 바꾼 경우 지침 충돌과 링크를 확인하고, 하네스(`tools/`)를 변경한 경우 `python3 -B -m unittest discover -s tools`로 규칙을 시험한다. 코드나 문서를 수정하면 `python3 tools/harness.py test`와 `git write-tree`를 다시 실행한다.
- 필요한 테스트가 실패하거나 누락되면 리뷰 요청·커밋·PR을 보류한다. 실행한 명령과 결과, 미확인 범위를 기록한다.

## 4. 독립 리뷰를 거쳐 PM 최종 검증을 받는다

- **구현 인계와 수정 중단**: `python3 tools/harness.py test`와 `git write-tree`를 마치면 추가 수정을 중단하고 독립 리뷰와 PM 최종 검증을 기다린다. 이 단계에서 커밋·푸시·PR을 실행하지 않는다. 전체 코드나 정상 로그 대신 아래 항목을 요약 보고한다.
  - 이슈·완료 조건, 기준 커밋, 검증 트리(`git write-tree`), 변경 파일, 실행한 시험·하네스 결과, 실제 모델·추론 수준·사용량(확인 불가 시 `미측정`), 재작업 횟수, 미확인 범위.
- **별도 Gemini 독립 리뷰**: 구현자와 다른 Gemini 세션이 파일을 수정하지 않고 `git status --short`, `git diff --cached`, `git diff "$(git merge-base origin/develop HEAD)" "$(git write-tree)"`로 기존 커밋과 이번 스테이징 변경을 대조한다. 이슈 요구사항, 회귀 가능성, 오류·경계 조건, 권한·방 격리, 동시 입장·중복 처리, 트랜잭션과 Redis 일관성, 만료·장애 복구·부하와 빠진 테스트를 검토한다.
  - 보고 항목: 검증 트리, 판정(`수정 필요` 또는 `통과`), 지적별 파일·행·재현 조건·영향·필요 테스트(차단 사유와 선택 개선점 구분), 확인 범위와 남은 위험, 실제 모델·사용량(미측정 표시).
  - 정확성·권한·데이터 손실·필수 테스트 누락 등 차단 사유가 있으면 구현 담당이 같은 이슈 브랜치에서 수정하고 3단계(`harness.py test`, `git write-tree`)와 별도 세션 재리뷰를 반복한다.
- **PM 최종 통합 검증**: GPT PM은 요약 보고와 검증 트리를 대조하고, FE·BE 연동 변경 시 두 검증본으로 HTTP·STOMP 계약, 오류 응답, 승인·구독 순서와 재접속을 직접 시험한다. 내용이 바뀌면 영향받은 검사와 독립 리뷰를 반복한다.

## 5. 커밋하고 `develop` PR을 만든다

독립 리뷰 통과와 PM 최종 검증이 끝난 뒤, 사용자가 허용한 범위 안에서 진행한다.

```sh
title='[#42]; feat: 자습실의 빈자리 표시'
python3 tools/harness.py commit "$title"
git commit -m "$title"
python3 tools/harness.py pr --base develop --title "$title" --body-file /tmp/on-pr-42.md
git push -u origin feat/42
gh pr create --base develop --head feat/42 --title "$title" --body-file /tmp/on-pr-42.md
```

- 커밋 한 개에 목적 하나를 담는다. 제목은 `[#번호]; tag: 설명` 형식으로 쓰고 PR 태그는 브랜치와 맞춘다. `git log origin/develop..HEAD`와 `git diff origin/develop...HEAD`로 전체 변경을 검토하고, 커밋 전 스테이징 트리와 커밋·PR 트리가 리뷰 통과 트리와 일치하는지 확인한다.
- [.github/PULL_REQUEST_TEMPLATE.md](.github/PULL_REQUEST_TEMPLATE.md)의 요약, 관련 이슈, 변경 내용, 검증 결과, 남은 사항을 채운다. `## 검증 결과` 바로 아래에 `- [x] 실행한 검사와 실제 결과`를 적고, 검증 트리, 독립 리뷰에서 확인·수정한 내용, PM 최종 검증 결과와 미확인 범위를 기록한다. 확인하지 않은 항목은 체크하지 않는다.
- 기본 브랜치가 `main`이므로 `develop` PR에는 `Refs #번호`를 쓰고 병합 후 실제 이슈 종료 여부를 따로 확인한다. `main` 푸시는 [.github/workflows/deploy.yml](.github/workflows/deploy.yml) 배포를 시작하므로 금지한다.
- PR 리뷰 반영도 같은 이슈 브랜치에서 테스트·독립 재리뷰·하네스 검증부터 반복하고 기존 PR을 갱신한다.
- 위 명령은 예시다. [tools/harness.py](tools/harness.py)는 검사만 수행한다. 이슈 게시, 커밋, 푸시, PR은 사용자가 허용한 범위에서만 직접 실행하며 이미 승인한 범위는 반복 확인하지 않는다. 강제 푸시와 검사 우회를 금지한다. 병합·배포는 별도 요청이 필요하다. 마지막에는 이슈·커밋·PR 링크, 검증 트리와 검증 결과를 요약 전달한다.

실행에는 저장소 루트, Python 3.9 이상, Git, 인증된 GitHub CLI와 `origin/develop`이 필요하다. 하네스는 Git 훅을 설치하지 않는다. 세부 규칙과 검증 명령은 이 저장소 안에서 관리한다.
