package dev.jnav.source;

import com.github.javaparser.JavaParser;
import com.github.javaparser.JavaToken;
import com.github.javaparser.ParseResult;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.ImportDeclaration;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.NodeList;
import com.github.javaparser.ast.body.AnnotationMemberDeclaration;
import com.github.javaparser.ast.body.BodyDeclaration;
import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.body.CompactConstructorDeclaration;
import com.github.javaparser.ast.body.EnumConstantDeclaration;
import com.github.javaparser.ast.body.EnumDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.nodeTypes.NodeWithTypeParameters;
import com.github.javaparser.ast.type.TypeParameter;
import dev.jnav.util.Text;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Where the types and members of a source file are. Kept instead of the parser's syntax tree, which takes about 50 times
 * the memory of the text: megabytes for a large class.
 */
public final class Members {
    /** Lines of a type or member, with its documentation and annotations. */
    public record Range(int startLine, int endLine) {}

    private record Type(String name, Range range, List<Type> nested, List<Callable> callables, Map<String, Range> fields) {}

    /** @param params simple erased types as written in the source, {@link #ANY_TYPE} for a type variable */
    private record Callable(String name, List<String> params, Range range) {}

    private static final String CONSTRUCTOR = "<init>";
    /** A type variable matches any erased type: its bound is not looked up. */
    private static final String ANY_TYPE = "?";

    private final List<String> imports;
    private final List<Type> types;
    private final boolean complete;

    private Members(List<String> imports, List<Type> types, boolean complete) {
        this.imports = imports;
        this.types = types;
        this.complete = complete;
    }

    static Members parse(String text) {
        // BLEEDING_EDGE, not RAW: without a language level the parser does not know yield
        ParserConfiguration cfg = new ParserConfiguration().setLanguageLevel(ParserConfiguration.LanguageLevel.BLEEDING_EDGE);
        // Checks of the language level and the search for the node of each comment: not needed here, and most of the time
        // for a class with much documentation (Character: 1 s and 1.4 GB of garbage).
        cfg.getProcessors().clear();
        try {
            ParseResult<CompilationUnit> r = new JavaParser(cfg).parse(text);
            Optional<CompilationUnit> cu = r.getResult();
            if (cu.isEmpty()) return new Members(List.of(), List.of(), false);
            List<String> imports = new ArrayList<>();
            for (ImportDeclaration i : cu.get().getImports()) imports.add(i.getTokenRange().map(Object::toString).orElse(""));
            List<Type> types = new ArrayList<>();
            for (TypeDeclaration<?> t : cu.get().getTypes()) types.add(type(t, Set.of()));
            return new Members(imports, types, r.isSuccessful());
        } catch (RuntimeException | StackOverflowError e) { // deeply nested code
            return new Members(List.of(), List.of(), false);
        }
    }

    /** False if the parser could not read all of the text: a member that is not found here may still be in it. */
    public boolean complete() {
        return complete;
    }

    /** The import declarations as written. */
    public List<String> imports() {
        return imports;
    }

    /** @param path simple names from the top-level type to the nested one */
    public Range type(List<String> path) {
        Type t = find(path);
        return t == null ? null : t.range();
    }

    /**
     * A method or constructor whose erased simple parameter types are {@code erased}; null if the source has none.
     * Type variables in source match any erased type, if no overload has the exact types. With {@code unambiguous} (the bytecode has no other
     * overload with this parameter count), a single source candidate with that count is accepted even if
     * its types are written differently; otherwise the types must match, so that a method missing from the
     * source (enum valueOf(String), Lombok) is never shown with the code of another overload.
     *
     * @param name {@code <init>} for a constructor
     */
    public Range method(List<String> path, String name, List<String> erased, boolean unambiguous) {
        Type t = find(path);
        if (t == null) return null;
        List<Callable> sameCount = new ArrayList<>();
        for (Callable c : t.callables()) {
            if (!c.name().equals(name) || c.params().size() != erased.size()) continue;
            if (matches(c.params(), erased) && !c.params().contains(ANY_TYPE)) return c.range();
            sameCount.add(c);
        }
        for (Callable c : sameCount) {
            if (matches(c.params(), erased)) return c.range();
        }
        return unambiguous && sameCount.size() == 1 ? sameCount.get(0).range() : null;
    }

    private static boolean matches(List<String> params, List<String> erased) {
        for (int i = 0; i < params.size(); i++) {
            String p = params.get(i);
            if (!p.equals(ANY_TYPE) && !p.equalsIgnoreCase(erased.get(i))) return false;
        }
        return true;
    }

    /** A field, an enum constant, or a record component (the record with its header). */
    public Range field(List<String> path, String name) {
        Type t = find(path);
        return t == null ? null : t.fields().get(name);
    }

