plugins {
    java
}

repositories {
    mavenCentral()
}

java {
    toolchain { languageVersion = JavaLanguageVersion.of(17) }
}

// An extra source set: its configurations must be covered too.
val integrationTest: SourceSet by sourceSets.creating

dependencies {
    implementation(platform(project(":platform")))
    implementation(libs.spring.web)
    implementation(libs.jackson.databind)
    "integrationTestImplementation"(libs.assertj)
    // Jars named by file: no coordinates, no sources. Each holds one class, demo.local.LocalGreeting and TreeGreeting:
    // public static String greet(String name) { return "hello " + name; }   (javac --release 17)
    implementation(files("libs/local-greeting.jar"))
    implementation(fileTree("extra"))
    // the project's own jar is no dependency, and nobody has built it
    testImplementation(files(tasks.jar))
}
