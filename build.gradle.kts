import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

val kotlinVersion = "2.5.0"
val javaVersion = (project.findProperty("javaVersion") as String?)?.toInt() ?: 21

plugins {
  id("org.springframework.boot") version "3.5.3"
  id("org.jetbrains.kotlin.jvm") version "2.5.0"
  id("org.jetbrains.kotlin.plugin.spring") version "2.5.0"
  id("org.jetbrains.kotlin.plugin.jpa") version "2.5.0"
  id("io.spring.dependency-management") version "1.1.7"
  // Apply the ktfmt plugin
  id("com.ncorti.ktfmt.gradle") version "0.28.0"
  id("jacoco")
}

group = "com.lis"

version = "1.0.0-SNAPSHOT"

java {
  sourceCompatibility = JavaVersion.toVersion(javaVersion)
  toolchain { languageVersion.set(JavaLanguageVersion.of(javaVersion)) }
}

// Let Spring Boot manage the Jupiter API, engine and platform launcher through one BOM.
extra["junit-jupiter.version"] = "6.1.3"

repositories { mavenCentral() }

dependencies {
  implementation(platform("com.google.cloud:libraries-bom:26.95.0"))
  implementation("org.springframework.boot:spring-boot-starter-web")
  implementation("org.springframework.boot:spring-boot-starter-actuator")
  implementation("com.google.cloud:google-cloud-firestore")
  implementation("org.jetbrains.kotlin:kotlin-stdlib:$kotlinVersion")
  implementation("org.jetbrains.kotlin:kotlin-reflect:$kotlinVersion")
  implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
  implementation("com.fasterxml.jackson.module:jackson-module-kotlin")
  implementation("org.jsoup:jsoup:1.24.1")
  implementation("com.google.guava:guava:33.8.0-jre")
  implementation("org.apache.httpcomponents.client5:httpclient5")
  implementation("org.springframework.retry:spring-retry")

  testImplementation("org.springframework.boot:spring-boot-starter-test")
  testImplementation("org.jetbrains.kotlin:kotlin-test")
  testImplementation("io.mockk:mockk:1.14.13")
  testImplementation("org.htmlunit:htmlunit")
  testImplementation("org.testcontainers:junit-jupiter:1.21.4")
  testImplementation("com.github.tomakehurst:wiremock-standalone:3.0.1")
  testImplementation("javax.servlet:javax.servlet-api:4.0.1")
  testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.withType<KotlinCompile> {
  compilerOptions {
    freeCompilerArgs.add("-Xjsr305=strict")
    jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.fromTarget(javaVersion.toString()))
  }
}

tasks.withType<Test> {
  useJUnitPlatform()
  systemProperty("app.state-store.mode", "memory")
  systemProperty("spotify.top-playlists.refresh-enabled", "false")
  systemProperty("BASE_URL", "http://localhost")
  systemProperty("SPOTIFY_CLIENT_ID", "id")
  systemProperty("SPOTIFY_CLIENT_SECRET", "secret")
  systemProperty("LASTFM_API_KEY", "key")
  systemProperty("LASTFM_API_SECRET", "secret")
}

tasks.bootJar { archiveFileName.set("spotify-web-api-demo.jar") }

tasks.jar { enabled = false }

// Configure ktfmt to use Google Style
ktfmt { googleStyle() }

// The formatter uses Kotlin compiler internals. Keep its parser on the ABI ktfmt 0.65 uses.
configurations.named("ktfmt") {
  resolutionStrategy.eachDependency {
    if (requested.group == "org.jetbrains.kotlin") useVersion("2.4.10")
  }
}

tasks.jacocoTestReport {
  dependsOn(tasks.test)
  reports {
    xml.required.set(true)
    html.required.set(true)
  }
}

tasks.jacocoTestCoverageVerification {
  dependsOn(tasks.jacocoTestReport)
  violationRules {
    rule {
      limit {
        counter = "LINE"
        minimum = "0.90".toBigDecimal()
      }
    }
  }
}

tasks.check { dependsOn(tasks.jacocoTestCoverageVerification) }
