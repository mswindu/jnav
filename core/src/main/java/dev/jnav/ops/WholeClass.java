package dev.jnav.ops;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.ImportDeclaration;
import dev.jnav.bytecode.ClassModel;
import dev.jnav.index.ClassRef;
import dev.jnav.source.MemberExtractor;
import dev.jnav.source.SourceProvider;
import dev.jnav.source.SourceText;
import dev.jnav.util.Deadline;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.InnerClassNode;
import org.objectweb.asm.tree.MethodNode;

import java.io.IOException;
import java.time.Duration;
import java.util.List;

/**
 * The code of a short class, shown instead of the list of its members: agents look up nearly every member of such a
 * class one by one (46 calls for a library of 20 classes), and the list costs about as much as the code.
 *
 * @param origin where the code is from: {@link SourceText#originLabel}
 */
record WholeClass(String origin, String code) {
    /** Most classes of a typical library fit (79% of Spring AI's model jar); a list of members is 1,000 characters or so. */
    private static final int MAX_CHARS = 3_000;
    /** Class files of the top-level class: code of more bytes than this is longer than {@link #MAX_CHARS}. */
    private static final int MAX_CLASS_BYTES = 10_000;
    /** The list of members is there at once, so a decompilation is worth only a short wait. */
    private static final Duration MAX_WAIT = Duration.ofSeconds(3);

    /** Null if the class is long, its code cannot be had soon, or the code does not show all that the class has. */
    static WholeClass of(ClassModel cm) throws IOException {
        ClassRef ref = cm.ref;
        // members of JDK classes are marked with the Java release they need, which the code does not say
        if (ref.container().isJdk() || classBytes(ref.topLevel()) > MAX_CLASS_BYTES) return null;
        SourceText source = Deadline.call(System.nanoTime() + MAX_WAIT.toNanos(), () -> SourceProvider.find(ref)).text();
        CompilationUnit cu = source == null ? null : source.cu();
        MemberExtractor.Range range = MemberExtractor.typeRange(cu, ref.nestedPath());
        if (range == null || !showsAllMembers(cu, cm)) return null;

        StringBuilder sb = new StringBuilder();
        for (ImportDeclaration i : cu.getImports()) sb.append(i.getTokenRange().map(Object::toString).orElse("")).append('\n');
        sb.append("// ").append(source.path).append(", lines ").append(range.startLine()).append('-').append(range.endLine()).append('\n');
        List<String> lines = List.of(source.lines()).subList(range.startLine() - 1, range.endLine());
        for (String l : Lookup.dedent(lines)) sb.append(l).append('\n');
        return sb.length() > MAX_CHARS ? null : new WholeClass(source.originLabel(), sb.toString());
    }

    /** Size of the class files that the code of a top-level class is decompiled from: its own and its nested classes'. */
    private static int classBytes(ClassRef top) throws IOException {
        String internal = top.internalName();
        byte[] own = top.container().readClass(internal);
        if (own == null) return Integer.MAX_VALUE;
        int total = own.length;
        for (InnerClassNode nested : ClassModel.readLight(top).node.innerClasses) {
            if (!nested.name.startsWith(internal + "$")) continue;
            byte[] b = top.container().readClass(nested.name);
            if (b != null) total += b.length;
        }
        return total;
    }

    /**
     * False if the bytecode has public or protected members the code does not: Lombok and annotation processors add them
     * while compiling, and the code alone would say that they do not exist.
     */
    private static boolean showsAllMembers(CompilationUnit cu, ClassModel cm) {
        List<String> path = cm.ref.nestedPath();
        for (FieldNode f : cm.fields(false)) {
            if (MemberExtractor.field(cu, path, f.name) == null) return false;
        }
        for (MethodNode m : cm.methods(false)) {
            boolean ctor = ClassModel.isConstructor(m);
            boolean inCode = MemberExtractor.method(cu, path, m.name, ctor, cm.erasedParams(m),
                    Lookup.sameArity(cm, m) == 1) != null;
            if (!inCode && !impliedByTheLanguage(cm, m)) return false;
        }
        return true;
    }

    /** Members that every reader of the code knows to be there: a default constructor, accessors of a record and the like. */
    private static boolean impliedByTheLanguage(ClassModel cm, MethodNode m) {
        boolean ctor = ClassModel.isConstructor(m);
        boolean noParameters = cm.erasedParams(m).isEmpty();
        return switch (cm.kind()) {
            case "record" -> ctor || noParameters && cm.field(m.name) != null
                    || List.of("equals", "hashCode", "toString").contains(m.name);
            case "enum" -> m.name.equals("values") || m.name.equals("valueOf");
            default -> ctor && noParameters && cm.methodsNamed("<init>").size() == 1;
        };
    }
}
