// Gateway dependencies are added phase by phase (auth, rate limiting, proxy, metrics).
dependencies {
    // Rule model, validation and matching (shared with the policy service).
    implementation(project(":rules-core"))

    // Strict IP-literal parsing (never does DNS lookups) for X-Forwarded-For handling.
    implementation("com.google.guava:guava:33.8.0-jre")

    // JWT parsing and RS256 signature verification.
    implementation("com.nimbusds:nimbus-jose-jwt:10.10")

    // Bounded, expiring in-memory state (version managed by the Spring Boot BOM).
    implementation("com.github.ben-manes.caffeine:caffeine")

    // Redis client for STRICT mode (version managed by the Spring Boot BOM).
    implementation("io.lettuce:lettuce-core")

    // Circuit breaker around Redis calls (only this module of Resilience4j; not managed by the Spring Boot BOM).
    implementation("io.github.resilience4j:resilience4j-circuitbreaker:2.3.0")

    // Metrics, served for Prometheus on a separate management port (versions managed by the Spring Boot BOM).
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation("io.micrometer:micrometer-registry-prometheus")

    // Real Redis in tests, started in Docker.
    testImplementation("org.testcontainers:junit-jupiter")
}

// DevTokenToolTest reads these from outside the module; without this, changing only one would not rerun the tests.
tasks.test {
    inputs.files(rootProject.file("tools/DevToken.java"), rootProject.file("infra/gateway/application.yml"),
            rootProject.file("compose.yaml"))
        .withPathSensitivity(PathSensitivity.RELATIVE)
}
