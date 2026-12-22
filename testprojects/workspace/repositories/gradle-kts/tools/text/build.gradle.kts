// The folder "tools" has no build file. The path :tools:text once gave the same file name as :tools_text, and the
// dependencies of one of them were lost.
plugins {
    java
}

repositories {
    mavenCentral()
}

tasks.compileJava { options.release = 11 }

dependencies {
    implementation("javax.inject:javax.inject:1")
    // the app has a newer one: 2.9 has no JsonNode.requiredAt
    implementation("com.fasterxml.jackson.core:jackson-databind:2.9.10")
}
