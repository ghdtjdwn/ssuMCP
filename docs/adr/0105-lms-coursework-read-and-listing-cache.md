# ADR 0105 — LMS 과제·공지·강의계획서 읽기와 사용자별 목록 캐시·요청 제한

| 항목 | 내용 |
|---|---|
| 날짜 | 2026-12-02 |
| 상태 | Accepted |
| 범위 | `get_lms_course_assignments`, `read_lms_assignment`, `get_lms_announcements`, `read_lms_announcement`, `read_lms_syllabus`, `LmsCourseworkService`, `LmsCanvasConnector`, `HtmlText`, `LmsListingService`·`LmsUserCache`(`ssuai.lms.cache.*`), `LmsUpstreamLimiter`(`ssuai.lms.upstream.*`), `/api/chat` 도구 제외 |
| 연관 ADR | [ADR 0103](0103-lms-material-text-read.md)(강의자료 본문 읽기), [ADR 0032](0032-remove-lms-video-export.md)(영상 제외), [ADR 0060](0060-chat-read-only-hitl-boundary.md)(`/api/chat` 도구 제외), [ADR 0101](0101-single-vm-docker-compose-timer-pull.md)(단일 VM) |

---

## 배경

ADR 0103으로 LLM 클라이언트는 본인 강의자료 본문을 읽을 수 있다. 학습 자료를 만들거나 과제를
이해하려면 그 밖에 세 가지가 더 필요하다.

- 과제가 무엇을 요구하는지: 설명, 배점, 마감·잠금 시각, 제출 방식, 첨부 파일, 본인 제출 여부
- 과목 공지 본문
- 강의계획서

기존 `get_my_assignments`는 LearningX의 미제출 목록(제목·마감)만 준다. 위 정보는 Canvas REST
(`/api/v1`)에 있다. 소유자 브라우저 세션 실측(2026-12-02)에서 확인한 응답은 다음과 같다.

- 200: `/courses/{id}/assignments?include[]=submission`, `/announcements?context_codes[]=course_{id}`,
  `/courses/{id}?include[]=syllabus_body`
- 404: `/courses/{id}/quizzes`, `/courses/{id}/pages`(기능이 꺼진 과목)
- 401: `/courses/{id}/files`

목록 도구가 늘면서 같은 학기·과목 목록을 도구 호출마다 다시 가져오는 문제도 커졌다.
예를 들어 자료 하나를 읽을 때도 학기·과목·자료 목록을 매번 다시 가져왔다.

---

## 결정

### M1 — 서버가 가진 자격 증명으로 Canvas REST가 되는가

**코드로는 확정할 수 없다.** 근거는 다음과 같다.

- 운영에서 증명된 LMS 호출은 모두 LearningX(`/learningx/api/v1/...`)다. 이 호출은 SSO 직후 받은
  `xn_api_token`을 Bearer로, 함께 받은 쿠키를 같이 보낸다.
- SSO 흐름은 `xn_api_token`이 발급됐는지만 확인한다. Canvas 세션 쿠키가 인증된 상태인지는 확인하지
  않는다.
- Canvas REST는 쿠키 세션만 받는다. 브라우저 실측은 사용자의 브라우저 쿠키로 한 것이다. 서버가 보관한
  쿠키로 한 것이 아니다.

그래서 다음 원칙으로 설계했다.

- 증명된 데이터(과목 목록과 소유권)는 증명된 LearningX에서만 가져온다.
- Canvas 호출은 `LmsCanvasConnector` 하나로 모은다. 다른 출처(예: LearningX가 같은 데이터를 주는
  경로)는 이 인터페이스의 다른 구현으로 붙인다.
- 도구 자체가 판정 장치다. Canvas가 서버 세션을 거절하면(401·403, 로그인 페이지) 같은 요청 안에서
  캐시를 거치지 않고 LearningX 과목 목록을 한 번 더 부른다.
  - LearningX도 거절하면 로그인이 만료된 것이다. 기존 경로대로 세션을 만료 처리하고
    `AUTH_REQUIRED`를 돌려준다.
  - LearningX는 받아 주면 로그인은 살아 있고 Canvas만 서버 세션을 받지 않는 것이다. 이 경우
    `LMS_API_UNAVAILABLE`(재시도 불가, `get_my_assignments` 안내)을 돌려주고 세션은 건드리지 않는다.
  - Canvas 호출은 세션 잠금(`withSession`) 밖에서 한다. 그래야 Canvas 거절이 LMS 세션 상태를
    만료·오류로 바꾸지 않는다.

