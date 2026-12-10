# ADR 0103 — LMS 강의자료 본문 읽기(`read_lms_material`)

| 항목 | 내용 |
|---|---|
| 날짜 | 2026-12-02 |
| 상태 | Accepted |
| 범위 | `read_lms_material`, `LmsMaterialReadService`, `MaterialTextExtractor`, `PdfGuard`, `LmsTextDiskCache`, `ssuai.lms.read.*`, `/api/chat` 도구 제외 |
| 연관 ADR | [ADR 0032](0032-remove-lms-video-export.md)(영상 제외), [ADR 0033](0033-lms-material-zip-export.md)(비영상 자료 내보내기), [ADR 0044](0044-lms-file-size-head-correction.md)(크기 보정), [ADR 0101](0101-single-vm-docker-compose-timer-pull.md)(단일 VM), [ADR 0060](0060-chat-read-only-hitl-boundary.md)(`/api/chat` 도구 제외) |

---

## 배경

MCP 클라이언트에 LLM을 연결한 학생이 본인 LMS 강의자료로 요약·문제 만들기·과제 이해를 하려면
자료 본문이 필요하다. 지금까지 LMS 도구는 파일 메타데이터(`get_my_lms_courses`)와 ZIP 다운로드
링크(`confirm_lms_material_export`)만 돌려줬고, LLM 클라이언트는 링크 너머의 PDF를 읽지 못한다.

운영 실측(2026-12-02, 소유자 계정, 2026-2학기 자료 44개)에서 확인한 사실:

