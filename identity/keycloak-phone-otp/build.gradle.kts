// A Keycloak provider (docs/IDENTITY.md, "Customer phone sign-in"): a jar dropped into /opt/keycloak/providers.
// Keycloak supplies everything it compiles against, so nothing is bundled.
plugins {
    `java-library`
}

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(21)
    }
}

repositories {
    mavenCentral()
}

val keycloak = "26.3.5"

dependencies {
    compileOnly("org.keycloak:keycloak-server-spi:$keycloak")
    compileOnly("org.keycloak:keycloak-server-spi-private:$keycloak")
    compileOnly("org.keycloak:keycloak-services:$keycloak")
    compileOnly("org.jboss.logging:jboss-logging:3.6.1.Final")

    testImplementation(platform("org.junit:junit-bom:5.13.4"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    testRuntimeOnly("org.jboss.logging:jboss-logging:3.6.1.Final")
}

tasks.withType<JavaCompile> {
    options.release = 21
    options.compilerArgs.addAll(listOf("-Xlint:all", "-Werror"))
}

tasks.test { useJUnitPlatform() }

tasks.jar { archiveFileName = "escrow-phone-otp.jar" }
