plugins {
    application
}

group = "com.boostlingo"
version = "0.1.0"

repositories {
    mavenCentral()
}

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(17))
    }
}

dependencies {
    testImplementation(platform("org.junit:junit-bom:5.10.2"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

application {
    mainClass.set("com.boostlingo.ratelimit.Main")
    applicationDefaultJvmArgs = listOf("--add-modules", "jdk.httpserver")
}

tasks.withType<JavaCompile>().configureEach {
    options.release.set(17)
    options.encoding = "UTF-8"
    options.compilerArgs.addAll(listOf("--add-modules", "jdk.httpserver", "-Xlint:all", "-Werror"))
}

tasks.test {
    useJUnitPlatform()
    jvmArgs("--add-modules", "jdk.httpserver")
    workingDir(projectDir)
    testLogging {
        events("passed", "skipped", "failed")
    }
}

tasks.named<JavaExec>("run") {
    workingDir(projectDir)
}

distributions {
    main {
        contents {
            from("config") {
                into("config")
            }
        }
    }
}