- 자료 형식은 pdf 26 · txt 17 · zip 1이다. PDF와 TXT가 44개 중 43개다.
- 모든 자료 형식이 Commons `dispXn_media_content2013DownloadContent&content_id=` 경로로 내려받아진다
  (PR #310). 이 경로는 **쿠키·Referer 없이도** 응답한다.
- 아직 열리지 않은 주차 항목의 다운로드는 HTTP 200 `text/html`의
  `<script>alert('콘텐츠를 다운로드할 수 없습니다.');</script>`이다.

운영 JVM은 다른 기능과 함께 600 MB 힙, 1 OCPU에서 돈다. 문서 파싱은 이 자원을 넘지 않아야 한다.

---

## 결정

읽기 전용 private MCP 도구 `read_lms_material` 하나를 추가한다. 자료 하나를 내려받아 텍스트로
추출하고, 소유자별 디스크 캐시에 둔 뒤 `max_chars` 단위로 잘라 돌려준다.

### 계약

- 입력: `content_id`(필수), `course_id`·`term_id`·`cursor`·`max_chars`(선택), `mcp_session_id`(선택).
  `max_chars`는 1,000~20,000, 기본 12,000.
- 응답 `data`: `contentId, courseId, courseName, weekTitle, title, fileName, format,
  pages{unit,from,to,total}|null, text, offset, chars, totalChars, remainingChars, truncated,
  nextCursor|null, textAvailable, reason|null`.
- 거절 코드(`McpPrivateToolResponse.outcome`, 데이터 없음): `MATERIAL_NOT_AVAILABLE`,
  `UNSUPPORTED_FORMAT`, `FILE_TOO_LARGE`, `MATERIAL_UNREADABLE`, `EXTRACTION_TIMEOUT`(이상 재시도 불가),
  `TEMPORARILY_DISABLED`(운영자 차단 스위치, 재시도 불가), `BUSY`·`UPSTREAM_UNAVAILABLE`·`TEMPORARY_FAILURE`
  (재시도 가능, 마지막은 서버 쪽 임시 파일 디스크 오류). 인증은 다른 LMS 도구와 같은 `AUTH_REQUIRED`/`NO_SESSION`/
  `INVALID_SESSION`/`SESSION_MISMATCH` 봉투를 쓴다. 인자 형식 오류는 다른 도구처럼 검증 오류다.
- 스캔 PDF는 오류가 아니라 `OK` + `textAvailable=false`, `reason="NO_TEXT_LAYER"`다. PDF가 아닌 빈
  파일은 `reason="EMPTY"`다.

### 권한과 경계

- **본인 목록 확인**: `content_id`가 호출자 LMS 모듈 목록(`fetchMaterials`)에 있을 때만 내려받는다.
  Commons가 인증 없이 응답하므로, 이 확인이 없으면 서버가 임의 content id의 열린 프록시가 된다.
  `course_id`를 주면 그 과목만 확인한다. 목록 확인은 크기 보정(HEAD)을 끈 채 수행한다.
- **영상·음성 제외**: 내보내기와 같은 `MaterialFileFilter.isIncluded`로 거절하고, 다운로드 요청
  자체를 보내지 않는다(ADR 0032·0033). 도구 설명에도 읽지 않는 대상을 적는다.
- **추출 금지 PDF**: 소유자 암호가 텍스트 추출을 금지하면 우회하지 않고 `MATERIAL_UNREADABLE`.
- **본문 비노출**: 추출 본문은 로그·메트릭 라벨·감사 기록·예외 메시지에 넣지 않는다. 메트릭은
  `lms.material.read{format,result}`(형식은 고정 집합 또는 `other`, 결과는 거절 코드·`auth_required`·
  `upstream_error`·`invalid_argument`·`error`)와 `lms.material.read.bytes`뿐이다.
- **서버 측 채팅 제외**: 이 도구는 사용자 본인의 MCP 클라이언트용이다. 백엔드 `/api/chat`
  (`LlmChatService`)은 서버 쪽에서 제3자일 수 있는 LLM 공급자를 부르므로 `CHAT_EXCLUDED_TOOLS`에 넣어
  도구 목록에서 빼고 호출도 거부한다.

### 형식

- PDF: Apache PDFBox 3.0.8(Apache-2.0, 신규 의존성 하나). 페이지마다 `[페이지 n/N]` 표시를 넣는다.
  PDFBox가 힙에 올리는 것은 아래 "PDF 힙 보호"로 묶는다.
- DOCX·PPTX·HWPX: `java.util.zip.ZipFile` + StAX로 `w:t`/`a:t`/`hp:t` 텍스트를 문단 단위로 읽는다.
  PPTX는 슬라이드마다 `[슬라이드 n/N]`. DTD 처리와 외부 엔티티를 끈다.
- TXT·MD·CSV·JSON·XML·JAVA·PY·C·CPP: 엄격한 UTF-8로 전체가 해석되면 UTF-8, 아니면 MS949.
  HTML은 jsoup으로 script/style을 지운 본문.
- 그 외(HWP·DOC·PPT·XLS·XLSX·ZIP·이미지)는 `UNSUPPORTED_FORMAT`이고 내보내기를 안내한다.

### 한도와 근거

모든 한도는 `ssuai.lms.read.*` 속성(주요 값은 `SSUAI_LMS_READ_*` 환경 변수)이다.

| 한도 | 기본값 | 근거 |
|---|---|---|
| 파일 크기 | 25 MiB | 내보내기의 200 MiB는 복사용이라 파싱에는 크다. 실측 최대 표본은 382 KB, 일반 슬라이드 PDF는 수 MB. |
| PDF 페이지 | 300 | 아래 측정에서 빽빽한 300쪽(260만 자)이 1.56초. 운영 1 OCPU에서 2개 동시·코어 성능 차이를 넉넉히 6배로 잡아도 15초 안. 1,000쪽은 3.24초라 같은 가정에서 15초를 넘는다. |
| 추출 본문 | 1,000,000자 | `max_chars` 최대값으로 50회 분량. 캐시 항목 하나의 디스크 크기도 묶는다. |
| 다운로드 시간 | 무응답 20초, 전체 120초 | HTTP 타임아웃(10초)은 응답 헤더까지만 적용된다. 본문 전송을 별도 스레드에서 돌리고, 바이트가 20초 동안 오지 않거나 전체 120초가 지나면 스레드를 interrupt해 JDK HTTP 클라이언트의 본문 읽기를 풀고 `UPSTREAM_UNAVAILABLE`(재시도 가능). 느리지만 꾸준한 전송은 끊지 않는다(25 MiB를 120초에 받으려면 0.21 MiB/s). 본문 도중 멈추는 서버와 꾸준히 느린 서버로 테스트했다. |
| 추출 시간 | 15초 | 작업을 시작한 시점부터 잰다(PDF 슬롯 대기는 빼고). 쓰기마다·페이지마다·폼을 그릴 때마다·글리프 4,096개마다·가드의 구조 순회 256단계마다·스트림 측정 64 KiB마다 확인하고, 2초 여유 뒤에는 요청 스레드가 열린 파일을 닫아 추출 스레드를 멈춘다. **이 시간은 CPU 시간만 묶는다. 힙은 묶지 못한다**: 폭탄들은 3~5초에 힙을 다 쓰므로, 힙은 아래 크기 한도로 막는다. |
| 동시 추출 | 2, 사용자당 1(같은 사용자의 다음 요청은 거절하지 않고 차례를 기다린다. 차례와 슬롯 대기를 합쳐 45초 후 `BUSY`, 한 사용자에 16개 넘게 쌓이면 바로 `BUSY`, ADR 0109), PDF는 1(대기 5초 후 `BUSY`) | 1 OCPU, 동기 MCP. 슬롯은 다운로드부터 추출 끝까지 잡고, 추출 스레드가 실제로 끝날 때 반환한다. 한 사용자가 두 슬롯을 다 차지하지 못하게 사용자(LMS 자격 키)당 1개다. PDF 추출은 아래 최악값을 한 번에 하나만 힙에 두도록 JVM 전체에서 1개이며, 그 슬롯을 기다린 시간은 문서의 15초에서 빼지 않는다. |
| ZIP 계열 | 항목 2,000개, 항목당 20 MiB, 합계 60 MiB | 선언 크기가 아니라 실제 압축 해제 바이트를 센다. |
| 응답 본문 | JSON 직렬화 기준 22,000자 | 메타데이터를 더해도 응답 24,000자 이내. 서로게이트 쌍을 자르지 않는다. 짝 없는 서로게이트는 캐시에 쓸 때 `?` 한 글자로 바뀌어 오프셋이 유지된다. 서로게이트 쌍 가운데를 가리키는 커서는 검증 오류다. |
| PDF 폰트 프로그램 | 32 MiB(디코딩 후, 폰트당) | 통째로 넣은 대형 CJK 폰트(Arial Unicode 23 MB)를 읽도록 올렸다. 힙 비용은 아래 페이지 힙 추정에서 디코딩 크기의 4배로 센다(23 MB 폰트 하나의 측정 최대 115 MiB). |
| PDF 콘텐츠 스트림 | 16 MiB(디코딩 후, 스트림당) | 페이지 콘텐츠·폼·Type3 char proc·객체 스트림·xref 스트림. 실제 한도는 크기가 아니라 아래 파싱 힙 추정이다. 조밀한 벡터 그림 15 MiB 한 쪽이 0.81초에 읽혔다. |
| PDF 페이지 힙 추정 | 160 MiB | 한 페이지가 동시에 쓰는 힙의 추정치. 콘텐츠·폼은 파싱 비용(`ParseCost`), 폰트 프로그램은 4배, CMap·CIDToGIDMap은 2배로 더한다. `/Contents` 배열은 원소마다(같은 스트림 반복 포함), 폰트는 폰트 딕셔너리마다(같은 프로그램을 공유해도) 센다. PDFBox가 그만큼 따로 디코딩하기 때문이다. |
| PDF 객체 구문 힙 추정 | 64 MiB(파일 전체) | 파서가 직접 읽는 바이트(xref 표·트레일러·딕셔너리·배열·문자열)와 디코딩한 객체 스트림의 파싱 비용, xref 스트림 행(바이트당 48). PDFBox는 일부 구문을 두 번 읽어 실제보다 크게 잡힌다. |
| PDF 글리프 | 페이지당 30,000 | 텍스트 위치 객체를 페이지가 끝날 때까지 힙에 둔다(글리프당 수백 바이트, 49,000개에서 약 40 MiB). 빽빽한 A4 한 쪽은 수천 글리프다. |
| CMap | 2 MiB, bfrange 매핑 262,144개 | FontBox는 bfrange를 코드마다 맵 항목으로 펼친다. 120바이트 CMap 하나가 1,600만 항목이 될 수 있다. |

**측정(M3, 2026-12-02, Apple M1 Pro, `-Xmx600m -XX:+UseSerialGC`, 생성한 합성 문서).**
힙은 5 ms 간격 표본의 최대 사용량(미회수 garbage 포함)이다.

| 문서 | 1개 | 2개 동시 |
|---|---|---|
| 텍스트 PDF 300쪽(601 KB, 2,619,255자) | 1.56초, 힙 93 MiB | 각 1.83초, 힙 97 MiB |
| 텍스트 PDF 1,000쪽(2.0 MB, 8,732,046자) | 3.24초, 힙 99 MiB | 각 3.80초, 힙 112 MiB |
| 이미지 PDF 40쪽(24.3 MB, 무압축 노이즈 이미지) | 0.02초, 힙 26 MiB | 0.02초, 힙 33 MiB |
| PPTX 300장 + 20 MiB 미디어(21.1 MB, 489,072자) | 0.09초, 힙 27 MiB | 0.10초, 힙 34 MiB |
| 압축 폭탄 PDF(2.1 MB → 공백 2 GiB 콘텐츠 스트림) | 12.67초, 힙 22 MiB, 임시 디스크 0 | 각 13.4초, 힙 25 MiB |

- 기본 한도에서는 텍스트 PDF 300쪽이 본문 한도(100만 자)에 1.0초 만에 걸려 `FILE_TOO_LARGE`다.
- 이 표는 처음 측정이다. 공백 2 GiB 압축 폭탄은 TextPosition도 인라인 버퍼도 만들지 않아 힙을 쓰지
  않았고, 그래서 아래 힙 폭탄 경로를 놓쳤다. 지금은 2 MiB 구문 스트림 한도에 걸려 0.01초에 거절된다.
- 백스톱에서 문서를 닫으면 추출 스레드가 10 ms 안에 멈추는 것을 확인했다.

### PDF 힙 보호

**2차 리뷰 후 기준(현재).** 아래 1·2·3과 "PDFBox 정적 맵", "가드 자신의 시간" 단락이 현재 구현이고,
그 뒤의 두 측정표는 1차 수정 때의 기록이다. 한도는 위 표가 최신이다.

운영 JVM은 `-XX:+ExitOnOutOfMemoryError`라서 PDF 하나의 OOM이 이 도구가 아니라 백엔드 전체를
재시작한다. 리뷰에서 8 KB PDF(한 쪽 200만 글리프)와 714 KB PDF(인라인 이미지 하나)가 3~5초에 JVM을
종료시키는 것이 재현됐다. PDFBox가 힙을 쓰는 곳은 두 가지이고 둘 다 크기로 묶는다(`PdfGuard`).

1. **디코딩.** PDFBox 3.0.8은 필터가 걸린 스트림을 쓸 때마다 디코딩 결과 전체를 힙 버퍼에 담는다
   (`Filter.decode` → `RandomAccessReadWriteBuffer`, `createInputStream`·`createView` 모두). 그래서
   PDFBox가 디코딩할 모든 스트림의 크기를, 같은 PDFBox 필터 구현을 카운터로 스트리밍해 먼저 잰다.
   필터 체인은 단계마다 임시 파일을 거쳐 잰다.
   - 파일을 읽는 동안: xref 스트림(`parseCOSStream` 재정의, xref 스트림은 암호화되지 않는다)과 객체
     스트림(`parseObjectStreamObject` 재정의, 복호화된 뒤 디코딩 직전).
   - 첫 페이지 전에: 텍스트 추출이 디코딩하는 모든 스트림. 페이지 콘텐츠, 폼 XObject(재귀, 50단계까지,
     자기 참조는 거절), ExtGState 폰트를 포함한 폰트의 FontFile/FontFile2/FontFile3·ToUnicode·Encoding
     CMap·CIDToGIDMap, Type3 char proc(텍스트 추출은 실행하지 않지만 보수적으로 잰다). 이미지 XObject는
     건너뛴다: 텍스트 추출은 `/Subtype /Image`인 XObject를 디코딩하지 않는다(`DrawObject`).
   - 이 스트림들에는 스트리밍으로 잴 수 있는 필터만 허용한다: Flate·LZW·ASCII85·ASCIIHex·RunLength와
     그 체인. 이미지 코덱(DCT·JPX·JBIG2·CCITT), Crypt, 모르는 필터가 이 자리에 오면 믿지 않고
     `MATERIAL_UNREADABLE`이다(예: DCT로 표시된 페이지 콘텐츠는 ImageIO가 래스터 전체를 할당한다).
     predictor 행 버퍼(`Columns × Colors × BPC`)가 1 MiB를 넘어도 거절한다.
   - PDFBox의 lenient 복구 경로(`BruteForceParser`)는 객체 스트림을 스스로 디코딩해 잴 수 없다. 그래서
     먼저 strict로 읽고, 복구가 필요한 파일(startxref가 몇 바이트 어긋난 흔한 경우 등)은 원문에
     `/ObjStm`이 없을 때만 lenient로 다시 읽는다. 복구 경로는 이 문자열을 그대로 찾아 객체 스트림을
     디코딩하므로, 없으면 디코딩할 것도 없다. 객체 스트림이 있는데 복구가 필요하면 `MATERIAL_UNREADABLE`.
   - **한 번 세고 여러 번 디코딩하는 경우.** `/Contents` 배열의 원소는 같은 스트림이 반복돼도 각각 버퍼를
     만든다(8 KB 파일이 1.9 MiB 스트림을 1,000번 참조해 JVM이 종료된 2차 리뷰 사례). 그래서 원소마다 센다.
     폰트 딕셔너리마다 PDFont가 따로 만들어져 같은 FontFile을 공유해도 각자 디코딩하므로 딕셔너리마다
     센다. 같은 폼을 한 쪽에서 여러 번 그리면 매번 디코딩하지만 동시에 두 번은 아니다(중첩은 경로로
     묶이고, 순환은 거절). 페이지가 바뀌면 이전 페이지의 버퍼는 놓이고, 폰트는 PDFBox의 SoftReference
     캐시라 메모리가 부족하면 비워진다.
2. **토큰화.** PDF 구문은 몇 바이트가 수십 바이트 객체가 된다. 크기 대신 바이트에서 바로 힙을 추정한다
   (`ParseCost`): 이름·문자열·배열·딕셔너리는 모두 `/ ( [ <` 중 하나로 시작하므로 그 바이트마다 192 B
   (측정한 이름 하나의 비용), 숫자마다 48 B, 그리고 바이트 자체의 2배. 문자열 안의 구분자도 세므로 과대
   추정만 한다. 서로 다른 이름 2 MiB(실측 약 75 MiB)를 약 84 MiB로 잡는다. 이 추정으로 페이지의 콘텐츠·폼
   (페이지 힙 160 MiB)과 파일 전체의 객체 구문(64 MiB)을 묶는다. 그래서 1차 수정의 "콘텐츠 2 MiB" 같은
   거친 크기 한도 없이 조밀한 벡터 그림을 읽는다. 글리프는 페이지당 30,000개다.
3. **PDFBox 정적 맵.** PDFBox는 파싱한 모든 이름(`COSName`)과 모든 연산자 단어(`Operator`)를 정적 맵에
   영구히 넣는다. 서로 다른 단어로 가득한 문서는 요청마다 힙을 영구히 늘린다. PDF 하나를 끝낼 때마다
   둘 다 비운다(`COSName.clearResources`는 3.x에서 deprecated지만 동작, `Operator`의 맵은 리플렉션).
   둘 다 내용으로 비교되는 값 객체라 비워도 동작이 바뀌지 않고, PDF 추출은 1개씩이라 다른 파싱과 겹치지 않는다.

**가드 자신의 시간.** 가드가 마감 없이 오래 돌면 전역 슬롯·PDF 슬롯·사용자 잠금을 계속 잡아 도구 전체가
`BUSY`가 된다(2차 리뷰: 폼 30단 × 4참조 DAG 6.7 KB, 끝나지 않는 2 MiB CMap). 그래서:
- 한 쪽에서 이미 걸은 폼은 다시 걷지 않는다(4^30 경로 → 30개 폼).
- CMap은 정규식 대신 `indexOf` 선형 스캔이고, 스트림마다 한 번만 검사한다(공유 ToUnicode를 쪽마다 다시
  디코딩하지 않는다).
- 페이지 트리(실제로 순회한 쪽 수가 300을 넘으면 거절), 리소스 딕셔너리, 폰트 자손(깊이 8), 폼 경로(깊이 50),
  `/Contents` 배열, char proc의 모든 순회에서 마감을 확인한다.
- PDFBox 자체의 폼 렌더링도 DAG에서는 지수적이므로 `showForm`·`showTransparencyGroup`에서 마감을 확인한다.
  그 DAG는 15초 마감에 `EXTRACTION_TIMEOUT`으로 끝나고 스레드도 끝난다(테스트가 스레드 종료와 세 잠금
  해제를 확인한다).
- 텍스트 추출이 건드리지 않는 구조(아웃라인, 이름 트리, 구조 트리, 주석)는 순회하지 않는다.

**1차 수정 측정(2026-12-02, M1 Pro, 운영과 같은 `-Xmx600m -XX:+UseG1GC -XX:+ExitOnOutOfMemoryError`).**
폭탄은 테스트의 `HostilePdfs`로 만들었다. 수정 전은 이 PR의 첫 커밋, 수정 후는 이 커밋이다.
힙은 5 ms 표본 최대(미회수 garbage 포함)다.

| 폭탄 | 파일 | 수정 전 | 수정 후 |
|---|---|---|---|
| 글리프 200만 개, 한 쪽 | 4.9 KB | 약 4.2초에 JVM 종료(OOM) | `FILE_TOO_LARGE` 0.40초, 63 MiB |
| 글리프 1억 개, 한 쪽 | 213 KB | JVM 종료 | `FILE_TOO_LARGE` 0.21초, 24 MiB |
| 인라인 이미지 700 MiB | 714 KB | 약 3.5초에 JVM 종료 | `FILE_TOO_LARGE` 0.21초, 24 MiB |
| 폼 XObject 700 MiB | 714 KB | JVM 종료 | `FILE_TOO_LARGE` 0.21초, 24 MiB |
| 폰트 프로그램(FontFile2) 700 MiB | 714 KB | JVM 종료 | `FILE_TOO_LARGE` 0.24초, 24 MiB |
| ToUnicode bfrange 1,600만 매핑 | 864 B | 약 4.2초에 JVM 종료 | `FILE_TOO_LARGE` 0.20초, 24 MiB |
| ASCII85+Flate 체인 700 MiB | 898 KB | JVM 종료 | `FILE_TOO_LARGE` 0.26초, 24 MiB |
| LZW 700 MiB | 541 KB | JVM 종료 | `FILE_TOO_LARGE` 0.21초, 24 MiB |
| 객체 스트림 700 MiB(카탈로그 포함) | 714 KB | JVM 종료 | `FILE_TOO_LARGE` 0.20초, 24 MiB |
| xref 스트림 700 MiB | 714 KB | 약 1.5초에 JVM 종료 | `FILE_TOO_LARGE` 0.19초, 24 MiB |
| 이미지 XObject 512 MiB(Flate, 정상 자료 역할) | 523 KB | 정상 0.33초, 30 MiB | 정상 0.33초, 36 MiB(디코딩하지 않음) |

1차 수정의 한도 바로 아래 증폭(같은 플래그; 이 측정 때문에 2차에서 크기 한도를 힙 추정으로 바꿨다):

| 입력 | 결과 | 힙 |
|---|---|---|
| 서로 다른 이름 2 MiB(콘텐츠 하나, 연산자 없음) | 정상 0.45초 | 99 MiB, 2개 동시 요청 91 MiB |
| 빈 문자열 2 MiB(콘텐츠) | 정상 0.27초 | 56 MiB |
| 페이지 딕셔너리 안 빈 문자열 배열 20 MB(비압축) | `FILE_TOO_LARGE` 0.26초 | 59 MiB |
| 한 쪽 글리프 49,000개 | 정상 0.44초 | 66 MiB, 2개 동시 요청 93 MiB |
| 중간 안(모든 스트림 16 MiB)에서 이름 15 MiB | 정상이지만 | 419 MiB(그래서 구문 스트림을 2 MiB로 낮췄다) |
| 중간 안(객체 구문 한도 없음)에서 페이지 딕셔너리 배열 20 MB | 1개는 391 MiB, 2개 동시면 JVM 종료 | (그래서 객체 구문을 4 MiB로 묶었다) |

정상 문서는 그대로다(`-Xmx600m -XX:+UseSerialGC`, 본문·페이지 한도를 풀고 잰 처리량): 텍스트 PDF
300쪽 1.51초(이전 1.56초), 1,000쪽 2.92초(이전 3.24초), 이미지 PDF 40쪽 0.01초, 같은 파일을 객체
스트림·xref 스트림으로 다시 저장한 PDF 정상, PPTX 300장 0.08초. macOS에 들어 있는 PDF 24개(Apple
생성, 그중 1개는 startxref가 1바이트 어긋남)도 모두 읽혔다. 2개 동시 요청은 PDF 슬롯 때문에 차례로
처리되어 두 번째가 더 걸린다(1,000쪽 기준 3.09초, 6.13초).

**2차 수정 측정(운영 플래그 `-Xmx600m -XX:+UseG1GC -XX:+ExitOnOutOfMemoryError`, M1 Pro).** 리뷰어의 2차
프로브와 이 PR의 생성기를 그대로 돌렸다.

| 입력 | 2차 리뷰 시점 | 지금 |
|---|---|---|
| `/Contents`가 1.9 MiB 스트림을 1,000번 참조(8 KB) | JVM 종료(약 1.4초) | `FILE_TOO_LARGE` 0.27초, 24 MiB |
| 폼 DAG 30단 × 4(6.7 KB) | 스레드가 백스톱 10초 뒤에도 가드 안에서 돎 | `EXTRACTION_TIMEOUT` 15.0초(마감, 백스톱 아님), 스레드 종료 |
| 종료 없는 2 MiB CMap | 17초 넘게 정규식 | 정상 0.48초, 46 MiB |
| 조밀한 벡터 그림 3 / 8 / 15 MiB 한 쪽 | 3 MiB도 `FILE_TOO_LARGE` | 정상 0.49 / 0.66 / 0.81초 |
| Arial Unicode 23 MB 통째 임베드 300쪽 | `FILE_TOO_LARGE` | 정상 1.97초, 215 MiB |
| 같은 300쪽 PDF 2개를 마감 3초로 동시에 | 두 번째가 `EXTRACTION_TIMEOUT`(재시도 불가) | 둘 다 정상(0.87초, 1.12초) |
| 1차 폭탄 전부, ASCIIHex+Flate 700 MiB | `FILE_TOO_LARGE` | `FILE_TOO_LARGE` 0.19~1.84초, 23~54 MiB |
| 앱·시스템 번들 PDF 200개 | 가드 없는 PDFBox가 읽는 199개 모두 정상 | 199개 모두 정상, 300쪽 초과 1개만 거절 |

**PDF 한 개의 최악 힙과 예산.** 모든 한도 바로 아래를 한 쪽에 모은 문서로 쟀다. Arial Unicode 23 MB 통째
임베드, 콘텐츠 이름 32만 개, 객체 이름 7만 개, 글리프 29,000개를 담았다. 측정 결과 샘플 최대 210~218 MiB였고,
여기에는 측정 프로세스 기본 약 24 MiB와 미회수 garbage가 포함된다. 폰트를 하나 더 넣은 문서(46 MB)는
페이지 힙 추정을 넘어 거절된다. 그래서 도구 하나가 쓰는 최악은 다음과 같다.

- PDF 1개 약 190 MiB
- 동시에 도는 비PDF 추출 1개 약 35 MiB(PPTX 2개 동시 측정 34 MiB)
- 합계 약 225 MiB

운영 힙은 600 MiB다. 앱의 정상 상태 live heap은 로컬에서 test 프로필로 띄워 MCP·REST 요청 후 GC 직후 78 MiB였다.
운영에는 실제 커넥터·세션·캐시가 있으므로 **200 MiB로 가정**했다(운영 측정 전까지의 가정). 그러면
600 − 200 − 225 = 약 175 MiB(29%)가 요청 처리와 G1 여유로 남는다. 운영 live heap이 이보다 크면
`SSUAI_LMS_READ_*` 한도를 낮춘다. 아래 운영 스위치로 즉시 끌 수도 있다.

**남은 위험.**
- 힙 추정의 계수(이름 192 B, 숫자 48 B, 폰트 4배)는 PDFBox 3.0.8에서 잰 값이다. PDFBox를 올리면 다시 잰다.
- 폰트 파서 안의 알고리즘성 CPU 소모(예: TrueType cmap 그룹 반복)는 코드 읽기로만 확인했고 재현하지 않았다.
  이것은 힙이 아니라 CPU를 쓰고, 이미 힙에 올라간 버퍼를 읽으므로 파일을 닫아도 바로 멈추지 않을 수 있다.
  폰트 프로그램 32 MiB가 반복 횟수를 묶는다.
- 위조된 PDF를 프로세스 안에서 파싱하는 것 자체가 이 서비스에서 가장 위험한 일이다. 별도 프로세스 격리는
  1 GiB 컨테이너에 두 번째 JVM을 띄울 여유가 확인되지 않아 하지 않았다. 대신 아래 스위치를 둔다.

### 운영 스위치

배포 없이 환경 변수를 바꾸고 백엔드 컨테이너만 다시 만들면 된다. 이미지 빌드와 코드 변경은 필요 없다.

| 환경 변수(속성) | 기본값 | 끄면 |
|---|---|---|
| `SSUAI_LMS_READ_ENABLED` (`ssuai.lms.read.enabled`) | `true` | 도구 전체가 업스트림 호출 없이 `TEMPORARILY_DISABLED`(재시도 불가)를 돌려준다. 메시지는 "자료 내보내기로 파일을 받아 주세요". 도구 목록과 계약은 그대로다. |
| `SSUAI_LMS_READ_PDF_ENABLED` (`ssuai.lms.read.pdf-enabled`) | `true` | PDF만 다운로드 전에 `TEMPORARILY_DISABLED`. 다른 형식과 이미 캐시된 PDF 본문 페이지(파싱이 없다)는 그대로 된다. |

PDF 거절·시간 초과가 늘거나 힙 경보가 나면 먼저 `SSUAI_LMS_READ_PDF_ENABLED=false`를 쓴다. 이때
`lms.material.read{format="pdf",result=…}`와 JVM 힙을 함께 본다.

**미측정(M4)**: 한국어 강의 본문의 글자당 토큰 수. 기본 12,000자는 설계의 보수적 기본값이며 실제
자료로 `count_tokens`를 재야 한다.

### 캐시

- 추출 본문은 `${java.io.tmpdir}/ssuai-lms-text`(소유자 전용 권한)에 SHA-256(LMS 자격 키, content_id)
  이름의 텍스트·메타데이터 파일로 30분 둔다. 다음 페이지는 다시 내려받거나 파싱하지 않는다.
- 같은 이름은 같은 자격 키로만 만들어지고 찾아진다. 다른 사용자에게 같은 content id 캐시를 주지 않는다.
  캐시가 있다는 것은 30분 안에 그 소유자에 대해 목록 확인이 끝났다는 뜻이다.
- 100개·200 MiB를 넘으면 가장 오래 읽지 않은 항목부터 지우고, 5분마다 만료 항목을 지우며, 시작할 때
  이 캐시가 만든 이름의 파일만 지운다. 다운로드 임시 파일도 같은 디렉터리에 두어 실패·시간 초과·
  취소 경로마다 지우고, 비정상 종료 잔여물은 시작 시 지운다.

### 커서

불투명 base64url JSON `{v:1,o:<문자 오프셋>}`. 형식과 무관하게 같은 규칙이라 페이지를 이어 붙이면
전체 본문과 정확히 같다(테스트로 확인).

---

## 검토한 대안

| 대안 | 채택하지 않은 이유 |
|---|---|
| 파일을 base64 MCP resource로 반환 | 응답이 크고, PDF를 렌더링하지 못하는 클라이언트가 많다. 텍스트는 모든 클라이언트가 읽는다. |
| Apache Tika | 의존성 약 50 MB, 파싱 메모리 증가, 필요 없는 자동 감지 파서. |
| Apache POI(Office) | poi-ooxml+xmlbeans 약 15 MB, DOM 기반. 텍스트만 필요하면 zip+StAX로 충분하다. |
| OCR | 1 OCPU에 여유가 없다. 스캔 PDF는 `textAvailable=false`. |
| 전 자료 사전 색인·임베딩(RAG) | 서버에 강의자료 사본을 장기 보관하고 임베딩 할당량을 쓴다. |
| content id 단위 전역 캐시 | 학교 트래픽은 줄지만 서버가 강의자료를 사용자 사이에 재배포하게 된다(ADR 0033 경계 밖). |
| 페이지마다 원본을 다시 파싱(PDF 커서 `{p:페이지}`) | 페이지 요청마다 PDF를 다시 읽는다. 한 번 추출해 텍스트를 캐시하고 문자 오프셋 커서를 쓰면 경계에서 글자가 빠지거나 겹치지 않고, 이어 읽기가 디스크 읽기로 끝난다. 대신 첫 요청이 문서 전체 추출 시간을 낸다(위 한도로 묶음). |
| 커넥터에 다운로드 메서드 추가 | 기존 `resolveDownload` + `download` 경로(내보내기에서 검증)가 PR #310의 경로를 이미 쓰고, `text/html` 경고 응답을 이미 파싱 오류로 분류한다. |

---

## 검증

- `MaterialTextExtractorTests`: 형식별 테스트 시점 생성 파일(PDF·DOCX·PPTX·HWPX·TXT·MS949·HTML),
  페이지/슬라이드 표시, 스캔 PDF, 페이지·본문 한도, 사용자 암호·추출 금지 PDF, 손상·위장 파일,
  ZIP 폭탄·항목 수·합계 한도, 외부 엔티티·엔티티 확장, 시간 초과.
- `LmsMaterialReadServiceTests`: 한국어·이모지 경계를 포함한 커서 이어 붙이기 재현, 목록 밖 id·`not_open`·
  영상·음성·미지원 형식이 다운로드 전에 거절, HTML 경고·404·해석 실패, 크기 초과, 손상 파일, 시간 초과,
  `BUSY`, 소유자 간 캐시 격리, 모든 경로의 임시 파일 정리, 메트릭 태그.
- `PdfBombTests`: 위 폭탄 전부(글리프·인라인 이미지·폼·폰트·CMap·필터 체인·LZW·객체 스트림·xref
  스트림), predictor 행, 콘텐츠 자리의 이미지 코덱, 자기 참조 폼, 복구 경로(객체 스트림 유무), 큰 이미지
  XObject는 거절하지 않음. 각 거절은 5초 안, 작업 파일 0개를 확인한다. 같은 생성기로 위 운영 플래그 측정을 했다.
- `LmsMaterialReadServiceTests` 추가분: 본문 도중 멈추는 MockWebServer로 다운로드 마감·슬롯 반환·다운로드
  스레드 해제, 사용자당 1개, `text/plain`으로 온 경고 페이지, 짝 없는 서로게이트, `EMPTY`, 서로게이트 쌍
  가운데 커서, 로컬 디스크 오류의 `TEMPORARY_FAILURE`, 실패 메트릭.
- 2차 수정분:
  - `PdfBombTests`: `/Contents` 반복 참조, 폰트 프로그램 공유, 종료 없는 CMap, 폼 DAG의 마감 종료,
    벡터 그림·24 MiB 폰트 정상, PDF 슬롯 대기 뒤 정상 추출과 대기 초과 `BUSY`, `Operator` 캐시 비움.
  - `LmsMaterialReadServiceTests`: 폼 DAG 뒤 추출 스레드 종료와 세 잠금(사용자·전역 슬롯·PDF 슬롯) 해제,
    꾸준히 느린 다운로드는 끊지 않음, 두 운영 스위치.
- `LlmChatServiceTests`: `/api/chat` 도구 목록에서 빠지고, 공급자가 이름을 대도 MCP를 부르지 않는다.
- `LmsTextDiskCacheTests`, `LmsMaterialReadMcpToolTests`, `McpToolContractInventoryTests`(53개),
  `McpSelfDogfoodTests`(MCP HTTP 경유 `NO_SESSION`·세션 격리).
- 서버는 DB에 아무것도 저장하지 않는다(디스크 캐시만), 트랜잭션 수준 테스트는 필요 없다.

---

## 트레이드오프와 재검토 조건

- 다음 PDF는 읽지 않는다(`MATERIAL_UNREADABLE`/`FILE_TOO_LARGE`, 내보내기는 가능). 운영에서 이런 거절이
  실제 자료에서 보이면 해당 한도를 다시 잰다.
  - 복구가 필요하면서 객체 스트림이 있는 PDF
  - 이미지 코덱이 콘텐츠 자리에 있는 PDF
  - 32 MiB가 넘는 폰트를 넣은 PDF
  - 한 쪽에 큰 폰트 둘을 통째로 넣어 페이지 힙 추정(160 MiB)을 넘는 PDF
  - 한 쪽에 3만 글리프를 넘게 담은 PDF
- PDF 추출은 한 번에 하나라 동시에 PDF를 읽는 사용자는 최대 5초 기다리고, 그래도 못 받으면 `BUSY`(재시도
  가능)를 받는다. 기다린 시간은 문서의 추출 시간에서 빠지지 않는다.
- `.html` 자료: 다운로드 응답이 `text/html`이면 커넥터가 미공개 경고 페이지와 구별하지 못해
  `MATERIAL_NOT_AVAILABLE`이 된다(내보내기도 같은 이유로 건너뛴다). Commons가 `.html` 첨부를 어떤
  Content-Type으로 주는지는 실계정으로 확인해야 하며, 확인 전까지 커넥터 분류는 바꾸지 않는다.
- 첫 요청은 목록 확인(학기·과목·모듈 호출)과 문서 전체 추출 시간을 낸다. LMS 목록 캐시·업스트림
  제한기가 들어오면 목록 확인 비용이 줄어든다.
- 슬라이드·구역 순서는 파트 번호 순이다. 저장 시 번호를 다시 매기지 않는 도구로 만든 파일이 문제가
  되면 `presentation.xml`/`content.hpf` 순서를 읽는다.
- `lms.material.read{result="unsupported_format"}`가 HWP·PPT 수요를 보이면 해당 형식 지원을 다시 검토한다.
- 운영에서 300쪽 이하 문서가 `EXTRACTION_TIMEOUT`을 내면 페이지 한도를 낮추거나 시간 한도를 조정한다.
