plugins {
    java
    id("org.springframework.boot") version "4.2.0"
}

group = "com.paymentlab"
version = "0.0.1-SNAPSHOT"

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(21)
    }
}

// Resilience4j 코어 모듈 버전 (Spring Boot 스타터는 쓰지 않는다)
val resilience4jVersion = "2.4.0"

repositories {
    mavenCentral()
}

dependencies {
    // Spring Boot BOM으로 버전 관리 (Flyway, Connector/J, Testcontainers 포함)
    implementation(platform(org.springframework.boot.gradle.plugin.SpringBootPlugin.BOM_COORDINATES))
    testImplementation(platform(org.springframework.boot.gradle.plugin.SpringBootPlugin.BOM_COORDINATES))

    implementation("org.springframework.boot:spring-boot-starter-webmvc")
    implementation("org.springframework.boot:spring-boot-starter-validation")
    implementation("org.springframework.boot:spring-boot-starter-data-jpa")
    implementation("org.springframework.boot:spring-boot-starter-flyway")
    implementation("org.flywaydb:flyway-mysql")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation("io.micrometer:micrometer-registry-prometheus")
    implementation("io.github.resilience4j:resilience4j-circuitbreaker:$resilience4jVersion")
    implementation("io.github.resilience4j:resilience4j-bulkhead:$resilience4jVersion")
    runtimeOnly("com.mysql:mysql-connector-j")

    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.springframework.boot:spring-boot-starter-webmvc-test")
    testImplementation("org.springframework.boot:spring-boot-micrometer-metrics-test")
    testImplementation("org.springframework.boot:spring-boot-testcontainers")
    testImplementation("org.testcontainers:testcontainers-junit-jupiter")
    testImplementation("org.testcontainers:testcontainers-mysql")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.withType<Test> {
    useJUnitPlatform()
}

tasks.test {
    // 통합 테스트가 Mock Gateway와 주문 서비스의 이미지를 빌드할 수 있도록 bootJar를 먼저 만들고 경로를 전달한다
    dependsOn(":mock-gateway:bootJar", ":order-service:bootJar")
    systemProperty("mockpg.dir", project(":mock-gateway").projectDir.absolutePath)
    systemProperty("orderservice.dir", project(":order-service").projectDir.absolutePath)
    // 컨테이너로 띄우는 jar다. 입력으로 두지 않으면 그 모듈만 고쳤을 때 UP-TO-DATE로 건너뛴다
    inputs.files(
        project(":mock-gateway").layout.buildDirectory.file("libs/mock-gateway.jar"),
        project(":order-service").layout.buildDirectory.file("libs/order-service.jar"),
    ).withPathSensitivity(PathSensitivity.NONE)
    // 알림 규칙과 대시보드를 검사하는 테스트가 읽는다. 입력으로 두지 않으면 이 파일만 고쳤을 때 UP-TO-DATE로 건너뛴다
    inputs.dir("monitoring").withPathSensitivity(PathSensitivity.RELATIVE)
}
