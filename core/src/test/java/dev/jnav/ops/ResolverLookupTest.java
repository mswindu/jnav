package dev.jnav.ops;

import dev.jnav.TestBuilds;
import dev.jnav.index.ClassIndex;
import dev.jnav.index.JdkApi;
import dev.jnav.index.JdkContainer;
import dev.jnav.workspace.Workspace;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Lookups against the JDK only (a directory without builds). */
class ResolverLookupTest {
    @TempDir
    Path dir;

    private String lookup(String q) {
        Workspace ws = new Workspace(dir, false);
        ClassIndex ix = ws.index(Duration.ZERO);
        return Lookup.run(ix, ws, q, false, Style.CLI);
    }

    @Test
    void inheritedOverloadsAreListedWithTheirClass() throws Exception {
        Workspace ws = new Workspace(dir, false);
        Resolver rs = new Resolver(ws.index(Duration.ZERO));
        Resolver.MemberMatch mm = rs.findMember(rs.ref("java.io.BufferedWriter"), "write");
        List<String> owners = mm.methods().stream().map(m -> m.owner().ref.simpleName() + m.erased()).toList();
        assertTrue(owners.contains("Writer[String]"), owners.toString());
        assertTrue(owners.contains("BufferedWriter[String, int, int]"), owners.toString());
        // overridden methods appear once, in the subclass
        assertEquals(1, owners.stream().filter(o -> o.endsWith("[String, int, int]")).count());
    }

    @Test
    void aMemberInheritedFromOneClassNamesThatClassOnce() {
        String out = lookup("ArrayList.stream");
        String declared = "Declared in java.util.Collection (inherited by java.util.ArrayList)";
        assertEquals(1, out.split(Pattern.quote(declared), -1).length - 1, out);
    }

    @Test
    void overloadsInheritedFromSeveralClassesNameEachClass() {
        // BufferedWriter.write: 5 overloads from BufferedWriter and Writer (more than 5 would be listed without code)
        String out = lookup("BufferedWriter.write");
        assertTrue(out.contains("Declared in java.io.Writer (inherited by java.io.BufferedWriter)"), out);
    }

    @Test
    void exactCaseReadingWinsOverANestedTypeWithTheSameNameIgnoringCase() {
        // Map.entry(K, V) is a method; Map.Entry is a nested interface
        String out = lookup("Map.entry");
        assertTrue(out.startsWith("Method java.util.Map.entry"), out);
        assertTrue(lookup("Map.Entry").startsWith("public interface Map.Entry<K, V>"), lookup("Map.Entry"));
    }

    @Test
    void desktopClassesDoNotWinOverCollections() {
        assertTrue(lookup("List").startsWith("public interface List<E>"), lookup("List"));
    }

    @Test
    void enumValueOfStringIsNotShownWithTheCodeOfValueOfInt() {
        assumeTrue(JdkContainer.get().srcZip() != null, "needs src.zip");
        String out = lookup("RoundingMode.valueOf(String)");
        assertTrue(out.contains("not present in the source"), out);
        assertTrue(!out.contains("switch"), out);
    }

    @Test
    void jdkMembersNewerThanTheProjectTargetAreMarked() throws Exception {
        assumeTrue(JdkApi.get().available() && JdkApi.get().current() >= 21, "needs ct.sym");
        TestBuilds.buildForJava(dir, 17);
        Workspace ws = new Workspace(dir, false);
        Resolver rs = new Resolver(ws.index(Duration.ofSeconds(30)), ws.modules());
        Resolver.MemberMatch reversed = rs.findMember(rs.ref("java.util.List"), "reversed");
        assertTrue(rs.methodLine(reversed.methods().get(0)).contains("Java 21+: NOT available in Java 17"));
        Resolver.MemberMatch of = rs.findMember(rs.ref("java.util.List"), "of");
        assertTrue(!rs.methodLine(of.methods().get(0)).contains("NOT available"));
        assertEquals(21, rs.since(rs.ref("java.util.SequencedCollection")));
        // unknown target (no build): nothing is marked
        Resolver unknown = new Resolver(ws.index(Duration.ZERO));
        assertTrue(!unknown.methodLine(reversed.methods().get(0)).contains("NOT available"));
    }

    @Test
    void notFoundSaysWhenAPackageIsAbsentAltogether() {
        String out = lookup("okhttp3.OkHttpClient");
        assertTrue(out.contains("No class at all in package okhttp3"), out);
        assertTrue(!out.contains("java.lang.Object "), out);
    }
}
