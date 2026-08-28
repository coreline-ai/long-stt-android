import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

// 최상위 빌드 파일 - 플러그인 버전 중앙 집중 관리
// AGP 8.10.1+: Android API 36 compile/target 및 16KB ZIP alignment 지원
// (Play 16KB page size 요구사항 — packaging 정렬)
plugins {
    id("com.android.application") version "8.10.1" apply false
    id("com.android.library") version "8.10.1" apply false
    id("org.jetbrains.kotlin.android") version "1.9.22" apply false
}

// Kotlin 1.9.22의 build-cache metadata 역직렬화 경로를 차단한다. Compose compiler와
// Kotlin 2.4.x의 동시 migration은 별도 회귀 계획에서 수행하고, 그 전까지 Kotlin compile
// 산출물은 로컬/원격 Gradle build cache에서 읽거나 쓰지 않는다.
subprojects {
    tasks.withType<KotlinCompile>().configureEach {
        outputs.doNotCacheIf("Kotlin build-cache deserialization hardening") { true }
    }
}
