# ADR 0108 — 좌석 대기는 다른 좌석을 계속 찾고, 운영하지 않는 열람실은 고르지 않는다

- 상태: 채택 (2026-12-03)
- 관련: 0022(예약 intent queue), 0083(결정 시점 fresh read), 0086(confirm_action 비동기)
- 범위: `LibraryReservationWorker`, `LibraryReservationSeatSelector`, `LibrarySeatConnector`,
  `LibraryWaitMcpTool`, `LibraryReservationIntentTransactions`

## 배경

2026-12-02 실계정 점검에서 두 문제를 확인했다.

1. **대기가 다른 좌석을 찾지 않고 끝났다.**
   - 대기(`wait_for_library_seat`)는 조건에 맞는 좌석이 나면 예약하라는 등록이다.
   - 고른 좌석을 다른 사람이 먼저 가져가면 worker는 대기를 `FAILED_RACE`로 끝냈다. 거절 사유가 운영
     시간 외(`warning.seat.notAvailablePeriod`)여도 마찬가지였다.
   - 그래서 같은 조건의 다른 좌석이 비어 있어도 대기가 사라졌다.
   - ADR 0083은 fresh read 뒤에도 좌석이 바뀌면 `FAILED_RACE`로 끝낸다고 정했다. 이 규칙은 쓰기 낭비를
     막으려는 것이었지만, 대기에도 그대로 적용되고 있었다.
2. **운영하지 않는 열람실을 골랐다.**
   - 예약 가능 기간이 아닌 열람실은 Pyxis 좌석 목록에서 모든 좌석이 `available`로 나온다.
   - 대기는 그 열람실의 첫 좌석을 골랐고, 예약은 항상 거절됐다.
   - 공개 열람실 목록(`/pyxis-api/1/seat-rooms`)에서 그런 열람실은 `isChargeable=false`이고
     `unableMessage: "사용할 수 없는 기간입니다."`이다. 2026-12-03 00:59 KST 기록:
     5층·6층 4개 열람실이 이 상태였다.

## 결정

1. **대기는 좌석을 잃어도 다른 좌석을 찾되, 도서관의 거절 횟수에는 상한을 둔다.**
   - POST 없이 좌석을 잃으면 대기는 기존 backoff로 `WAITING_FOR_SEAT`가 된다. 이런 경우는 다음과 같다.
     - 같은 tick의 다른 대기가 같은 좌석을 먼저 시도함
     - fresh read에서 좌석이 사라짐
     - 재선택 한도를 넘음
   - 이때 쓰기는 없다(ADR 0083 유지).
   - 예약 POST를 Pyxis가 거절하면 코드에 따라 다르게 처리한다.
     - `warning.seat.notAvailablePeriod`(운영 시간 외): 그 열람실을 이 대기에서 그날 동안 뺀다. 날짜는
       KST 기준이다.
     - `warning.seat.occupied`(먼저 가져감): 다른 좌석을 계속 찾는다.
     - 그 밖의 코드: 같은 코드가 두 번 연속이면 대기를 `FAILED_UPSTREAM`으로 끝낸다. 계정 단위 거절일 수
       있기 때문이다.
     - 코드와 관계없이 거절이 세 번이면 대기를 끝낸다.
   - 이 상한이 없으면 계속 거절되는 대기 하나가 하루(1440분)에 약 290번 POST할 수 있었다(실제 backoff로
     계산). 지금은 최대 3번이다(테스트로 고정).
   - 거절 기억은 프로세스 메모리에 둔다. 재시작하면 잊으므로 위 상한만큼 한 번 더 시도할 수 있다.
   - `confirm_action`으로 만든 즉시 예약 intent는 지금처럼 `FAILED_RACE`로 끝난다.
2. **목록이 닫혔다고 명시한 열람실만 고르지 않는다.**
   - `LibrarySeatConnector.fetchClosedRoomIds`는 공개 열람실 목록에서 `isChargeable=false`인 열람실을 돌려준다.
   - selector는 그 열람실만 건너뛴다.
   - 목록에 없는 열람실은 후보로 남는다. 코드의 지하 열람실 room 15가 그 예다. 그런 열람실이 거절하면
     1번이 처리한다.
   - selector는 목록을 1분 동안 보관한다. worker는 1초마다 돌지만 목록은 개관·폐관 때만 바뀐다.
   - 목록을 읽지 못하면 그 1분 동안은 좌석을 고르지 않는다. 쓰기도 없고 대기는 계속된다. 목록이 없으면
     닫힌 열람실이 전부 빈자리로 보이기 때문이다.
3. **끝난 즉시 예약의 다음 행동을 분명히 알린다.**
   - prepare와 confirm 사이에 좌석이 사라지면 `get_library_wait_status`는 `FAILED_RACE`와 함께 다음을
     알린다: 자리가 이미 배정됐으니 같은 좌석은 다시 시도하지 말고 다른 좌석을 골라 다시 준비하라.
   - 다른 끝난 상태에도 각각 다음 행동을 적는다. 이전에는 끝난 상태에도 "계속 조회하라"는 안내가 붙었다.

## 이미 고쳐져 있던 것 (재확인)

- `wait_for_library_seat`의 `expires_in_minutes`는 1~1440분으로 제한된다(#315).
- 운영 시간 외 거절은 "이미 선점"과 다른 사유로 남는다(#315).
- `prepare_reserve_library_seat`은 실시간 목록에 없거나 사용 중인 좌석을 준비하지 않는다(#309).

## 남은 것

- 공개 열람실 목록에는 지하 열람실이 `62 스터디존(B1)`으로 나온다. 코드의 열람실 목록은 아직
  `15 1열람실(B1F)`이다. 15가 지금도 예약을 받는지와 62의 좌석 번호 배치는 로그인한 좌석 응답으로 확인해야
  해서 이번에는 바꾸지 않았다.
- 계정 단위 거절(이용 제한 등)의 실제 Pyxis 코드는 확인하지 못했다. 1번의 상한이 어떤 코드든 막는다.
- `prepare_reserve_library_seat`은 운영하지 않는 열람실의 좌석도 준비한다. confirm에서 거절되면 3번의
  안내가 나간다.