    private Type find(List<String> path) {
        List<Type> in = types;
        Type found = null;
        for (String name : path) {
            found = null;
            for (Type t : in) {
                if (t.name().equals(name)) {
                    found = t;
                    break;
                }
            }
            if (found == null) return null;
            in = found.nested();
        }
        return found;
    }

    // ---- from the syntax tree ----

    private static Type type(TypeDeclaration<?> td, Set<String> outerVariables) {
        Set<String> variables = withTypeVariables(outerVariables, td);
        Range range = range(td);
        List<Type> nested = new ArrayList<>();
        List<Callable> callables = new ArrayList<>();
        Map<String, Range> fields = new HashMap<>();
        for (BodyDeclaration<?> m : td.getMembers()) {
            if (m instanceof TypeDeclaration<?> n) {
                nested.add(type(n, variables));
            } else if (m instanceof CallableDeclaration<?> c) {
                String name = c.isConstructorDeclaration() ? CONSTRUCTOR : c.getNameAsString();
                callables.add(new Callable(name, types(c.getParameters(), withTypeVariables(variables, c)), range(c)));
            } else if (m instanceof CompactConstructorDeclaration && td instanceof RecordDeclaration rd) {
                callables.add(new Callable(CONSTRUCTOR, types(rd.getParameters(), variables), range(m)));
            } else if (m instanceof AnnotationMemberDeclaration a) {
                callables.add(new Callable(a.getNameAsString(), List.of(), range(a)));
            } else if (m instanceof FieldDeclaration f) {
                for (VariableDeclarator v : f.getVariables()) fields.put(v.getNameAsString(), range(f));
            }
        }
        if (td instanceof EnumDeclaration ed) {
            for (EnumConstantDeclaration e : ed.getEntries()) fields.put(e.getNameAsString(), range(e));
        }
        if (td instanceof RecordDeclaration rd) {
            for (Parameter p : rd.getParameters()) fields.put(p.getNameAsString(), range);
        }
        return new Type(td.getNameAsString(), range, nested, callables, fields);
    }

    /** The type variables that can be used in a declaration: those of the declarations around it and its own. */
    private static Set<String> withTypeVariables(Set<String> outer, Node n) {
        if (!(n instanceof NodeWithTypeParameters<?> own) || own.getTypeParameters().isEmpty()) return outer;
        Set<String> all = new HashSet<>(outer);
        for (TypeParameter tp : own.getTypeParameters()) all.add(tp.getNameAsString());
        return all;
    }

    private static List<String> types(NodeList<Parameter> params, Set<String> typeVariables) {
        List<String> out = new ArrayList<>();
        for (Parameter p : params) {
            String type = simpleType(p);
            out.add(typeVariables.contains(type.replace("[]", "")) ? ANY_TYPE : type);
        }
        return out;
    }

    private static String simpleType(Parameter p) {
        String s = Text.stripGenerics(Text.stripAnnotations(p.getType().asString())).trim();
        int dims = 0;
        while (s.endsWith("[]")) {
            dims++;
            s = s.substring(0, s.length() - 2).trim();
        }
        if (p.isVarArgs()) dims++;
        return Text.lastSegment(s) + "[]".repeat(dims);
    }

    /**
     * With the comments right above, up to the documentation: it may have other comments below it, and Markdown
     * documentation is one comment per line. What is above the documentation (a license) is not about this member.
     */
    private static Range range(Node n) {
        int start = n.getRange().orElseThrow().begin.line;
        int lineBreaks = 0;
        for (JavaToken t = previous(n.getTokenRange().orElseThrow().getBegin()); t != null && lineBreaks < 2; t = previous(t)) {
            if (t.getCategory().isEndOfLine()) {
                lineBreaks++;
            } else if (t.getCategory().isComment() && (lineBreaks == 0 || !followsCode(t))) {
                start = t.getRange().orElseThrow().begin.line;
                if (t.getText().startsWith("/**")) break;
                lineBreaks = 0;
            } else if (!t.getCategory().isWhitespace()) {
                break;
            }
        }
        return new Range(start, n.getRange().orElseThrow().end.line);
    }

    /** Whether the comment is about code before it on its line: {@code int a; // like this}. */
    private static boolean followsCode(JavaToken comment) {
        JavaToken t = previous(comment);
        while (t != null && t.getCategory().isWhitespaceOrComment() && !t.getCategory().isEndOfLine()) t = previous(t);
        return t != null && !t.getCategory().isEndOfLine();
    }

    private static JavaToken previous(JavaToken t) {
        return t.getPreviousToken().orElse(null);
    }
}
