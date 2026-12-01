import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.openapitools.generator.gradle.plugin.tasks.GenerateTask

plugins {
    id("org.springframework.boot") version "4.1.2"
    id("io.spring.dependency-management") version "1.1.7"
    id("org.jlleitschuh.gradle.ktlint") version "14.2.0"
    kotlin("jvm") version "2.4.21"
    kotlin("plugin.spring") version "2.4.21"
    id("org.openapi.generator") version "7.27.0"
}

group = "et.escrow"
version = "0.1.0-SNAPSHOT"

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(21)
    }
}

repositories {
    mavenCentral()
}

extra["springModulithVersion"] = "2.1.1"

dependencyManagement {
    imports {
        mavenBom("org.springframework.modulith:spring-modulith-bom:${property("springModulithVersion")}")
    }
}

dependencies {
    implementation("org.springframework.boot:spring-boot-starter-webmvc")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation("org.springframework.boot:spring-boot-starter-jdbc")
    implementation("org.springframework.boot:spring-boot-starter-flyway")
    implementation("org.springframework.boot:spring-boot-starter-security")
    implementation("org.springframework.boot:spring-boot-starter-oauth2-resource-server")
    implementation("org.springdoc:springdoc-openapi-starter-webmvc-ui:3.2.1")
    implementation("org.springframework.modulith:spring-modulith-starter-core")
    implementation("org.flywaydb:flyway-database-postgresql")
    implementation("org.jetbrains.kotlin:kotlin-reflect")
    implementation("tools.jackson.module:jackson-module-kotlin")
    implementation("io.github.resilience4j:resilience4j-circuitbreaker:2.4.0")
    implementation("io.github.resilience4j:resilience4j-ratelimiter:2.4.0")
    implementation("org.bouncycastle:bcpkix-jdk18on:1.87")
    runtimeOnly("org.postgresql:postgresql")

    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.springframework.boot:spring-boot-testcontainers")
    testImplementation("org.springframework.modulith:spring-modulith-starter-test")
    testImplementation("org.springframework.security:spring-security-test")
    testImplementation("org.testcontainers:testcontainers-junit-jupiter")
    testImplementation("org.testcontainers:testcontainers-postgresql")
    testImplementation("org.jetbrains.kotlin:kotlin-test-junit5")
    testImplementation("net.jqwik:jqwik:1.10.2")
    testImplementation("net.jqwik:jqwik-kotlin:1.10.2")
    testImplementation("org.wiremock:wiremock-standalone:3.13.2")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

kotlin {
    compilerOptions {
        jvmTarget = JvmTarget.JVM_21
        freeCompilerArgs.addAll("-Xjsr305=strict")
        allWarningsAsErrors = true
    }
}

tasks.withType<Test> {
    useJUnitPlatform()
    testLogging {
        events("failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}

evaluationDependsOn(":keycloak-phone-otp")

tasks.test {
    useJUnitPlatform { excludeTags("drill") }
    // KeycloakLoginTest runs the realm with the phone sign-in provider.
    val phoneOtp = project(":keycloak-phone-otp").tasks.named<Jar>("jar").flatMap { it.archiveFile }
    dependsOn(":keycloak-phone-otp:jar")
    inputs.file(phoneOtp)
    doFirst { systemProperty("keycloak.phone-otp-jar", phoneOtp.get().asFile.absolutePath) }
}

// Recovery drills (roadmap 5.2, drills/README.md): they run the real boot jar as a separate process and kill it.
val drill by tasks.registering(Test::class) {
    description = "Runs the recovery drills against the boot jar."
    group = "verification"
    testClassesDirs =
        sourceSets.test
            .get()
            .output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnitPlatform { includeTags("drill") }
    val jar = tasks.bootJar.flatMap { it.archiveFile }
    dependsOn(tasks.bootJar)
    inputs.file(jar)
    systemProperty("drill.verify-sql", rootDir.resolve("../drills/verify.sql").absolutePath)
    systemProperty("drill.postgres-config", rootDir.resolve("../infra/staging/postgres").absolutePath)
    doFirst { systemProperty("drill.jar", jar.get().asFile.absolutePath) }
    shouldRunAfter(tasks.test)
    outputs.upToDateWhen { false }
}

// The *127# menu script devices run payouts with lives with the app; the backend signs and serves the same file.
tasks.processResources {
    from("../apps/ussd-manager/menu-scripts/telebirr.json") { into("menu-scripts") }
    // The specs Swagger UI shows where API docs are switched on (local and staging): the hand-written contracts.
    from("../api/openapi") {
        include("*-api.yaml")
        into("openapi")
    }
}

// Contract first (IMPLEMENTATION_PLAN §4.4): the specs in api/openapi are the source of truth. Each becomes Spring
// interfaces and DTOs that the controllers implement, so a controller that drifts from its spec does not compile.
val apiSpecs = mapOf("core" to "core-api.yaml", "admin" to "admin-api.yaml", "device" to "device-api.yaml")
val generatedApi = layout.buildDirectory.dir("generated/openapi")
val generateApis =
    apiSpecs.map { (name, file) ->
        tasks.register<GenerateTask>("generate${name.replaceFirstChar(Char::uppercase)}Api") {
            generatorName = "kotlin-spring"
            inputSpec = layout.projectDirectory.file("../api/openapi/$file")
            outputDir = generatedApi.map { it.dir(name) }
            packageName = "et.escrow.api.contract.$name"
            apiPackage = "et.escrow.api.contract.$name"
            modelPackage = "et.escrow.api.contract.$name.model"
            typeMappings = mapOf("DateTime" to "java.time.Instant")
            importMappings = mapOf("java.time.Instant" to "java.time.Instant")
            globalProperties =
                mapOf("apis" to "", "models" to "", "supportingFiles" to "false", "modelDocs" to "false", "apiDocs" to "false")
            configOptions =
                mapOf(
                    "interfaceOnly" to "true",
                    "skipDefaultInterface" to "true",
                    "useSpringBoot3" to "true",
                    "useBeanValidation" to "false",
                    "documentationProvider" to "none",
                    "annotationLibrary" to "none",
                    "useTags" to "true",
                    "requestMappingMode" to "api_interface",
                    "enumPropertyNaming" to "UPPERCASE",
                    "serializationLibrary" to "jackson",
                    "exceptionHandler" to "false",
                    "gradleBuildFile" to "false",
                    "sourceFolder" to "src/main/kotlin",
                )
        }
    }

kotlin.sourceSets["main"].kotlin.srcDirs(apiSpecs.keys.map { generatedApi.get().dir("$it/src/main/kotlin") })

tasks.compileKotlin { dependsOn(generateApis) }
tasks.matching { it.name.startsWith("runKtlint") || it.name.startsWith("ktlint") }.configureEach { mustRunAfter(generateApis) }

// The Kotlin plugin aligns every org.jetbrains.kotlin module to its own version, and ktlint 1.5 cannot parse with the
// 2.4 compiler ("Extensions storage is not registered"). Keep ktlint on the last compiler it ran with here.
configurations.matching { it.name.startsWith("ktlint") }.configureEach {
    resolutionStrategy.eachDependency {
        if (requested.group == "org.jetbrains.kotlin") useVersion("2.3.21")
    }
}

ktlint {
    filter { exclude { it.file.path.contains("/generated/") } }
}
