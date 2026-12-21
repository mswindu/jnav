package dev.jnav.bytecode;

import dev.jnav.index.ClassRef;
import dev.jnav.util.Text;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.signature.SignatureReader;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.InnerClassNode;
import org.objectweb.asm.tree.LocalVariableNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.util.TraceSignatureVisitor;

import java.io.IOException;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Structure of one class from its bytecode, rendered in Java terms. */
public final class ClassModel {
    /** Characters of the arguments of one enum constant: a flag, a number, a short name. */
    private static final int MAX_ENUM_ARGUMENTS = 60;

    public final ClassRef ref;
    public final ClassNode node;
    private final int access;
    private final boolean innerNonStatic;
    private final String outerInternal;

    private ClassModel(ClassRef ref, ClassNode node) {
        this.ref = ref;
        this.node = node;
        int acc = node.access;
        boolean inner = false;
        String outer = null;
        for (InnerClassNode ic : node.innerClasses) {
            if (ic.name.equals(node.name)) {
                acc = ic.access | (node.access & Opcodes.ACC_DEPRECATED);
                if (ic.outerName != null && (ic.access & Opcodes.ACC_STATIC) == 0
                        && (ic.access & Opcodes.ACC_INTERFACE) == 0 && (ic.access & Opcodes.ACC_ENUM) == 0) {
                    inner = true;
                }
                outer = ic.outerName;
            }
        }
        this.access = acc;
        this.innerNonStatic = inner;
        this.outerInternal = outer;
    }

    public static ClassModel read(ClassRef ref) throws IOException {
        return read(ref, ClassReader.SKIP_FRAMES);
    }

    /** Declarations only, without method bodies: fast, but parameter names may be missing. */
    public static ClassModel readLight(ClassRef ref) throws IOException {
        return read(ref, ClassReader.SKIP_CODE | ClassReader.SKIP_FRAMES);
    }

    private static ClassModel read(ClassRef ref, int flags) throws IOException {
        byte[] b = ref.container().readClass(ref.internalName());
        if (b == null) throw new IOException("class file not found: " + ref.binaryName());
        ClassNode n = new ClassNode();
        try {
            new ClassReader(b).accept(n, flags);
        } catch (RuntimeException e) {
            throw new IOException("cannot parse class file of " + ref.binaryName() + " (unsupported Java version or corrupt file): " + e.getMessage());
        }
        return new ClassModel(ref, n);
    }

    // ---- class level ----

    public String kind() {
        if ((access & Opcodes.ACC_ANNOTATION) != 0) return "@interface";
        if ((access & Opcodes.ACC_INTERFACE) != 0) return "interface";
        if ((access & Opcodes.ACC_ENUM) != 0) return "enum";
        if ("java/lang/Record".equals(node.superName)) return "record";
        return "class";
    }

    public boolean isInterface() {
        return (access & Opcodes.ACC_INTERFACE) != 0;
    }

    public String pkg() {
        return ref.packageName();
    }

    public String shortType(String t) {
        return Text.shortenTypes(t, pkg());
    }

    public boolean deprecated() {
        return isDeprecated(node.access, node.visibleAnnotations);
    }

    public String sourceFile() {
        return node.sourceFile;
    }

    /** E.g. {@code public interface RestClient.Builder} or {@code public class HashMap<K, V> extends AbstractMap<K, V> implements Map<K, V>}. */
    public String declaration() {
        String kind = kind();
        int mods = access & (Modifier.classModifiers() | Modifier.STATIC);
        if (isInterface()) mods &= ~(Modifier.ABSTRACT | Modifier.STATIC);
        if (kind.equals("enum") || kind.equals("record")) mods &= ~(Modifier.FINAL | Modifier.STATIC);
        StringBuilder sb = new StringBuilder();
        if (deprecated()) sb.append("@Deprecated ");
        String m = Modifier.toString(mods);
        if (!m.isEmpty()) sb.append(m).append(' ');
        sb.append(kind).append(' ').append(ref.simpleBinary().replace('$', '.'));

        String rest;
        if (node.signature != null) {
            String decl;
            try {
                TraceSignatureVisitor v = new TraceSignatureVisitor(node.access);
                new SignatureReader(node.signature).accept(v);
                decl = v.getDeclaration();
            } catch (RuntimeException e) {
                decl = plainSupertypes();
            }
            rest = decl;
        } else {
            rest = plainSupertypes();
        }
        rest = rest.replace(" extends java.lang.Object", "");
        if (isInterface()) rest = rest.replace(" implements ", " extends ");
        rest = rest.replaceAll(" extends java\\.lang\\.Enum<[^>]*>", "")
                .replace(" extends java.lang.Record", "")
                .replaceAll("( extends)? java\\.lang\\.annotation\\.Annotation", "");
        if (rest.endsWith(" extends")) rest = rest.substring(0, rest.length() - " extends".length());
        sb.append(shortType(rest));
        return sb.toString().trim();
    }

