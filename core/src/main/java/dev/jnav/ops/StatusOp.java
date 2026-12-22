package dev.jnav.ops;

import dev.jnav.Main;
import dev.jnav.build.Artifact;
import dev.jnav.build.BuildRoot;
import dev.jnav.build.MavenSetup;
import dev.jnav.config.Trust;
import dev.jnav.index.ClassIndex;
import dev.jnav.index.JdkApi;
import dev.jnav.index.JdkContainer;
import dev.jnav.util.Dirs;
import dev.jnav.util.Log;
import dev.jnav.workspace.Modules;
import dev.jnav.workspace.Workspace;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

/** Coverage report for the user: builds, their state, JDK, cache. */
public final class StatusOp {
    private StatusOp() {}

    public static String run(Workspace ws, ClassIndex ix) {
        StringBuilder sb = new StringBuilder();
        sb.append("jnav ").append(Main.VERSION).append('\n');
        sb.append("Directory: ").append(ws.dir()).append('\n');
        Modules modules = ws.modules();
        if (modules.narrowed()) {
            sb.append("Answers here are for ").append(modules.chosenNames()).append(": its versions of libraries and its Java release")
                    .append(modules.releases() == null ? "" : ", " + modules.releases()).append('\n');
        }
        if (ws.builds().isEmpty()) sb.append("Builds: none found\n");
        else sb.append("Builds:\n");
        for (Workspace.BuildState b : ws.builds()) {
            sb.append("- ").append(b.name).append(" (").append(b.root.label()).append(", ").append(b.root.dir()).append("): ")
                    .append(b.status.name().toLowerCase());
            if (b.stale) sb.append(", outdated list");
            sb.append('\n');
            if (b.result != null && b.result.artifacts() != null) {
                List<Artifact> as = b.result.artifacts();
                List<String> absent = ws.absentJars(b).stream().map(Artifact::coords).toList();
                long withSources = as.stream().filter(a -> a.sources() != null).count();
                sb.append("    jars: ").append(as.size() - absent.size()).append(", with sources from the build: ").append(withSources)
                        .append(", resolved: ").append(Instant.ofEpochMilli(b.result.timestamp())).append('\n');
                String releases = Modules.of(b).releases();
                sb.append("    compiles for Java: ").append(releases == null ? "unknown (JDK API is not checked)" : releases).append('\n');
                if (!absent.isEmpty()) {
                    sb.append("    named in the build files but missing (").append(absent.size()).append("): ")
                            .append(String.join(", ", absent.subList(0, Math.min(10, absent.size()))))
                            .append(absent.size() > 10 ? ", ..." : "").append('\n');
                }
                List<String> f = b.result.failures();
                if (f != null && !f.isEmpty()) {
                    sb.append("    not resolved (").append(f.size()).append("):\n");
                    for (String s : f.subList(0, Math.min(10, f.size()))) sb.append("      ").append(s).append('\n');
                }
                if (b.result.notes() != null) {
                    for (String s : b.result.notes()) sb.append("    note: ").append(s).append('\n');
                }
            }
            if (b.message != null && !b.message.equals("not trusted")) sb.append("    ").append(b.message).append('\n');
            if (b.result != null && b.result.hint() != null && !b.stale) sb.append("    hint: ").append(b.result.hint()).append('\n');
            if (b.root.kind() == BuildRoot.Kind.MAVEN) {
                for (String line : MavenSetup.detect(b.root.dir()).describe()) sb.append("    ").append(line).append('\n');
            }
            if (b.status == Workspace.Status.UNTRUSTED) {
                sb.append("    not trusted: run `jnav init \"").append(b.root.dir()).append("\"` to allow running ").append(b.root.label()).append('\n');
            }
        }
        JdkContainer jdk = JdkContainer.get();
        sb.append("JDK: ").append(Runtime.version()).append(" at ").append(System.getProperty("java.home"))
                .append(", src.zip: ").append(jdk.srcZip() != null ? "yes" : "no (JDK classes are decompiled)")
                .append(", ct.sym: ").append(JdkApi.get().available() ? "yes" : "no (JDK API of older releases is not checked)")
                .append('\n');
        sb.append("Index: ").append(ix.size()).append(" classes from ").append(ix.containers().size() - 1).append(" jars and the JDK\n");
        sb.append("Cache: ").append(Dirs.cacheDir()).append('\n');
        sb.append("Trusted directories (").append(Trust.file()).append("):\n");
        List<Path> trusted = Trust.list();
        if (trusted.isEmpty()) sb.append("  none\n");
        for (Path p : trusted) {
            sb.append("  ").append(p).append('\n');
            String reason = Trust.tooBroad(p);
            if (reason != null) {
                sb.append("    warning: ").append(reason).append(", so every project in it may run its build code; to remove it: jnav untrust ")
                        .append(Trust.quoted(p)).append('\n');
            }
        }
        sb.append("Log: ").append(Log.file()).append('\n');
        String note = ws.incompleteNote();
        if (note != null) sb.append('\n').append(note).append('\n');
        return sb.toString();
    }
}