**항목 단위 거절과 세션 거절을 구분한다.** Canvas는 로그인한 학생이 권한 없는 항목(게시 전, 숨김)을
요청해도 401·403을 준다. 이때 본문은 `user not authorized to perform that action`이다. 세션 자체를
모르면 본문은 `user authorization required`이거나 로그인 페이지다.

- 항목 단위 답이면 `/api/v1/users/self`로 Canvas가 이 세션을 아는지 한 번 확인한다. 상태 코드만 보고,
  내용은 쓰지도 저장하지도 않는다.
  - 알면 `NOT_FOUND`다. 여러 과목 과제 목록에서는 그 과목을 건너뛰고 `unavailableCourseIds`에 적는다.
  - 모르면 아래 세션 거절과 같은 경로다. 그래서 죽은 세션이 "숨긴 항목"으로 보고되지 않는다.

**결과(2026-12-02):** Canvas REST는 서버 세션에 401을 준다. 서버 로그인은 Canvas에 로그인하지 않는다.
로그인 때 Canvas 웹 세션을 받는 결정은 [ADR 0106](0106-lms-canvas-web-session-login.md)에 있다.

**운영 확인 방법(한 번):** 소유자 계정으로 `read_lms_syllabus(course_id=<본인 과목 id 하나>)`를 호출한다.

- `OK`(본문이 있거나 `textAvailable=false`)면 서버 쿠키로 Canvas REST가 된다.
- `LMS_API_UNAVAILABLE`이면 되지 않는다.
- 호출은 읽기 한 번이다. 잘못돼도 세션을 만료시키지 않는다.

`LMS_API_UNAVAILABLE`이 나오면 운영자는 `SSUAI_CONNECTOR_LMS_CANVAS=mock`으로 끌 수 있다.
그러면 mock 데이터가 노출되므로 실제로는 다음 중 하나를 고른다. 이 결정은 후속 변경으로 남긴다.

- 도구를 서버 등록에서 빼는 후속 변경
- SSO 흐름에 Canvas 세션 확보를 더하는 후속 변경

### 도구 표면

모든 도구는 읽기 전용 private LMS 도구다. 기존 envelope(`McpPrivateToolResponse`)과 인증 해소
(`McpAuthHelper`)를 쓴다. 필수 인자 누락은 인증 전에 `VALIDATION_ERROR`가 된다.

| 도구 | 입력 | 응답 `data` |
|---|---|---|
| `get_lms_course_assignments` | `course_id`·`term_id`·`scope`(`upcoming` 기본 \| `all`)·`cursor` 선택 | `termId, scope, assignments[], total, offset, nextCursor, unavailableCourseIds, fetchedAt` |
| `read_lms_assignment` | `course_id`·`assignment_id` 필수, `term_id`·`cursor`·`max_chars` 선택 | `CourseTextResponse` + `assignment{dueAt, unlockAt, lockAt, pointsPossible, submissionTypes, lockedForUser, lockExplanation, submission}` |
| `get_lms_announcements` | `course_ids`(최대 20)·`term_id`·`since_days`(1~120, 기본 30)·`limit`(1~20, 기본 10) 선택 | `termId, sinceDays, announcements[{announcementId, courseId, courseName, title, postedAt, preview(300자), previewTruncated, attachmentCount}], fetchedAt` |
| `read_lms_announcement` | `course_id`·`announcement_id` 필수, `term_id`·`cursor`·`max_chars` 선택 | `CourseTextResponse` + `postedAt` |
| `read_lms_syllabus` | `course_id` 필수, `term_id`·`cursor`·`max_chars` 선택 | `CourseTextResponse` |

`CourseTextResponse`는 다음 필드를 가진다.

