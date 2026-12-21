// Only versions for the other modules, no code. It has no repositories, as is common: its own classpath cannot be
// resolved, and that must not make answers "incomplete".
plugins {
    `java-platform`
}

javaPlatform {
    allowDependencies()
}

dependencies {
    api(platform("com.fasterxml.jackson:jackson-bom:2.22.4"))
}
