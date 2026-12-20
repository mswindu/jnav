package dev.jnav.bytecode;

import dev.jnav.index.ClassRef;
import dev.jnav.index.JarContainer;
import dev.jnav.index.ZipsAccess;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.MethodNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Class files that javac does not write: obfuscators leave broken signatures, other compilers none at all. */
class ClassModelTest {
    @TempDir
    Path dir;

    @AfterEach
    void closeJars() {
        ZipsAccess.closeAll();
    }

    private ClassRef classFile(byte[] content) throws IOException {
        Path jar = dir.resolve("odd.jar");
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar))) {
            out.putNextEntry(new JarEntry("org/odd/Odd.class"));
            out.write(content);
            out.closeEntry();
        }
        return new ClassRef("org.odd.Odd", JarContainer.of(jar, "org.odd:odd:1", null));
    }

    private static ClassWriter odd(int access, String signature, String superName, String... interfaces) {
        ClassWriter cw = new ClassWriter(0);
        cw.visit(Opcodes.V17, access, "org/odd/Odd", signature, superName, interfaces);
        return cw;
    }

    private static final String BROKEN = "<T:Lnot a signature";

    @Test
    void aClassWithABrokenSignatureIsShownWithItsPlainTypes() throws IOException {
        ClassWriter cw = odd(Opcodes.ACC_PUBLIC, BROKEN, "java/util/AbstractList", "java/io/Serializable", "java/lang/Cloneable");
        cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT, "pick", "(Ljava/util/List;I)Ljava/lang/String;", BROKEN, new String[] {"java/io/IOException"}).visitEnd();
        ClassModel cm = ClassModel.read(classFile(cw.toByteArray()));
        assertEquals("public class Odd extends java.util.AbstractList implements java.io.Serializable, Cloneable", cm.declaration());
        MethodNode pick = cm.methods(false).get(0);
        String signature = cm.methodSignature(pick);
        assertTrue(signature.startsWith("public abstract String pick(") && signature.contains("List") && signature.contains("int")
                && signature.contains("IOException"), signature);
    }

    @Test
    void anInterfaceWithABrokenSignatureExtendsItsInterfaces() throws IOException {
        ClassWriter cw = odd(Opcodes.ACC_PUBLIC | Opcodes.ACC_INTERFACE | Opcodes.ACC_ABSTRACT, BROKEN, "java/lang/Object", "java/lang/Runnable");
        assertEquals("public interface Odd extends Runnable", ClassModel.read(classFile(cw.toByteArray())).declaration());
    }

    /** The compiler passes name and ordinal: nobody writes them in a call. */
    @Test
    void theHiddenParametersOfAnEnumConstructorAreNotShown() throws IOException {
        ClassWriter cw = odd(Opcodes.ACC_PUBLIC | Opcodes.ACC_ENUM | Opcodes.ACC_FINAL, null, "java/lang/Enum");
        cw.visitMethod(Opcodes.ACC_PRIVATE, "<init>", "(Ljava/lang/String;ILjava/lang/String;)V", null, null).visitEnd();
        ClassModel cm = ClassModel.read(classFile(cw.toByteArray()));
        MethodNode ctor = cm.methods(true).get(0);
        assertEquals(List.of("String"), cm.erasedParams(ctor));
    }

    @Test
    void aFileThatIsNoClassIsAnErrorThatNamesIt() throws IOException {
        ClassRef ref = classFile(new byte[] {1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12});
        IOException e = assertThrows(IOException.class, () -> ClassModel.read(ref));
        assertTrue(e.getMessage().contains("cannot parse class file of org.odd.Odd"), e.getMessage());
    }
}