- `kind, courseId, courseName, itemId, title, attachments[], attachmentsNote`
- `text, offset, chars, totalChars, remainingChars, truncated, nextCursor, textAvailable, fetchedAt`

본문 쪽 계약은 `read_lms_material`과 같다.

- `max_chars`는 1,000~20,000, 기본 12,000이다.
- 응답 본문은 JSON 직렬화 기준 22,000자를 넘지 않는다.
- 커서는 `{v:1,o}`다.
- `nextCursor` 순서로 이어 붙이면 전체 본문과 정확히 같다.
- 본문은 ADR 0103의 소유자별 디스크 캐시(`LmsTextDiskCache`)에 같은 방식으로 둔다.
- 본문 키에는 본문 해시가 들어가므로 내용이 바뀌면 키도 바뀐다.

이 공통 부분은 `TextPaging`으로 꺼내 `read_lms_material`과 같이 쓴다.

`scope=upcoming`은 다음 조건을 모두 만족하는 과제다.

- 아직 제출하지 않았다.
- 잠기지 않았다.
- 잠금 시각이 없거나 미래다.

목록은 마감 순(마감 없는 과제는 뒤)으로 정렬하고 30개씩 커서로 나눈다. 과목별 과제는 Canvas에서
50개씩 최대 2쪽(100개)까지 읽는다. 과제 탭을 숨긴 과목(404)은 전체 조회에서 빼고
`unavailableCourseIds`에 적는다.

### HTML → 텍스트

`HtmlText`(jsoup)는 의미 있는 구조를 텍스트로 남긴다.

- 제목은 `## `로 쓴다.
- 문단과 중첩 목록(`- `, `1. `)을 유지한다.
- 표는 `| 칸 | 칸 |` 행으로 쓴다.
- 링크는 `라벨 (주소)`로 쓴다.
- 이미지는 `[이미지: alt]`, 삽입 콘텐츠는 `[삽입 콘텐츠: 주소]`로 쓴다.

다음은 버린다.

- `script`·`style`·`form` 등
- 1×1 추적 이미지
- `javascript:` 링크
- 주소의 `verifier`·`access_token` 질의 값(Canvas 파일 링크의 접근 권한)

**본문 속 링크·이미지·삽입 콘텐츠는 서버가 가져오지 않는다.** 주소를 글자로만 남긴다.

다음도 처리한다.
- 서명된 URL: 질의 이름에 `verifier`·`token`·`signature`·`sig`·`credential`·`key`·`policy`·`auth`·
  `x-amz-`·`x-goog-`가 들어가면 질의 문자열 전체를 지운다. 대상은 S3 presigned URL, iframe의
  `token=` 같은 것이다.
- 숨김 요소: `hidden` 속성, `display:none`, `visibility:hidden`인 요소는 쓰지 않는다. 학생에게
  보이지 않는 텍스트가 LLM 지시문으로 들어가는 것을 막기 위해서다.
- 반복 순회(`NodeTraversor`)로 걷는다. 그래서 중첩 깊이에 상관없이 스택이 넘치지 않는다.
- 목록 들여쓰기는 8단계에서 멈춘다. 결과 길이가 입력에 비례하게 하기 위해서다.
- 정규식은 모두 선형 시간이다. `(?<![ \t])[ \t]+\n`을 쓴다.
- 실측: 공백 10만 개 `<pre>`는 8 ms, `<div>` 10만 단계는 0.7초, `<ul><li>` 10만 단계는 1.4초다.

### 첨부 파일

과제·공지 첨부 파일은 **목록만** 준다(`fileId, name, sizeBytes, contentType`).
`attachmentsNote`도 서버가 내려받지 않는다고 밝힌다. 이유는 다음과 같다.

- Canvas 파일 API는 브라우저 실측에서도 401이었다.
- Canvas 다운로드 주소는 `verifier`가 곧 접근 권한이다. 응답에 넣으면 권한을 흘리는 것이다.
  그래서 주소는 받아도 버린다.
