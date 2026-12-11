rootProject.name = "monimo-backend"

// Maven Central 의 Google 미러를 맨 앞에 둔다 (#304).
// CI 러너는 IP 를 여럿이 같이 써서 Maven Central 이 「요청이 너무 많다」(429)며 자주 막았다.
// 미러는 Central 과 같은 파일을 준다(sha256 대조). 미러에 없는 것(플러그인 포털 전용 플러그인)은 다음 저장소에서 받는다
val mavenCentralMirror = "https://maven-central.storage-download.googleapis.com/maven2/"

pluginManagement {
    repositories {
        maven("https://maven-central.storage-download.googleapis.com/maven2/") // 위 mavenCentralMirror 와 같다 (이 블록은 위 변수를 못 본다)
        gradlePluginPortal()
        mavenCentral()
    }
}

plugins {
    // 팀원 컴퓨터에 JDK 17이 없으면 Gradle이 자동으로 내려받는다.
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        maven(mavenCentralMirror)
        mavenCentral()
    }
}

include(
    "common",
    "collector",
    "ingester",
    "api-server",
    "detector",
    "notifier",
)
