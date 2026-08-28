# 프로덕션 서명 파이프라인

기준일: `2026-08-28 KST`<br>
상태: **통합 quality gate 강제·fail-closed·일회성 외부 JKS 종단간 검증 완료**

> [!IMPORTANT]
> 이 저장소는 production keystore·비밀번호를 생성하거나 저장·출력·커밋하지 않는다. Coreline upload key는 승인된 secret 저장소에서 백업·접근 통제한다. 분실·교체 시 Play Console의 upload key 복구 절차가 필요하다.

## 파이프라인 동작

`./gradlew :app:productionReleaseBundle`은 production 전용 fail-closed lifecycle이다.

1. 정확히 알려진 이전 production AAB와 provenance만 정리한다.
2. 모든 외부 signing input, keystore와 승인된 certificate SHA-256을 확인한다.
3. `:app:releaseQualityGate`로 앱·OAuth 테스트, Debug/Release lint·build, 실제 whisper.cpp HEAD/tree/remote/version/clean 상태, asset provenance, Release surface, 16KB alignment를 검증한다.
4. `release` build type을 `productionRelease` signing config에 연결해 `app/build/outputs/bundle/release/app-release.aab`를 생성한다.
5. JDK `jarsigner`와 `JarFile` 검증으로 AAB 모든 content 엔트리의 서명을 읽고 실제 leaf certificate SHA-256을 승인값과 비교한다.
6. `app/build/outputs/security/release-provenance.json`에 artifact SHA-256, version, source revision, whisper commit/tree/version, signer certificate SHA-256, 생성 시각과 서명 검증 결과를 기록한다.

provenance에는 key·alias·password가 포함되지 않는다. signing 값이 하나라도 없거나 keystore 파일을 읽을 수 없으면 `:app:verifyProductionSigning`이 bundle 작업 전에 일반 안내만 출력하고 실패한다. quality/signing 검증이 실패하면 새 AAB·provenance는 생성되지 않으며, `--continue`와 `-x`도 이 차단을 우회하지 못한다. signing 값이 주입된 `bundleRelease` 직접 호출도 금지하고 `productionReleaseBundle`만 허용한다.

일반 `:app:bundleRelease`는 개발·자동 검증용 unsigned AAB를 계속 만들 수 있다. 이 파일은 배포본이 아니다.

서명 secret 없이 소스 품질만 확인할 때는 다음 단일 진입점을 사용한다.

```bash
./gradlew :app:releaseQualityGate
```

## 로컬 릴리스 절차

아래 환경 변수 또는 동등한 Gradle property를 사용한다.

| 환경 변수 | Gradle property |
|---|---|
| `LONG_STT_RELEASE_STORE_FILE` | `longSttReleaseStoreFile` |
| `LONG_STT_RELEASE_STORE_PASSWORD` | `longSttReleaseStorePassword` |
| `LONG_STT_RELEASE_KEY_ALIAS` | `longSttReleaseKeyAlias` |
| `LONG_STT_RELEASE_KEY_PASSWORD` | `longSttReleaseKeyPassword` |
| `LONG_STT_RELEASE_CERT_SHA256` | `longSttReleaseCertificateSha256` |

값을 Git 추적 `gradle.properties`에 기록하지 않는다.

```bash
export LONG_STT_RELEASE_STORE_FILE="/secure/path/coreline-upload.jks"
export LONG_STT_RELEASE_STORE_PASSWORD="<keystore-password>"
export LONG_STT_RELEASE_KEY_ALIAS="<key-alias>"
export LONG_STT_RELEASE_KEY_PASSWORD="<key-password>"
export LONG_STT_RELEASE_CERT_SHA256="<64자리-upload-certificate-sha256>"

./gradlew :app:productionReleaseBundle
```

업로드 전 AAB와 JSON provenance를 함께 보관하고 독립 확인한다.

```bash
"$JAVA_HOME/bin/jarsigner" -verify -certs \
  app/build/outputs/bundle/release/app-release.aab

shasum -a 256 app/build/outputs/bundle/release/app-release.aab
cat app/build/outputs/security/release-provenance.json
```

## GitHub Actions

[`.github/workflows/production-release.yml`](../.github/workflows/production-release.yml)은 `workflow_dispatch` 전용이며 보호된 GitHub `production` Environment를 사용한다.

| Secret | 용도 |
|---|---|
| `LONG_STT_RELEASE_STORE_BASE64` | upload keystore Base64; ephemeral runner temp에만 복호화 |
| `LONG_STT_RELEASE_STORE_PASSWORD` | keystore password |
| `LONG_STT_RELEASE_KEY_ALIAS` | upload key alias |
| `LONG_STT_RELEASE_KEY_PASSWORD` | upload key password |
| `LONG_STT_RELEASE_CERT_SHA256` | 승인된 upload certificate DER SHA-256, 64자리 소문자 hex 권장 |

production Environment에는 reviewer 보호와 최소 release operator만 설정한다. Pull Request에는 secret을 제공하지 않는다.

workflow는 고정 whisper.cpp source를 준비한 뒤 signing secret을 파일이나 step 환경에 넣기 전에 `releaseQualityGate`를 먼저 실행한다. gate가 통과한 경우에만 ephemeral keystore를 만들고, 비밀번호·alias·certificate fingerprint는 production build step에만 주입한다. 모든 third-party Action은 full commit SHA로 고정했다. `productionReleaseBundle` 내부에도 같은 gate가 강제되어 두 번째 실행은 변경된 입력만 다시 검증한다.

signed AAB와 non-secret provenance는 14일 보존 artifact로 올리며 Google Play에 자동 게시하지 않는다. Release operator가 artifact identity, Play Console track, release notes, 개인정보 안내, Data safety, staged rollout을 별도로 확인한다.

## 검증 기록

- 통합 gate: 캐시 없이 207 tasks, 앱 283건·OAuth 47건, Debug/Release lint·build, native/asset provenance, Release surface, 16KB alignment 통과
- source/dependency 실패 주입: 미추적 whisper source와 변조 dependency SHA-256이 각각 gate에서 차단됨 확인
- secret/우회 실패 주입: signing secret 미주입과 `-x`가 AAB·provenance 없이 실패함 확인
- 저장소 밖 일회성 합성 JKS: 다른 expected fingerprint는 provenance 단계에서 실패, 정확한 fingerprint는 모든 AAB content signer 검증과 native/signer provenance 생성 성공
- 검증 뒤: test keystore와 합성 signed AAB/provenance 삭제
- workflow 정적 검증: YAML 문법, full-SHA Action, task 이름, quality gate 전 signing secret materialize·step 주입 없음 확인
- Git 위생: `*.jks`, `*.keystore`, `*.p12`, `*.pfx`, `/signing/`, `/release-signing.properties` ignore 적용

이 검증은 파이프라인 코드의 동작을 확인한 것이다. 실제 Coreline upload key를 사용한 Play track 업로드는 릴리스 운영 시 수행한다.

## 키 관리 규칙

- 원본 upload keystore는 Coreline 소유의 제한된 secret 시스템에 백업한다.
- production Environment 접근자는 최소화하고 reviewer 승인을 적용한다.
- key rotation·복구는 배포 플랫폼의 공식 계정 절차로만 수행한다.
- keystore, password, secret screenshot, signed artifact, production provenance를 소스 커밋에 포함하지 않는다.
