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
    implementation(libs.spring.web)
    implementation(libs.jackson.databind)
    "integrationTestImplementation"(libs.assertj)
}
