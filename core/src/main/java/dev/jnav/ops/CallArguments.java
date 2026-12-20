package dev.jnav.ops;

import dev.jnav.bytecode.ClassModel;
import dev.jnav.index.ClassRef;
import dev.jnav.util.Text;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.MethodNode;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The argument types of a call that failed, and which methods would accept them. Only a hint: overload resolution of the
 * compiler (inference, generics) is not repeated.
 */
final class CallArguments {
    /** How well a method fits; {@link #WELL} says something about what the caller wants, {@link #LOOSELY} does not. */
    enum Fit { NOT, LOOSELY, WELL }

    private static final List<String> WIDENING = List.of("byte", "short", "int", "long", "float", "double");
    private static final Map<String, String> BOXES = Map.of("byte", "Byte", "short", "Short", "int", "Integer", "long", "Long",
            "float", "Float", "double", "Double", "char", "Character", "boolean", "Boolean");
    /** Too many methods take one of these. */
    private static final Set<String> COMMON = Set.of("String", "CharSequence", "Object");

    private final Resolver rs;
    private final List<String> types;
    /** The classes of each argument: its own and all supertypes; empty if jnav does not know it (a class of the project). */
    private final List<Set<String>> classes = new ArrayList<>();
    private final Map<String, Integer> lambdaParameters = new HashMap<>();

    /** @param types as the compiler or the query names them: {@code java.lang.Class<com.app.Order>}, {@code int}, {@code (x)->x.trim()} */
    CallArguments(Resolver rs, List<String> types) {
        this.rs = rs;
        this.types = types.stream().map(CallArguments::erased).toList();
        for (String t : this.types) classes.add(classesOf(t));
    }

    /** {@code <null>} and lambdas stay as they are. */
    private static String erased(String type) {
        String t = type.replaceFirst("^<anonymous (.*)>$", "$1");
        return isLambda(t) || t.startsWith("<") ? t : Text.stripGenerics(t).trim();
    }

