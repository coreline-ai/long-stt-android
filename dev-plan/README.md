# 개발 계획 인덱스

기준일: `2026-08-28 KST`

`implement_*.md`는 각 요청 시점의 범위·판정·검증 기록이다. 오래된 문서의 미완료 체크박스는 당시 상태를 보존하므로 현재 잔여 작업으로 해석하지 않는다.

## 진행 예정 개발 계획

| 문서 | 상태 | 범위 |
|---|---|---|
| [`implement_20260819_160712.md`](implement_20260819_160712.md) | **소스 구현·자동 검증 완료 / OAuth 운영 설정·실기기 검증 대기** | 개인 Google Drive 직접 업로드, 선택적 자동 업로드, WorkManager 복구, Drive 앱 공유 폴백 |

## 최신 완료 기준

| 문서 | 완료 범위 |
|---|---|
| [`implement_20260828_100453.md`](implement_20260828_100453.md) | 실제 native source·AAB signer, Gradle/dependency 공급망, Release model/audio 경계, Drive 계정 binding, 삭제 수명주기, native 무로그 강화와 회귀 0 자동 검증 |
| [`implement_20260828_080506.md`](implement_20260828_080506.md) | 통합 `releaseQualityGate`, 프로덕션 AAB 전 검사 강제, secret 선노출 차단, 실패 산출물 정리 |
| [`implement_20260826_144432.md`](implement_20260826_144432.md) | OAuth Custom Tab task 격리, `MainActivity singleTask`, 외부 인증 고아 task·전사 탭 재진입 회귀 수정 |
| [`implement_20260816_090437.md`](implement_20260816_090437.md) | 전사 기반 AI 대화·근거 viewer 디자인 정합성, 공용 하단 내비게이션, system inset |
| [`implement_20260815_080304.md`](implement_20260815_080304.md) | API 36, 모델 무결성, OAuth state-first, production signing pipeline |
| [`implement_20260814_092607.md`](implement_20260814_092607.md) | 녹음 입력 전환 안전 분할과 UI 상태 |
| [`implement_20260814_080041.md`](implement_20260814_080041.md) | 자동 품질 게이트와 기기 검증 기준선 |
| [`implement_20260813_160122.md`](implement_20260813_160122.md) | 전사 근거 확인·대화 복귀 GUI |
| [`implement_20260813_100053.md`](implement_20260813_100053.md) | 전체 전사 기반 LLM 채팅 |

현재 전체 상태는 [`../docs/HANDOFF_20260815.md`](../docs/HANDOFF_20260815.md), 검증 완료 확인은 [`../docs/VERIFICATION_COMPLETION_20260814.md`](../docs/VERIFICATION_COMPLETION_20260814.md)를 우선한다.

## 유지 규칙

- 과거 계획은 소급해서 모두 체크 완료로 바꾸지 않는다.
- 새 구현 요청은 새 `implement_YYYYMMDD_HHMMSS.md`로 범위를 고정한다.
- 현재 수치·버전·운영 절차는 최신 handoff와 README에 반영한다.
