package dev.jnav.source;

import dev.jnav.index.ClassRef;
import dev.jnav.index.Container;
import dev.jnav.util.Dirs;
import dev.jnav.util.Hashing;
import dev.jnav.util.Log;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.ClassNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Text of a class: from sources.jar / src.zip if present, otherwise decompiled (cached on disk).
 * Sources of classes compiled from other JVM languages are not shown (only Java is supported).
 */
public final class SourceProvider {
    private static final int MEMORY_CACHE = 64;
    private static final Map<String, SourceText> CACHE = new LinkedHashMap<>(MEMORY_CACHE, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, SourceText> e) {
            return size() > MEMORY_CACHE;
        }
    };

    private SourceProvider() {}

    /** Text of the top-level class containing {@code ref}, or null if neither source nor decompilation is available. */
    public static SourceText get(ClassRef ref) {
        ClassRef top = ref.topLevel();
        Container c = top.container();
        String key = c.cacheId() + "|" + top.binaryName();
        synchronized (CACHE) {
            SourceText cached = CACHE.get(key);
            if (cached != null) return cached;
        }
        SourceText st = load(top);
        if (st != null) {
            synchronized (CACHE) {
                CACHE.put(key, st);
            }
        }
        return st;
    }

    private static SourceText load(ClassRef top) {
        Container c = top.container();
        String internal = top.internalName();
        String pkgPath = top.packageName().replace('.', '/');
        String fileName = top.simpleBinary() + ".java";
        try {
            byte[] b = c.readClass(internal);
            if (b == null) return null;
            ClassNode n = new ClassNode();
            new ClassReader(b).accept(n, ClassReader.SKIP_CODE | ClassReader.SKIP_FRAMES);
            if (n.sourceFile != null) fileName = n.sourceFile;
        } catch (IOException | RuntimeException e) {
            Log.warn("cannot read class " + top.binaryName(), e);
            return null;
        }
        String path = pkgPath.isEmpty() ? fileName : pkgPath + "/" + fileName;
        if (fileName.endsWith(".java")) {
            try {
                String text = c.readSource(pkgPath, fileName);
                if (text != null) return new SourceText(text, SourceText.Origin.SOURCE, c.sourceOrigin(), path);
            } catch (IOException e) {
                Log.warn("cannot read source " + path + " of " + c.label(), e);
            }
        }
        return decompiled(top);
    }

    private static SourceText decompiled(ClassRef top) {
        Container c = top.container();
        String javaPath = top.internalName() + ".java";
        Path cacheFile = Dirs.cacheDir().resolve("decompiled")
                .resolve(Hashing.of(c.cacheId(), Decompiler.NAME))
                // the hash keeps a.Foo and a.FOO apart on case-insensitive file systems (obfuscated jars)
                .resolve(top.internalName().replace('/', '.') + "-" + Hashing.of(top.internalName()).substring(0, 8) + ".java");
        try {
            if (Files.isRegularFile(cacheFile)) {
                return new SourceText(Files.readString(cacheFile, StandardCharsets.UTF_8), SourceText.Origin.DECOMPILED, Decompiler.NAME, javaPath);
            }
        } catch (IOException ignored) {
            // decompile again
        }
        String text = Decompiler.decompile(c, top.internalName());
        if (text == null) return null;
        try {
            Files.createDirectories(cacheFile.getParent());
            Path tmp = cacheFile.resolveSibling(cacheFile.getFileName() + "." + ProcessHandle.current().pid() + ".tmp");
            Files.writeString(tmp, text, StandardCharsets.UTF_8);
            Files.move(tmp, cacheFile, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            Log.warn("cannot cache decompiled " + top.binaryName(), e);
        }
        return new SourceText(text, SourceText.Origin.DECOMPILED, Decompiler.NAME, javaPath);
    }
}
