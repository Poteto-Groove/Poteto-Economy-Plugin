plugins {
    java
    id("com.gradleup.shadow") version "9.6.1"
}

group = "jp.poteto"
version = "0.1.0"

repositories {
    mavenCentral()
    maven("https://repo.papermc.io/repository/maven-public/")
    maven("https://jitpack.io") {
        content { includeGroup("com.github.MilkBowl") } // only the Vault API comes from JitPack
    }
}

dependencies {
    compileOnly("io.papermc.paper:paper-api:26.3.build.277-stable")
    // Vault (or VaultUnlocked) is a soft dependency: the server provides it when installed.
    compileOnly("com.github.MilkBowl:VaultAPI:1.7.1") { isTransitive = false }

    // Bundled into the plugin jar under jp.poteto.economy.lib (see shadowJar below), for the
    // optional MariaDB storage. SLF4J is left out: the server already provides it.
    implementation("com.zaxxer:HikariCP:7.1.0")
    implementation("org.mariadb.jdbc:mariadb-java-client:3.5.11")

    // The server ships the SQLite JDBC driver at runtime; tests need their own copy.
    testImplementation("io.papermc.paper:paper-api:26.3.build.277-stable")
    testImplementation("com.github.MilkBowl:VaultAPI:1.7.1") { isTransitive = false }
    testImplementation("org.xerial:sqlite-jdbc:3.55.0.0")
    // Starts a real MariaDB in Docker for the MariaDB tests.
    testImplementation("org.testcontainers:testcontainers-mariadb:2.0.5")
    testRuntimeOnly("org.slf4j:slf4j-simple:2.0.17")
    testImplementation(platform("org.junit:junit-bom:6.1.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

java {
    toolchain.languageVersion.set(JavaLanguageVersion.of(25))
}

tasks.withType<JavaCompile> {
    options.encoding = "UTF-8"
    options.compilerArgs.add("-Xlint:all,-processing,-serial")
}

tasks.test {
    useJUnitPlatform()
    jvmArgs("--enable-native-access=ALL-UNNAMED") // sqlite-jdbc loads a native library
    testLogging {
        events("failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}

tasks.processResources {
    val props = mapOf("version" to project.version.toString())
    inputs.properties(props)
    filteringCharset = "UTF-8"
    filesMatching("plugin.yml") { expand(props) }
}

// The jar to install is the shaded one (poteto-economy-<version>.jar); the thin jar without the
// bundled libraries gets the "plain" suffix.
tasks.jar {
    archiveClassifier.set("plain")
}

tasks.shadowJar {
    archiveClassifier.set("")
    relocate("com.zaxxer.hikari", "jp.poteto.economy.lib.hikari")
    relocate("org.mariadb.jdbc", "jp.poteto.economy.lib.mariadb")
    mergeServiceFiles()
    dependencies {
        exclude(dependency("org.slf4j:.*"))
    }
}

tasks.assemble {
    dependsOn(tasks.shadowJar)
}
