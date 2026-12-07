package dev.jnav.index;

import java.util.List;

/** A class in a specific container. {@code binaryName} uses dots for packages and '$' for nesting. */
public record ClassRef(String binaryName, Container container) {
    public String internalName() {
        return binaryName.replace('.', '/');
    }

    public String packageName() {
        int i = binaryName.lastIndexOf('.');
        return i < 0 ? "" : binaryName.substring(0, i);
    }

    /** {@code Outer$Inner} part, without the package. */
    public String simpleBinary() {
        return binaryName.substring(binaryName.lastIndexOf('.') + 1);
    }

    public String simpleName() {
        String s = simpleBinary();
        return s.substring(s.lastIndexOf('$') + 1);
    }

    public String topLevelBinary() {
        String s = simpleBinary();
        int d = s.indexOf('$');
        String top = d <= 0 ? s : s.substring(0, d);
        String pkg = packageName();
        return pkg.isEmpty() ? top : pkg + "." + top;
    }

    public ClassRef topLevel() {
        return new ClassRef(topLevelBinary(), container);
    }

    public List<String> nestedPath() {
        return List.of(simpleBinary().split("\\$"));
    }

    /** Name as written in Java source: {@code a.b.Outer.Inner}. */
    public String javaName() {
        return binaryName.replace('$', '.');
    }
}
