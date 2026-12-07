package dev.jnav.source;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.AnnotationMemberDeclaration;
import com.github.javaparser.ast.body.BodyDeclaration;
import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.body.EnumConstantDeclaration;
import com.github.javaparser.ast.body.EnumDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.comments.Comment;
import com.github.javaparser.ast.nodeTypes.NodeWithTypeParameters;
import com.github.javaparser.ast.type.TypeParameter;
import dev.jnav.util.Text;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/** Finds the source range of a type member, including its javadoc and annotations. */
public final class MemberExtractor {
    public record Range(int startLine, int endLine) {}

    private MemberExtractor() {}

    public static TypeDeclaration<?> findType(CompilationUnit cu, List<String> nestedPath) {
        if (cu == null || nestedPath.isEmpty()) return null;
        TypeDeclaration<?> cur = null;
        for (TypeDeclaration<?> td : cu.getTypes()) {
            if (td.getNameAsString().equals(nestedPath.get(0))) {
                cur = td;
                break;
            }
        }
        for (int i = 1; i < nestedPath.size() && cur != null; i++) {
            TypeDeclaration<?> next = null;
            for (BodyDeclaration<?> m : cur.getMembers()) {
                if (m instanceof TypeDeclaration<?> td && td.getNameAsString().equals(nestedPath.get(i))) {
                    next = td;
                    break;
                }
            }
            cur = next;
        }
        return cur;
    }

    public static Range typeRange(CompilationUnit cu, List<String> nestedPath) {
        TypeDeclaration<?> td = findType(cu, nestedPath);
        return td == null ? null : range(td);
    }

    public static Range method(CompilationUnit cu, List<String> nestedPath, String name, boolean ctor, List<String> erased) {
        return method(cu, nestedPath, name, ctor, erased, false);
    }

    /**
     * Source of a method or constructor whose erased simple parameter types are {@code erased}.
     * Type variables in source match any erased type. With {@code unambiguous} (the bytecode has no other
     * overload with this parameter count), a single source candidate with that count is accepted even if
     * its types are written differently; otherwise the types must match, so that a method missing from the
     * source (enum valueOf(String), Lombok) is never shown with the code of another overload.
     */
    public static Range method(CompilationUnit cu, List<String> nestedPath, String name, boolean ctor, List<String> erased,
                               boolean unambiguous) {
        TypeDeclaration<?> td = findType(cu, nestedPath);
        if (td == null) return null;
        List<CallableDeclaration<?>> cands = new ArrayList<>();
        if (ctor) {
            cands.addAll(td.getConstructors());
        } else {
            cands.addAll(td.getMethodsByName(name));
        }
        if (ctor && td instanceof RecordDeclaration rd && !rd.getCompactConstructors().isEmpty()
                && erased.size() == rd.getParameters().size()) {
            return range(rd.getCompactConstructors().get(0));
        }
        if (!ctor && cands.isEmpty()) {
            for (BodyDeclaration<?> m : td.getMembers()) {
                if (m instanceof AnnotationMemberDeclaration amd && amd.getNameAsString().equals(name)) return range(amd);
            }
            return null;
        }
        List<CallableDeclaration<?>> sameCount = new ArrayList<>();
        for (CallableDeclaration<?> c : cands) {
            if (c.getParameters().size() == erased.size()) sameCount.add(c);
        }
        for (CallableDeclaration<?> c : sameCount) {
            Set<String> typeVars = typeVariables(c);
            boolean ok = true;
            for (int i = 0; i < erased.size() && ok; i++) {
                String src = simpleType(c.getParameters().get(i));
                String base = src.replace("[]", "");
                if (typeVars.contains(base)) continue;
                ok = src.equalsIgnoreCase(erased.get(i));
            }
            if (ok) return range(c);
        }
        return unambiguous && sameCount.size() == 1 ? range(sameCount.get(0)) : null;
    }

    public static Range field(CompilationUnit cu, List<String> nestedPath, String name) {
        TypeDeclaration<?> td = findType(cu, nestedPath);
        if (td == null) return null;
        Optional<FieldDeclaration> f = td.getFieldByName(name);
        if (f.isPresent()) return range(f.get());
        if (td instanceof EnumDeclaration ed) {
            for (EnumConstantDeclaration e : ed.getEntries()) {
                if (e.getNameAsString().equals(name)) return range(e);
            }
        }
        if (td instanceof RecordDeclaration rd) {
            for (Parameter p : rd.getParameters()) {
                if (p.getNameAsString().equals(name)) return range(rd); // record component: show the record header
            }
        }
        return null;
    }

    static String simpleType(Parameter p) {
        String s = Text.stripGenerics(Text.stripAnnotations(p.getType().asString())).trim();
        int dims = 0;
        while (s.endsWith("[]")) {
            dims++;
            s = s.substring(0, s.length() - 2).trim();
        }
        if (p.isVarArgs()) dims++;
        return Text.lastSegment(s) + "[]".repeat(dims);
    }

    private static Set<String> typeVariables(Node n) {
        Set<String> out = new HashSet<>();
        for (Node cur = n; cur != null; cur = cur.getParentNode().orElse(null)) {
            if (cur instanceof NodeWithTypeParameters<?> nt) {
                for (TypeParameter tp : nt.getTypeParameters()) out.add(tp.getNameAsString());
            }
        }
        return out;
    }

    private static Range range(Node n) {
        if (n.getRange().isEmpty()) return null;
        int start = n.getRange().get().begin.line;
        int end = n.getRange().get().end.line;
        Optional<Comment> c = n.getComment();
        if (c.isPresent() && c.get().getRange().isPresent()) {
            start = Math.min(start, c.get().getRange().get().begin.line);
        }
        return new Range(start, end);
    }
}
