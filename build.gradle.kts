plugins {
    java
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

    // The server ships the SQLite JDBC driver at runtime; tests need their own copy.
    testImplementation("io.papermc.paper:paper-api:26.3.build.277-stable")
    testImplementation("com.github.MilkBowl:VaultAPI:1.7.1") { isTransitive = false }
    testImplementation("org.xerial:sqlite-jdbc:3.55.0.0")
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
