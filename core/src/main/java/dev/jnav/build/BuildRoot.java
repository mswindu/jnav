package dev.jnav.build;

import java.nio.file.Path;

public record BuildRoot(Path dir, Kind kind) {
    public enum Kind { GRADLE, MAVEN }

    public String label() {
        return kind == Kind.GRADLE ? "Gradle" : "Maven";
    }
}
