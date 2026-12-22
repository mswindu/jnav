// An included build has dependencies of its own, which the list of the build around it does not have. No wrapper here, as in
// most included builds: jnav takes the one above.
plugins {
    java
}

repositories {
    mavenCentral()
}

dependencies {
    implementation("commons-cli:commons-cli:1.8.0")
}