    private String plainSupertypes() {
        StringBuilder sb = new StringBuilder();
        if (node.superName != null && !isInterface()) sb.append(" extends ").append(node.superName.replace('/', '.'));
        if (!node.interfaces.isEmpty()) {
            sb.append(isInterface() ? " extends " : " implements ");
            List<String> names = new ArrayList<>();
            for (String i : node.interfaces) names.add(i.replace('/', '.'));
            sb.append(String.join(", ", names));
        }
        return sb.toString();
    }

    /** Binary names of the superclass and interfaces. */
    public List<String> supertypes() {
        List<String> out = new ArrayList<>();
        if (node.superName != null) out.add(node.superName.replace('/', '.'));
        for (String i : node.interfaces) out.add(i.replace('/', '.'));
        return out;
    }

    public boolean visible(int acc, boolean all) {
        if ((acc & Opcodes.ACC_SYNTHETIC) != 0) return false;
        if (all) return true;
        if (isInterface()) return (acc & Opcodes.ACC_PRIVATE) == 0;
        return (acc & (Opcodes.ACC_PUBLIC | Opcodes.ACC_PROTECTED)) != 0;
    }

    public List<MethodNode> methods(boolean all) {
        List<MethodNode> out = new ArrayList<>();
        for (MethodNode m : node.methods) {
            if ((m.access & Opcodes.ACC_BRIDGE) != 0 || m.name.equals("<clinit>")) continue;
            if (visible(m.access, all)) out.add(m);
        }
        return out;
    }

    /** Non-synthetic methods with this name, regardless of visibility. */
    public List<MethodNode> methodsNamed(String name) {
        List<MethodNode> out = new ArrayList<>();
        for (MethodNode m : node.methods) {
            if ((m.access & (Opcodes.ACC_SYNTHETIC | Opcodes.ACC_BRIDGE)) != 0) continue;
            if (m.name.equals(name)) out.add(m);
        }
        return out;
    }

    public List<FieldNode> fields(boolean all) {
        List<FieldNode> out = new ArrayList<>();
        for (FieldNode f : node.fields) {
            if ((f.access & Opcodes.ACC_ENUM) != 0) continue;
            if (visible(f.access, all)) out.add(f);
        }
        return out;
    }

    public FieldNode field(String name) {
        for (FieldNode f : node.fields) {
            if ((f.access & Opcodes.ACC_SYNTHETIC) == 0 && f.name.equals(name)) return f;
        }
        return null;
    }

    public List<String> enumConstants() {
        List<String> out = new ArrayList<>();
        for (FieldNode f : node.fields) {
            if ((f.access & Opcodes.ACC_ENUM) != 0) out.add(f.name);
        }
        return out;
    }

    /**
     * The constants of an enum with what they are created with.
     *
     * @param parameters of the constructor, if it is the same one for all of them; else empty
     * @param constants  {@code NAME(true)}; {@code NAME(...)} if the arguments are long or no literals
     */
    public record EnumConstants(List<String> parameters, List<String> constants) {}

    /** Null if there are no arguments that can be shown. */
    public EnumConstants enumConstantsWithArguments() {
        Map<String, EnumArguments.Creation> creations = EnumArguments.of(node);
        List<String> constants = new ArrayList<>();
        Set<String> constructors = new HashSet<>();
        boolean known = false;
        for (String name : enumConstants()) {
            EnumArguments.Creation c = creations.get(name);
            constructors.add(c == null ? "" : c.constructor());
            String arguments = c == null || c.arguments() == null ? null : String.join(", ", c.arguments());
            boolean shown = arguments != null && arguments.length() <= MAX_ENUM_ARGUMENTS;
            known |= shown;
            constants.add(c == null ? name : name + "(" + (shown ? arguments : "...") + ")");
        }
        if (!known) return null;
        List<String> parameters = List.of();
        for (MethodNode m : methodsNamed("<init>")) {
            if (constructors.equals(Set.of(m.desc))) parameters = signature(m).params();
        }
        return new EnumConstants(parameters, constants);
    }