- `read_lms_material`과 내보내기 도구는 LearningX/Commons의 `content_id`만 받는다. Canvas 파일 id를
  넣을 경로가 없다. 같은 파일이 주차 학습 자료에도 올라 있으면 그쪽 `content_id`로 읽을 수 있다.

### 소유권·개인정보

- 모든 요청은 먼저 과목이 **호출자 본인의 LearningX 과목 목록**(선택 학기)에 있는지 확인한다.
  없으면 Canvas를 부르지 않고 `NOT_FOUND`다. 공지 목록은 Canvas 응답을 다시 본인 과목으로 거른다.
- 공지 단건은 `is_announcement=true`인 토론 주제만 공지로 돌려준다. 일반 토론은 `NOT_FOUND`다.
- 잠김·미공개 항목은 Canvas가 학생에게 주는 그대로 다룬다.
  - 잠긴 과제는 설명 대신 `lockExplanation`을 주고 `textAvailable=false`다.
  - 학생에게 보이지 않는 항목은 Canvas가 404이므로 `NOT_FOUND`다.
- 다른 학생 정보는 요청하지 않는다.
  - 명단, 다른 학생 제출, 성적 분포, 공지 작성자는 요청하지도 응답에 담지도 않는다.
  - 커넥터는 학생에게 보이는 필드만 골라 매핑한다. 교수자 전용 필드는 매핑 목록에 없다.
- **본인 제출과 점수:** 본인 제출 상태(`state, submittedAt, late, missing, attempt`)와 함께
  `score`·`grade`를 **Canvas가 학생 본인에게 보여 주는 그대로** 준다.
  - 이유: 과제 도움에는 "냈는가, 몇 점이었나"가 필요하다. 이것은 학생이 LMS에서 이미 보는
    본인 데이터다. 점수를 공개하지 않은 과제는 Canvas가 값을 주지 않는다.
  - **제출 댓글(교수 피드백)은 주지 않는다.** 작성자 이름 같은 제3자 정보가 섞이기 때문이다.
    필요하면 별도 결정으로 다룬다.
- 영상·음성은 이 도구 범위가 아니다(ADR 0032). 삽입 영상은 주소만 남는다.
- 본문은 로그·메트릭 라벨에 남기지 않는다. `/api/chat`의 서버 측 LLM에는 5개 도구를 모두 노출하지
  않는다(`CHAT_EXCLUDED_TOOLS`, ADR 0060·0103과 같은 이유).

### 사용자별 목록 캐시 (A3)

`LmsUserCache`는 다음 성질을 가진다.

- 키는 `(LMS 자격 키, 로그인 시각, 항목)`이다.
- 같은 사용자라도 다시 로그인하면 로그인 시각이 바뀐다. 그래서 이전 로그인의 항목은 다시
  쓰이지 않는다.
- 연결 해제 뒤에는 세션 자체가 없어 조회 전에 `AUTH_REQUIRED`가 된다.
- 쿠키 병합마다 오르는 `credentialVersion`은 키로 쓰지 않는다. 쓰면 캐시가 거의 항상 빗나간다.
- 사용자 사이에 공유하지 않는다.
- 크기는 캐시마다 LRU 2,000개(`capacity`)와 추정 바이트(아래 "힙 예산")로 함께 묶는다.
- 실패는 저장하지 않는다(`SingleFlightCache`). upstream 오류가 빈 결과로 캐시되지 않는다.
- 크기 보정(HEAD)이 실패했거나 건너뛴 자료 목록은 돌려주기만 하고 "보정됨"으로 저장하지 않는다.
  그래서 다음 호출이 다시 보정을 시도한다.