    /**
     * The types in what javac prints after the name of a missing method: {@code java.lang.String,int)}. Null for an empty
     * text: the call is not known.
     */
    static List<String> split(String printed) {
        if (printed.isEmpty()) return null;
        String s = printed.strip().replaceFirst("\\)$", "");
        List<String> out = new ArrayList<>();
        int depth = 0;
        int angles = 0;
        int from = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            char before = i == 0 ? ' ' : s.charAt(i - 1);
            if ("([{".indexOf(c) >= 0) depth++;
            else if (")]}".indexOf(c) >= 0) depth--;
            else if (c == '<' && Character.isJavaIdentifierPart(before)) angles++; // not the "less than" of a lambda
            else if (c == '>' && before != '-' && angles > 0) angles--;
            else if (c == ',' && depth == 0 && angles == 0) {
                out.add(s.substring(from, i).trim());
                from = i + 1;
            }
        }
        if (!s.isBlank()) out.add(s.substring(from).trim());
        return out;
    }

    private static boolean isLambda(String t) {
        return t.contains("->") || t.contains("::");
    }

    private Set<String> classesOf(String type) {
        Set<String> out = new HashSet<>();
        if (isLambda(type) || type.isEmpty() || type.startsWith("<") || type.endsWith("[]") || BOXES.containsKey(type)) return out;
        List<String> found = rs.findClasses(type, false);
        if (found.isEmpty() || found.size() > 1 && !Lookup.clearlyBest(found)) return out;
        try {
            for (ClassModel c : rs.hierarchy(ClassModel.read(rs.ref(found.get(0))), 60)) {
                out.add(c.ref.binaryName());
                out.addAll(c.supertypes());
            }
        } catch (IOException e) {
            return Set.of(); // unreadable: as if unknown
        }
        return out;
    }

    Fit fit(MethodNode m) {
        List<Type> params = new ArrayList<>(List.of(Type.getArgumentTypes(m.desc)));
        Fit f = fit(params);
        if (f != Fit.NOT || (m.access & Opcodes.ACC_VARARGS) == 0 || types.size() < params.size() - 1) return f;
        // the last parameter as any number of single values
        Type element = Type.getType(params.remove(params.size() - 1).getDescriptor().substring(1));
        while (params.size() < types.size()) params.add(element);
        return fit(params);
    }

    private Fit fit(List<Type> params) {
        if (params.size() != types.size()) return Fit.NOT;
        int well = 0;
        boolean telling = false;
        for (int i = 0; i < params.size(); i++) {
            Fit f = fit(i, params.get(i));
            if (f == Fit.NOT) return Fit.NOT;
            if (f == Fit.LOOSELY) continue;
            well++;
            boolean primitive = params.get(i).getSort() < Type.ARRAY;
            telling |= !primitive && !isLambda(types.get(i)) && !COMMON.contains(ClassModel.simpleErased(params.get(i)));
        }
        // a String or a lambda alone fits too much to tell anything; two arguments that both fit do tell
        return telling || well >= 2 && well == types.size() ? Fit.WELL : Fit.LOOSELY;
    }

    private Fit fit(int i, Type param) {
        String arg = types.get(i);
        String wanted = param.getClassName();
        boolean primitive = param.getSort() < Type.ARRAY;
        if (arg.startsWith("<")) return primitive ? Fit.NOT : Fit.LOOSELY; // <null>
        if (isLambda(arg)) {
            int takes = lambdaParameters(param);
            return takes >= 0 && (arg.contains("::") || takes == parametersOf(arg)) ? Fit.WELL : Fit.NOT;
        }
        String simple = Text.lastSegment(arg);
        if (primitive) {
            String unboxed = BOXES.entrySet().stream().filter(b -> b.getValue().equals(simple)).map(Map.Entry::getKey).findFirst().orElse(arg);
            boolean widened = WIDENING.contains(unboxed) && WIDENING.indexOf(unboxed) <= WIDENING.indexOf(wanted);
            return unboxed.equals(wanted) || widened ? Fit.WELL : Fit.NOT;
        }
        if (wanted.equals("java.lang.Object")) return Fit.LOOSELY; // also a type variable
        if (BOXES.containsKey(arg)) return wanted.equals("java.lang." + BOXES.get(arg)) ? Fit.WELL : Fit.NOT;
        if (classes.get(i).contains(wanted)) return Fit.WELL;
        boolean sameName = arg.indexOf('.') >= 0 && !arg.endsWith("[]") ? arg.equals(wanted.replace('$', '.')) : simple.equals(ClassModel.simpleErased(param));
        return sameName ? Fit.WELL : Fit.NOT;
    }

    /** How many parameters a lambda for this type has; -1 if it is not an interface with one abstract method. */
    private int lambdaParameters(Type param) {
        if (param.getSort() != Type.OBJECT) return -1;
        return lambdaParameters.computeIfAbsent(param.getClassName(), name -> {
            ClassRef ref = rs.ref(name);
            if (ref == null) return -1;
            try {
                ClassModel c = ClassModel.read(ref);
                List<MethodNode> toImplement = c.methods(false).stream()
                        .filter(m -> (m.access & Opcodes.ACC_ABSTRACT) != 0 && !m.name.equals("equals")).toList();
                return c.isInterface() && toImplement.size() == 1 ? Type.getArgumentTypes(toImplement.get(0).desc).length : -1;
            } catch (IOException e) {
                return -1; // unreadable: as if unknown
            }
        });
    }

    /** Of {@code ()->1}, {@code x->x}, {@code (a,b)->a}. */
    private static int parametersOf(String lambda) {
        String params = lambda.substring(0, lambda.indexOf("->")).replaceAll("[()\\s]", "");
        return params.isEmpty() ? 0 : params.split(",").length;
    }
}