    /** Member classes declared directly in this class, as {@code kind Name}. */
    public List<String> nestedClasses(boolean all) {
        List<String> out = new ArrayList<>();
        for (InnerClassNode ic : node.innerClasses) {
            if (!node.name.equals(ic.outerName) || ic.innerName == null) continue;
            if (!all && (ic.access & (Opcodes.ACC_PUBLIC | Opcodes.ACC_PROTECTED)) == 0 && !isInterface()) continue;
            String k = (ic.access & Opcodes.ACC_ANNOTATION) != 0 ? "@interface"
                    : (ic.access & Opcodes.ACC_INTERFACE) != 0 ? "interface"
                    : (ic.access & Opcodes.ACC_ENUM) != 0 ? "enum" : "class";
            out.add(k + " " + ic.innerName);
        }
        return out;
    }

    // ---- members ----

    public static boolean isDeprecated(int acc, List<AnnotationNode> annotations) {
        if ((acc & Opcodes.ACC_DEPRECATED) != 0) return true;
        if (annotations != null) {
            for (AnnotationNode a : annotations) {
                if ("Ljava/lang/Deprecated;".equals(a.desc)) return true;
            }
        }
        return false;
    }

    public static boolean isConstructor(MethodNode m) {
        return m.name.equals("<init>");
    }

    /** Parameters that exist in bytecode but not in source (outer instance, enum name/ordinal). */
    int syntheticLeadingParams(MethodNode m, int sigParamCount) {
        Type[] desc = Type.getArgumentTypes(m.desc);
        if (sigParamCount >= 0) return Math.max(0, desc.length - sigParamCount);
        if (!isConstructor(m)) return 0;
        if ((access & Opcodes.ACC_ENUM) != 0 && desc.length >= 2
                && desc[0].getDescriptor().equals("Ljava/lang/String;") && desc[1].getSort() == Type.INT) {
            return 2;
        }
        if (innerNonStatic && desc.length >= 1 && desc[0].getSort() == Type.OBJECT
                && desc[0].getInternalName().equals(outerInternal)) {
            return 1;
        }
        return 0;
    }

    private record Sig(String typeParams, List<String> params, String returnType) {}

