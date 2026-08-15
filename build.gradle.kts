plugins {
    kotlin("jvm") version "2.1.20" apply false
}

// 각 박스(서브프로젝트)의 공통 설정.
// 박스마다 build.gradle.kts 를 따로 쓰지 않고 여기서 한 번에 정의한다.
subprojects {
    apply(plugin = "org.jetbrains.kotlin.jvm")

    repositories {
        mavenCentral()
    }

    dependencies {
        add("implementation", "org.postgresql:postgresql:42.7.4")
        add("implementation", "com.zaxxer:HikariCP:6.2.1")

        add("testImplementation", kotlin("test"))
        add("testImplementation", "org.junit.jupiter:junit-jupiter:5.11.4")
        add("testImplementation", "org.testcontainers:postgresql:1.21.4")
        add("testImplementation", "org.testcontainers:junit-jupiter:1.21.4")
        add("testRuntimeOnly", "org.junit.platform:junit-platform-launcher")
        // Testcontainers 가 Docker 를 못 찾을 때 이유를 보려면 로거가 있어야 한다.
        add("testRuntimeOnly", "org.slf4j:slf4j-simple:2.0.16")
    }

    extensions.configure<org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension> {
        jvmToolchain(21)
    }

    tasks.withType<Test>().configureEach {
        useJUnitPlatform()
        // 재현율 카운트를 눈으로 봐야 하므로 표준 출력을 그대로 흘린다.
        testLogging {
            showStandardStreams = true
            events("passed", "failed", "skipped")
        }
    }
}
