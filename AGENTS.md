# ON 작업 하네스

**이슈 → 코드 작성 → 테스트 → 커밋 → 푸시와 PR** 순서를 따른다. 조사와 리뷰는 바로 진행한다. 구현 전에는 열린 이슈와 해당 브랜치를 확인한다. BDD 시나리오나 별도 기획서 작성을 요구하지 않는다.

## 1. 이슈부터 확인한다

- 현재 저장소의 기존 이슈와 PR, `git status`를 살펴본다. 맞는 이슈가 있으면 재사용한다. BE와 FE를 함께 수정하면 각각 이슈를 만들고 본문에서 연결한다.
- `.github/ISSUE_TEMPLATE` 중 맞는 양식을 선택한다. 제목은 `tag: 한 줄 설명`으로 쓴다. 현재 동작, 기대하는 결과, 변경 범위와 검증 가능한 완료 조건을 적는다. 버그에는 재현 순서를 넣는다.
- `gh label list`에 있는 라벨만 사용한다. 본문은 UTF-8 파일로 준비하고 `gh issue create --title '태그: 설명' --body-file 경로`로 등록한다. 번호와 URL을 기록한다. 이슈 등록만 요청받으면 여기서 마친다.

## 2. 이슈 브랜치에서 코드를 작성한다

```sh
git fetch origin develop
git switch --no-track -c feat/42 origin/develop
python3 tools/harness.py issue
```

예시의 42는 해당 저장소의 실제 이슈 번호로 바꾼다. 작업 브랜치는 `tag/번호`다. 태그는 `feat fix refactor test docs chore design style perf build ci revert` 중 고른다. main, develop에 직접 커밋하지 않는다. 기존 작업을 보존하고 이슈 밖의 수정은 별도로 관리한다.

## 3. 검증한다

- 변경한 동작을 먼저 재현하고 정상 경로와 해당 오류 경로를 확인한다. Java 21에서 `bash dev/local.sh test`로 Spring 테스트를 실행한다. 로컬 도구 도입 전에는 설정을 준비하고 `bash gradlew test`를 사용한다. DB·Redis·입장 권한을 바꾸면 실제 응답과 방 사이 격리까지 본다.
- 관련 파일만 `git add 경로`로 올리고 `git diff --cached`에서 범위와 비밀값·개인정보 포함 여부를 직접 검토한다. 다른 작업이 섞이면 독립된 worktree를 사용한다.
- `python3 tools/harness.py test`를 실행한다. 현재 이슈, 파일 경로, 공백과 변경 범위에 맞는 검사를 확인하고 통과한 Git 트리를 로컬 Git 디렉터리에 기록한다. 변경 뒤에는 다시 실행한다. 문서만 바꾼 경우 내용·링크를 확인하고 하네스 변경 시 `python3 -B -m unittest discover -s tools`로 규칙을 시험한다.
- 필요한 테스트가 실패하거나 빠지면 커밋과 PR을 보류한다. 실행한 명령과 결과, 미확인 범위를 기록한다. 실시간 연동은 브라우저에서 직접 확인한다.

## 4. 커밋하고 develop PR을 만든다

```sh
title='[#42]; feat: 자습실의 빈자리 표시'
python3 tools/harness.py commit "$title"
git commit -m "$title"
python3 tools/harness.py pr --base develop --title "$title" --body-file /tmp/on-pr-42.md
git push -u origin feat/42
gh pr create --base develop --head feat/42 --title "$title" --body-file /tmp/on-pr-42.md
```

- 커밋 한 개에 목적 하나를 담는다. 제목은 위 형식으로 쓰고 PR 태그는 브랜치와 맞춘다. `git log origin/develop..HEAD`와 `git diff origin/develop...HEAD`로 전체 변경을 검토한다.
- `.github/PULL_REQUEST_TEMPLATE.md`의 요약, 관련 이슈, 변경 내용, 검증 결과, 남은 사항을 채운다. `## 검증 결과` 바로 아래에 `- [x] 실행한 검사와 실제 결과`를 적는다. 확인하지 않은 항목은 체크하지 않는다. 기본 브랜치가 main이므로 develop PR에는 `Refs #42`를 쓰고 종료 여부를 따로 확인한다. main 푸시는 배포를 시작한다.
- 리뷰 반영은 같은 이슈 브랜치에서 테스트부터 반복한다. 기존 PR을 갱신하고 병합 후 실제 종료 여부를 확인한다. 종료되지 않은 이슈는 완료 조건을 확인한 뒤 권한 범위 안에서 닫는다.
- 위 명령은 예시다. 하네스는 검사만 수행한다. 이슈 게시, 커밋, 푸시, PR은 사용자가 허용한 범위에서만 직접 실행한다. 이미 승인한 범위는 반복 확인하지 않는다. 강제 푸시와 검사 우회를 금지한다. 병합·배포는 별도 요청이 필요하다. 마지막에는 이슈·커밋·PR 링크와 검증 결과를 전달한다.

실행에는 저장소 루트, Python 3.9 이상, Git, 인증된 GitHub CLI와 origin/develop이 필요하다. 하네스는 Git 훅을 설치하지 않는다. 세부 규칙과 검증 명령은 이 저장소 안에서 관리한다.