    private Sig genericSignature(MethodNode m) {
        if (m.signature == null) return null;
        try {
            TraceSignatureVisitor v = new TraceSignatureVisitor(m.access);
            new SignatureReader(m.signature).accept(v);
            String decl = v.getDeclaration();
            int depth = 0;
            int open = -1;
            for (int i = 0; i < decl.length(); i++) {
                char c = decl.charAt(i);
                if (c == '<') depth++;
                else if (c == '>') depth--;
                else if (c == '(' && depth == 0) {
                    open = i;
                    break;
                }
            }
            if (open < 0) return null;
            String inside = decl.substring(open + 1, decl.lastIndexOf(')'));
            List<String> params = inside.isBlank() ? List.of() : Text.splitTopLevel(inside, ',');
            return new Sig(decl.substring(0, open).trim(), params, v.getReturnType());
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * Declaration of a method or constructor in parts.
     *
     * @param head everything before the parameters: {@code public static <T> List<T> of}
     * @param params types, with names where known: {@code int size}
     * @param tail the {@code throws} clause or an empty string
     */
    public record Signature(String head, List<String> params, String tail) {
        @Override
        public String toString() {
            return head + "(" + String.join(", ", params) + ")" + tail;
        }
    }

    /** Java-like declaration line of a method or constructor. */
    public String methodSignature(MethodNode m) {
        return signature(m).toString();
    }

    public Signature signature(MethodNode m) {
        boolean ctor = isConstructor(m);
        Type[] desc = Type.getArgumentTypes(m.desc);
        Sig sig = genericSignature(m);
        List<String> types = new ArrayList<>();
        String typeParams = "";
        String ret;
        if (sig != null) {
            types.addAll(sig.params());
            typeParams = sig.typeParams();
            ret = sig.returnType();
        } else {
            for (Type t : desc) types.add(t.getClassName());
            ret = Type.getReturnType(m.desc).getClassName();
        }
        int synth = syntheticLeadingParams(m, sig != null ? sig.params().size() : -1);
        if (sig == null) types = new ArrayList<>(types.subList(Math.min(synth, types.size()), types.size()));
        List<String> names = paramNames(m, desc);
        names = names.subList(Math.min(synth, names.size()), names.size());
        if ((m.access & Opcodes.ACC_VARARGS) != 0 && !types.isEmpty()) {
            String last = types.get(types.size() - 1);
            if (last.endsWith("[]")) types.set(types.size() - 1, last.substring(0, last.length() - 2) + "...");
        }

        StringBuilder sb = new StringBuilder();
        if (isDeprecated(m.access, m.visibleAnnotations)) sb.append("@Deprecated ");
        String mods = methodModifiers(m.access);
        if (!mods.isEmpty()) sb.append(mods).append(' ');
        if (!typeParams.isEmpty()) sb.append(shortType(typeParams)).append(' ');
        if (ctor) sb.append(ref.simpleName());
        else sb.append(shortType(ret)).append(' ').append(m.name);
        List<String> params = new ArrayList<>();
        for (int i = 0; i < types.size(); i++) {
            String n = i < names.size() ? names.get(i) : null;
            params.add(shortType(types.get(i)) + (n != null ? " " + n : ""));
        }
        String tail = "";
        if (m.exceptions != null && !m.exceptions.isEmpty()) {
            List<String> ex = new ArrayList<>();
            for (String e : m.exceptions) ex.add(shortType(e.replace('/', '.')));
            tail = " throws " + String.join(", ", ex);
        }
        return new Signature(sb.toString(), params, tail);
    }

    private String methodModifiers(int acc) {
        if (isInterface()) {
            List<String> parts = new ArrayList<>();
            if ((acc & Opcodes.ACC_PRIVATE) != 0) parts.add("private");
            if ((acc & Opcodes.ACC_STATIC) != 0) parts.add("static");
            else if ((acc & Opcodes.ACC_ABSTRACT) == 0 && (acc & Opcodes.ACC_PRIVATE) == 0) parts.add("default");
            return String.join(" ", parts);
        }
        return Modifier.toString(acc & Modifier.methodModifiers());
    }

    private List<String> paramNames(MethodNode m, Type[] desc) {
        String[] names = new String[desc.length];
        if (m.parameters != null && m.parameters.size() == desc.length) {
            for (int i = 0; i < desc.length; i++) names[i] = m.parameters.get(i).name;
        } else if (m.localVariables != null && !m.localVariables.isEmpty()) {
            int slot = (m.access & Opcodes.ACC_STATIC) != 0 ? 0 : 1;
            for (int i = 0; i < desc.length; i++) {
                LocalVariableNode best = null;
                int bestPos = Integer.MAX_VALUE;
                for (LocalVariableNode lv : m.localVariables) {
                    if (lv.index != slot) continue;
                    int pos = m.instructions.indexOf(lv.start);
                    if (pos < bestPos) {
                        bestPos = pos;
                        best = lv;
                    }
                }
                if (best != null && !best.name.equals("this")) names[i] = best.name;
                slot += desc[i].getSize();
            }
        }
        return Arrays.asList(names);
    }

    /** Simple erased parameter types as in source, e.g. {@code [String, int[], List]}. */
    public List<String> erasedParams(MethodNode m) {
        Type[] desc = Type.getArgumentTypes(m.desc);
        Sig sig = genericSignature(m);
        int synth = syntheticLeadingParams(m, sig != null ? sig.params().size() : -1);
        List<String> out = new ArrayList<>();
        for (int i = synth; i < desc.length; i++) out.add(simpleErased(desc[i]));
        return out;
    }

    public static String simpleErased(Type t) {
        if (t.getSort() == Type.ARRAY) return simpleErased(t.getElementType()) + "[]".repeat(t.getDimensions());
        return Text.lastSegment(t.getClassName());
    }

    /** Query that selects exactly this method: {@code a.b.C.name(String, int)} or {@code new a.b.C(String)}. */
    public String methodQuery(MethodNode m) {
        String params = "(" + String.join(", ", erasedParams(m)) + ")";
        return isConstructor(m) ? "new " + ref.javaName() + params : ref.javaName() + "." + m.name + params;
    }

    public String fieldSignature(FieldNode f) {
        StringBuilder sb = new StringBuilder();
        if (isDeprecated(f.access, f.visibleAnnotations)) sb.append("@Deprecated ");
        int mods = f.access & Modifier.fieldModifiers();
        if (isInterface()) mods &= ~(Modifier.PUBLIC | Modifier.STATIC | Modifier.FINAL);
        String m = Modifier.toString(mods);
        if (!m.isEmpty()) sb.append(m).append(' ');
        String type = Type.getType(f.desc).getClassName();
        if (f.signature != null) {
            try {
                TraceSignatureVisitor v = new TraceSignatureVisitor(0);
                new SignatureReader(f.signature).acceptType(v);
                type = v.getDeclaration();
            } catch (RuntimeException ignored) {
                // keep erased type
            }
        }
        sb.append(shortType(type)).append(' ').append(f.name);
        if (f.value != null) {
            Object v = f.value;
            String s = v instanceof String str ? "\"" + Text.oneLine(str, 120).replace("\"", "\\\"") + "\"" : String.valueOf(v);
            if (v instanceof Long) s += "L";
            else if (v instanceof Float) s += "f";
            sb.append(" = ").append(s);
        }
        return sb.toString();
    }
}
