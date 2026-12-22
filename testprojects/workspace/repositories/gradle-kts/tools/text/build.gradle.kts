// The folder "tools" has no build file. The path :tools:text once gave the same file name as :tools_text, and the
// dependencies of one of them were lost.
plugins {
    java
}

repositories {
    mavenCentral()
}

dependencies {
    implementation("javax.inject:javax.inject:1")
}
