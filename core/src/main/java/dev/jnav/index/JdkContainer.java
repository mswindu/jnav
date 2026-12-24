package dev.jnav.index;

import dev.jnav.util.Log;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;

/** JDK classes from the runtime image (jrt) of the JVM jnav runs on; text from src.zip if present. */
public final class JdkContainer extends Container {
    private static volatile JdkContainer instance;

    private final FileSystem jrt;
    private final Map<String, String> moduleOfClass = new HashMap<>();
    private final Map<String, String> moduleOfPackage = new HashMap<>();
    private final List<String> classes = new ArrayList<>();
    private final Path srcZip;

    public static JdkContainer get() {
        if (instance == null) {
            synchronized (JdkContainer.class) {
                if (instance == null) instance = new JdkContainer();
            }
        }
        return instance;
    }

    /** Listing the classes takes about 0.2 s: started early, it is over when an index needs them. */
    public static void loadInBackground() {
        if (instance == null) CompletableFuture.runAsync(JdkContainer::get); // a failure repeats, and is seen, where they are used
    }

    private JdkContainer() {
        jrt = FileSystems.getFileSystem(URI.create("jrt:/"));
        Path modules = jrt.getPath("/modules");
        try (Stream<Path> mods = Files.list(modules)) {
            for (Path mod : mods.toList()) {
                String module = mod.getFileName().toString();
                try (Stream<Path> files = Files.walk(mod)) {
                    files.forEach(p -> {
                        String rel = mod.relativize(p).toString();
                        if (!rel.endsWith(".class") || rel.endsWith("module-info.class") || rel.endsWith("package-info.class")) return;
                        String internal = rel.substring(0, rel.length() - 6);
                        classes.add(internal);
                        moduleOfClass.put(internal, module);
                        int slash = internal.lastIndexOf('/');
                        if (slash > 0) moduleOfPackage.putIfAbsent(internal.substring(0, slash), module);
                    });
                }
            }
        } catch (IOException e) {
            Log.warn("cannot list JDK classes", e);
        }
        Path src = Path.of(System.getProperty("java.home"), "lib", "src.zip");
        srcZip = Files.isRegularFile(src) ? src : null;
    }

    /** Module of a JDK package ({@code java.sql}), or null. */
    public String moduleOfPackage(String pkg) {
        return moduleOfPackage.get(pkg.replace('.', '/'));
    }

    public Path srcZip() {
        return srcZip;
    }

    @Override
    public String label() {
        return "JDK " + Runtime.version().feature();
    }

    @Override
    public boolean isJdk() {
        return true;
    }

    @Override
    public List<String> classNames() {
        return classes;
    }

    @Override
    public byte[] readClass(String internalName) throws IOException {
        String module = moduleOfClass.get(internalName);
        if (module == null) return null;
        return Files.readAllBytes(jrt.getPath("/modules", module, internalName + ".class"));
    }

    @Override
    public String readSource(String packagePath, String fileName) throws IOException {
        if (srcZip == null) return null;
        String module = moduleOfPackage.get(packagePath);
        byte[] b = module == null ? null : Zips.read(srcZip, module + "/" + packagePath + "/" + fileName);
        if (b == null) b = Zips.read(srcZip, packagePath + "/" + fileName); // JDK 8 layout
        return b == null ? null : new String(b, StandardCharsets.UTF_8);
    }

    @Override
    public String sourceOrigin() {
        return srcZip != null ? "src.zip" : null;
    }

    @Override
    public List<String> resourceNames() {
        return List.of();
    }

    @Override
    public byte[] readResource(String path) {
        return null;
    }

    @Override
    public String cacheId() {
        return "jdk|" + System.getProperty("java.home") + "|" + Runtime.version();
    }
}