**만료된 로그인에는 캐시를 쓰지 않는다.** LearningX 토큰(`xn_api_token`, JWT, 약 2시간)은 LMS 세션보다
먼저 만료된다. 세션 TTL은 호출마다 늘어나기 때문이다. 만료된 토큰을 받은 upstream은 400을 돌려준다(#318).

캐시된 과목·자료 목록은 `read_lms_material`의 소유권 확인에 쓰인다. 그래서 토큰이 만료된 뒤에도
캐시로 소유권을 통과시키면 안 된다. Commons 다운로드는 쿠키 없이도 응답하므로, 그렇게 되면 만료된
로그인으로 자료를 계속 읽을 수 있게 된다.

`LmsUserCache`는 조회할 때마다 세션의 토큰을 확인한다. 다음 경우에는 캐시를 보지 않고
`LmsSessionExpiredException`을 던진다. 결과는 `AUTH_REQUIRED`이고, 세션 잠금 안에서는 세션이 만료
처리된다.

- JWT `exp`가 지났다.
- 저장된 쿠키 jar에 LearningX API 호스트(`canvasBaseUrl`)로 보낼 토큰이 없다. 같은 이름의 쿠키가
  둘이면 jar가 그 호스트에 보낼 쿠키로 판정한다.

JWT 판정은 `LmsCookies.isExpiredJwt` 하나로 모았다. `LmsHttpSession`의 요청 전 확인(#318)과 캐시 확인이
같은 판정을 쓴다.

캐시 대상과 보관 시간(`ssuai.lms.cache.*`)은 다음과 같다.

| 데이터 | 시간 | 근거 |
|---|---|---|
| 학기 목록 | 30분 | 학기 중 거의 바뀌지 않는다 |
| 과목 목록 | 10분 | 수강 변경은 드물다. 소유권 확인에 쓰이므로 너무 길게 두지 않는다 |
| 강의자료 목록(크기 보정 포함) | 5분 | 새 주차 자료가 5분 안에 보인다. 크기 보정 HEAD 비용이 가장 크다 |
| 과제 목록·과제 본문 | 2분 | 제출 상태가 바뀌는 데이터다. 제출 직후 다시 물으면 2분 안에 반영된다 |
| 공지 목록·공지 본문 | 5분 | 새 공지가 5분 안에 보인다 |
| 강의계획서 | 30분 | 학기 중 거의 바뀌지 않는다 |

목록·본문 응답에는 `fetchedAt`이 들어간다. 클라이언트는 데이터가 얼마나 오래됐는지 알 수 있다.
여러 과목을 묶은 응답은 가장 오래된 시각을 준다.

`LmsListingService`가 학기·과목·자료 목록을 기존 도구(`get_my_lms_terms`, `get_my_lms_courses`,
`get_my_lms_materials`, 내보내기, `read_lms_material`)와 새 도구에 함께 제공한다.
`read_lms_material`의 소유권 확인은 다음 순서를 따른다.

- 신선한 자료 목록(크기 보정됨)이 있으면 그것을 쓴다.
- 없으면 크기 보정 없이 가져온다.

커넥터는 캐시하지 않는다. 캐시는 서비스 계층에만 있다.

### 힙 예산

운영 JVM은 600 MiB 힙에서 돈다. 다른 기능과 함께 쓰는 양은 다음과 같다.

- GC 뒤 live heap: 71 MiB(2026-12-02 운영 측정)
- `read_lms_material`의 PDF 최악: 약 190 MiB(ADR 0103)

이 위에 이 ADR이 더할 수 있는 최악은 약 180 MiB로 잡는다.

**캐시 48 MiB(`ssuai.lms.cache.max-bytes`).** 캐시마다 몫을 48분의 1 단위로 나눈다.

| 캐시 | 몫 |
|---|---|
| 강의자료 목록 | 16 MiB |
| 과제 목록 | 12 MiB |
| 공지 목록 | 8 MiB |
| 과목 목록 | 2 MiB |
| 학기 목록 | 1 MiB |
| 과제·공지·강의계획서 본문 메타데이터 | 각 3 MiB |

- 무게는 값의 JSON 크기 × 2 + 256바이트로 추정한다. 실측(공지 20건짜리 항목 2,000개)에서
  추정치를 넘지 않았다. 테스트(`LmsUserCacheBoundsTests`)는 실제 유지 힙이 예산 + 4 MiB 아래인지
  확인한다.
- 쓸 때마다 만료 항목을 먼저 지운다. 그다음 개수나 바이트를 넘으면 가장 오래 안 쓴 항목부터 지운다.
- 예산보다 큰 값 하나는 돌려주되 저장하지 않는다.
- 공지 목록은 본문 HTML을 저장하지 않는다. 미리보기 300자 요약만 저장한다.
- 리뷰 재현(공지 20건 × 2,167자 항목 2,000개, TTL 경과)에서 남은 힙은 171 MiB에서 3 MiB로 줄었다.

**HTML 변환 약 130 MiB.**
- 동시 변환은 2개로 묶는다. 5초 안에 차례가 오지 않으면 `BUSY`(재시도 가능)다.
- 변환 하나에 5초 마감을 둔다. 넘으면 `TOO_LARGE`다.
- Canvas 응답 상한 4 MiB를 태그로 꽉 채운 HTML에서 jsoup DOM은 58 MiB였다. 일반 공지 형태 HTML
  1.6 MB에서는 10 MiB였다. 2개 × 58 MiB에 결과 문자열을 더해 약 130 MiB다.

**합계.** 71 + 190 + 48 + 130 = 약 440 MiB다. 600 MiB에서 약 160 MiB가 남는다.

**디스크.** 과제·공지·강의계획서 본문은 `read_lms_material`과 다른 디스크 캐시
(`<cache-dir>-coursework`, 500개·64 MiB, 같은 TTL)에 둔다. 자주 바뀌는 본문이 추출한 PDF 본문을
밀어내지 않게 하기 위해서다.

### 요청 제한

`LmsUpstreamLimiter`는 LearningX·Canvas·Commons로 나가는 모든 HTTP 요청 앞에 있다(재시도와 크기
보정 HEAD 포함). 토큰 버킷 두 개를 쓴다.

- 사용자별: 연속 60개, 초당 1개(LRU 5,000명)
- 전체: 연속 120개, 초당 12개

**대화형 요청**(도구 호출)은 두 버킷에서 토큰을 하나씩 받는다.
- 토큰이 없으면 최대 3초 기다린다. 그 안에 차지 않으면 기다리지 않고 `RATE_LIMITED`
  (`retryable=true`)를 돌려준다. 대기열이 끝없이 늘지 않는다. 기존 LMS 도구도 같은 결과를 돌려준다.
- 메시지는 학교의 429와 구분된다. 이 서버의 속도 조절은 "요청이 잠깐 몰렸어요"(`server pacing`)이고,
  학교 LMS의 제한은 "학교 LMS가 요청을 잠시 제한했어요"(`LMS upstream 429`)다.
- 사용자 토큰을 받은 뒤 전체 버킷에서 거절되면 사용자 토큰을 돌려준다. 보내지 않은 요청이 그
  사람의 몫을 쓰지 않게 하기 위해서다.

**백그라운드 요청**(내보내기 ZIP 작성, `LmsUpstreamLimiter.background`)은 다르게 다룬다.
- 사용자 버킷을 쓰지 않는다. 같은 사람이 내보내기 중에 도구를 써도 서로의 몫을 빼앗지 않는다.
- 전체 버킷에서 60개(`background-reserve`)를 대화형 요청 몫으로 남겨 둔 채로만 토큰을 받는다.
  그래서 대화형 요청이 우선이다.
- 요청 하나당 최대 2분까지 기다린다. 이 서버의 속도 조절 때문에 내보내기가 실패하지 않는다.
- 학교로 가는 전체 상한(초당 12개)은 함께 지킨다.

**숫자의 근거.**
- 캐시를 켠 대표 세션은 upstream 요청 17건이다. 처음 한 번의 전 과목 자료 목록은 크기 보정 HEAD를
  포함해 약 45건이다. 그래서 학생 한 명의 저녁 세션을 약 57건으로 잡는다.
- 저녁 피크를 30명이 10분 안에 시작하는 것으로 본다. 그중 3명은 동시에 시작한다.
  - 평균 수요: 30 × 57 / 600초 ≈ 초당 3건
  - 동시에 시작한 3명의 첫 목록: 135건이 몰린다. 연속 120개와 3초 대기 중 채워지는 36개로 받는다.
- 초당 12개(분당 720건)는 평균 수요의 4배다. 학생 몇 명이 LMS 화면을 넘기는 정도의 요청량이라
  학교 서버에 무리가 없는 수준으로 본다.
- 연속 60개(사용자)는 전 과목 자료 목록 한 번을 한꺼번에 처리하는 양이다. 초당 1개면 한 사람이 계속
  몰아 불러도 분당 60건을 넘기지 않는다.

**측정**(시간 축소 시뮬레이션, `LmsUpstreamLimiterTests`):
- 위 저녁 시나리오: 거절 0건
- 44개 파일 내보내기(요청 88개)와 같은 사용자의 3초마다 도구 호출(요청 3개): 양쪽 모두 거절 0건
- 리뷰의 포화 프로브(모든 사용자가 쉬지 않고 요청하는 상황)의 거절률:

  | 동시 사용자 | 이전 설정 | 새 설정 |
  |---|---|---|
  | 10명 | 6% | 0.5% |
  | 20명 | 25% | 12% |
  | 30명 | 40% | 20% |

  이 상황에서 거절하는 것이 상한의 목적이다.

### upstream 오류 기록

LMS 응답이 2xx가 아니면 `LmsHttpSession`이 한 줄을 남긴다.

```
lms upstream non-success: status=<코드> endpoint=<host><경로>
```

- 경로의 숫자 구간은 `{id}`로 바꾼다.
- 질의 문자열과 본문은 남기지 않는다.
- 2026-12-02 토큰 만료 장애 때는 이 기록이 없었다. 그래서 400은 한 도구의 오류 문구에서만 보였다.

### 토큰 자동 갱신(조사만, 구현하지 않음)

2시간 상한을 사용자 개입 없이 넘을 수 있는지 코드로 확인했다. 결론은 확정할 수 없다는 것이다.

- `LmsSsoService` 3단계(`/learningx/login/from_cc?result=`)는 쓸 수 없다. `result` 값은 1단계
  `gw-cb.php` 리다이렉트에서 나오고, 1단계는 SmartID의 일회용 `sToken`이 있어야 한다.
- 4단계(`/learningx/dashboard?user_login=<학번>`)는 Canvas 세션 쿠키만으로 부른다. 코드 주석은
  이를 "예전 흐름의 진단용 대체 경로"라고 적고 있다. 이 요청이 새 `xn_api_token`을 발급하는지는
  운영 근거가 없다. Canvas 세션 쿠키가 2시간보다 오래 사는지도 확인되지 않았다.

확인 방법(소유자 브라우저, 한 번):

1. Canvas에 로그인한 상태에서 2시간 넘게 기다린다. 또는 개발자 도구에서 `xn_api_token` 쿠키를 지운다.
2. `https://canvas.ssu.ac.kr/learningx/dashboard?user_login=<학번>`을 연다.
3. 응답에 새 `xn_api_token` Set-Cookie가 있고, 그 JWT `exp`가 미래인지 본다.

새 토큰이 오면 만료 직전에 4단계를 다시 부르는 갱신을 후속으로 검토한다. 오지 않으면 2시간
상한은 학교 SSO의 제약이다. 그때는 `AUTH_REQUIRED`로 다시 로그인을 안내하는 현재 동작이 최선이다.

### 상태 코드

새 도구가 돌려줄 수 있는 `status`는 다음이 전부다.

- 인증·세션: `OK`, `AUTH_REQUIRED`, `NO_SESSION`, `INVALID_SESSION`, `SESSION_MISMATCH`
- upstream: `UPSTREAM_UNAVAILABLE`, `UPSTREAM_PROTOCOL_CHANGED`, `RATE_LIMITED`
- 이 ADR: `NOT_FOUND`, `LMS_API_UNAVAILABLE`, `TOO_LARGE`, `BUSY`, `TEMPORARY_FAILURE`
- 인자 오류는 기존 경로대로 `VALIDATION_ERROR`다.

| 코드 | 뜻 | 재시도 |
|---|---|---|
| `NOT_FOUND` | 본인 과목이 아니거나, 항목이 없거나, 학생에게 보이지 않음 | 아니오 |
| `LMS_API_UNAVAILABLE` | 로그인은 살아 있으나 Canvas REST가 서버 세션을 받지 않음 | 아니오 |
| `TOO_LARGE` | Canvas 응답이 4 MiB를 넘거나 본문 변환이 5초를 넘음 | 아니오 |
| `BUSY` | 본문 변환 슬롯 2개가 모두 사용 중(5초 대기 후) | 예 |
| `TEMPORARY_FAILURE` | 본문 임시 저장 실패 | 예 |
| `RATE_LIMITED` | 이 서버의 속도 조절(`server pacing`) 또는 학교 LMS의 429(`LMS upstream 429`) | 예 |

---

## 검토한 대안

- **Canvas 응답을 그대로 전달:** 교수자 전용·제3자 필드와 `verifier` 주소가 섞인다. 필요한 필드만
  매핑하는 쪽을 택했다.
- **본문 속 링크 따라가기, 첨부 파일 내려받기:** 서버가 임의 주소의 프록시가 된다. Canvas 파일
  권한도 증명되지 않았다. 목록과 주소 문자열만 준다.
- **공유 캐시(사용자 무관):** 과목 데이터라도 공개 범위가 사람마다 다르다(잠김·조건부 공개).
  사용자별로만 둔다.
- **`credentialVersion`을 캐시 키로:** 쿠키 병합마다 바뀌어 캐시가 거의 항상 빗나간다. 로그인
  시각을 쓴다.
- **제한 초과 시 대기열:** 응답 시간이 끝없이 늘고 스레드가 묶인다. 최대 3초 대기 뒤 재시도 안내로
  끝낸다.

---

## 검증

- 단위 테스트는 학교 시스템을 부르지 않는다. 모든 fixture를 테스트가 직접 만든다.
  - `RealLmsCanvasConnectorTests`(MockWebServer) 검증 항목:
    - `while(1);` 접두어
    - Link 헤더 2쪽 상한
    - 쿠키만 보내기
    - 401·로그인 페이지 거절
    - 4 MiB 상한
    - 일반 토론 제외
    - 첨부 주소·제출 댓글·작성자 제외
  - `LmsCourseworkServiceTests` 검증 항목:
    - 소유권
    - 거절 판별(`LMS_API_UNAVAILABLE` 대 `AUTH_REQUIRED`)
    - 본문 커서 재조립
    - 잠긴 과제
    - 숨긴 과제 탭
    - 사용자 간 캐시 분리
  - `LmsListingServiceTests` 검증 항목:
    - 보관 시간
    - 다른 사용자와 재로그인 분리
    - 오류 미저장
    - 조회용 재사용
  - `LmsUpstreamLimiterTests`, `HtmlTextTests`, `LmsCourseworkMcpToolsTests`
- **upstream 요청 수(`LmsUpstreamTrafficTests`)**: 과목 5개 학생의 대표 세션을 mock connector로
  돌린다. 세션 구성은 다음과 같다.
  - 학기 조회
  - 전 과목 자료 목록
  - 다가오는 과제
  - 과제 2개 읽기(하나는 2쪽)
  - 공지 목록·1건
  - 강의계획서
  - 한 과목 자료·과제 재조회
  - 첫 과제 다시 읽기

  캐시를 끈 기존 동작은 upstream 요청 **42건**, 기본 보관 시간은 **17건**이다(−60%). 크기 보정
  HEAD는 세지 않았다. 자료 목록 재조회가 캐시되므로 실제 감소 폭은 더 크다.

---

## 트레이드오프와 재검토 조건

- 과제 제출 상태는 최대 2분 늦게 보일 수 있다. 응답의 `fetchedAt`으로 드러난다.
- 캐시는 단일 VM 메모리에 있다(ADR 0101). 재시작하면 비워지고, 인스턴스를 늘리면 사용자별
  캐시가 인스턴스마다 따로 생긴다.
- 운영 확인에서 `LMS_API_UNAVAILABLE`이 나오면 다음 중 하나를 다시 결정한다.
  - Canvas 세션 확보
  - LearningX 대체 경로
  - 도구 제거
- 학생 본인 피드백(제출 댓글) 요구가 생기면 작성자 표시를 포함해 별도 결정으로 다룬다.
