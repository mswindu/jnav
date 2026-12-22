package dev.jnav.mavenext;

import org.apache.maven.AbstractMavenLifecycleParticipant;
import org.apache.maven.MavenExecutionException;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.project.DefaultDependencyResolutionRequest;
import org.apache.maven.project.DependencyResolutionException;
import org.apache.maven.project.DependencyResolutionResult;
import org.apache.maven.project.MavenProject;
import org.apache.maven.project.ProjectDependenciesResolver;
import org.codehaus.plexus.util.xml.Xpp3Dom;
import org.eclipse.aether.RepositorySystem;
import org.eclipse.aether.artifact.Artifact;
import org.eclipse.aether.artifact.DefaultArtifact;
import org.eclipse.aether.graph.Dependency;
import org.eclipse.aether.resolution.ArtifactRequest;
import org.eclipse.aether.resolution.ArtifactResolutionException;
import org.eclipse.aether.resolution.ArtifactResult;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * jnav's Maven core extension, loaded with {@code -Dmaven.ext.class.path}. Inert unless {@code -Djnav.probe.out} names
 * a file: then it resolves the dependencies of every module of the build inside Maven and writes them there.
 *
 * <p>The modules' build plugins are dropped once the projects are read, so the {@code validate} phase jnav asks for
 * executes nothing and nothing is written into the project; the dependencies are resolved when the session ends, after
 * the build's own extensions have had their say. Dependencies on other modules of the same build are left out of the
 * resolution: Maven reads their POMs from the build itself, so their own dependencies are still there, and no module
 * has to be installed or compiled first.
 *
 * <p>The file, one record per line, fields separated by tabs:
 * <pre>
 * probe   1                                  written when the session starts: the extension was loaded
 * module  directory pom release              a module of this run; its dependencies follow. The Java release it compiles for
 *                                            as its POM says it (1.8), empty if it does not
 * dep     group artifact classifier version scope file
 * sources group artifact version file
 * error   module message                     a module whose dependencies Maven could not all resolve
 * crash   message                            this code failed (another Maven API?): jnav uses the plugin instead
 * end                                        everything was written
 * </pre>
 * Only {@code probe} means Maven failed before the projects were read (a POM, a parent, a build extension).
 * The extension is a singleton in Maven's container, and Maven runs one session per process.
 *
 * <p>Compiled for Java 8 against the API of Maven 3.6: it runs inside the user's Maven, on whatever Java that uses.
 */
public final class DependencyProbe extends AbstractMavenLifecycleParticipant {
    static final String OUT = "jnav.probe.out";

    /** Set by Maven's container, see META-INF/plexus/components.xml. */
    private ProjectDependenciesResolver resolver;
    private RepositorySystem repositorySystem;

    @Override
    public void afterSessionStart(MavenSession session) throws MavenExecutionException {
        Path out = out(session);
        if (out == null) return;
        try {
            write(out, "probe\t1\n");
        } catch (IOException e) {
            throw new MavenExecutionException("jnav: cannot write " + out + ": " + e, e);
        }
    }

    /** The projects were read and their plugins removed: the build reached the point where jnav resolves. */
    private volatile boolean projectsRead;
    /** By POM: read before the compiler plugin is dropped with the others. */
    private final Map<File, String> releases = new ConcurrentHashMap<File, String>();

    @Override
    public void afterProjectsRead(MavenSession session) {
        if (out(session) == null) return;
        // Before the lifecycle runs: the validate phase then executes no mojo (enforcer, git-commit-id, ...).
        for (MavenProject p : session.getProjects()) {
            if (p.getFile() != null) releases.put(p.getFile(), release(session, p));
            if (p.getBuild() != null && p.getBuild().getPlugins() != null) p.getBuild().getPlugins().clear();
        }
        projectsRead = true;
    }

    /**
     * Resolves at the end of the session, not in {@link #afterProjectsRead}: there jnav runs before the build's own
     * extensions, which may still change the projects (os-maven-plugin sets classifiers, others versions).
     */
    @Override
    public void afterSessionEnd(MavenSession session) throws MavenExecutionException {
        Path out = out(session);
        if (out == null || !projectsRead) return;
        List<String> errors = new ArrayList<String>();
        StringBuilder sb = new StringBuilder("probe\t1\n");
        try {
            final Set<String> modules = new HashSet<String>();
            List<MavenProject> all = session.getAllProjects() != null ? session.getAllProjects() : session.getProjects();
            for (MavenProject p : all) modules.add(gav(p.getGroupId(), p.getArtifactId(), p.getVersion()));

            Set<String> seen = new HashSet<String>();
            Map<MavenProject, List<ArtifactRequest>> sources = new LinkedHashMap<MavenProject, List<ArtifactRequest>>();
            for (MavenProject p : session.getProjects()) {
                if (p.getBasedir() != null) {
                    line(sb, "module", p.getBasedir().getAbsolutePath(), p.getFile().getAbsolutePath(), releases.get(p.getFile()));
                }
                DefaultDependencyResolutionRequest request = new DefaultDependencyResolutionRequest(p, session.getRepositorySession());
                request.setResolutionFilter((node, parents) -> {
                    Dependency d = node.getDependency();
                    if (d == null || d.getArtifact() == null) return true;
                    Artifact a = d.getArtifact();
                    return !modules.contains(gav(a.getGroupId(), a.getArtifactId(), a.getBaseVersion()));
                });
                DependencyResolutionResult result;
                ClassLoader before = enterRealm(p);
                try {
                    result = resolver.resolve(request);
                } catch (DependencyResolutionException e) {
                    // Keep what did resolve: the agent can use it, and the answer says the rest is missing.
                    String message = e.getMessage() != null ? e.getMessage() : e.toString();
                    errors.add(message);
                    line(sb, "error", p.getArtifactId(), message);
                    result = e.getResult();
                } finally {
                    Thread.currentThread().setContextClassLoader(before);
                }
                if (result == null) continue;
                for (Dependency d : result.getDependencies()) {
                    Artifact a = d.getArtifact();
                    if (a == null || a.getFile() == null) continue;
                    line(sb, "dep", a.getGroupId(), a.getArtifactId(), a.getClassifier(), a.getBaseVersion(), d.getScope(),
                            a.getFile().getAbsolutePath());
                    if (a.getClassifier().isEmpty() && "jar".equals(a.getExtension()) && !"system".equals(d.getScope())
                            && seen.add(gav(a.getGroupId(), a.getArtifactId(), a.getBaseVersion()))) {
                        Artifact s = new DefaultArtifact(a.getGroupId(), a.getArtifactId(), "sources", "jar", a.getBaseVersion());
                        List<ArtifactRequest> list = sources.get(p);
                        if (list == null) sources.put(p, list = new ArrayList<ArtifactRequest>());
                        list.add(new ArtifactRequest(s, p.getRemoteProjectRepositories(), null));
                    }
                }
            }
            for (Map.Entry<MavenProject, List<ArtifactRequest>> e : sources.entrySet()) {
                for (ArtifactResult r : resolveSources(session, e.getKey(), e.getValue())) {
                    Artifact a = r.getArtifact();
                    if (a == null || a.getFile() == null) continue;
                    line(sb, "sources", a.getGroupId(), a.getArtifactId(), a.getBaseVersion(), a.getFile().getAbsolutePath());
                }
            }
            sb.append("end\n");
            write(out, sb.toString());
        } catch (RuntimeException | LinkageError | IOException e) {
            // Most likely a Maven whose API differs from the one this was built against: jnav falls back to the
            // plugin, so Maven is not failed here.
            StringBuilder crash = new StringBuilder("probe\t1\n");
            line(crash, "crash", e.toString());
            try {
                write(out, crash.toString());
            } catch (IOException ignored) {
                // jnav sees an unfinished file from a Maven that succeeded, and falls back all the same
            }
            return;
        }
        // Maven fails as with the plugin: jnav tells "could not resolve" from a clean run by the exit code.
        if (!errors.isEmpty()) throw new MavenExecutionException(join(errors), (Throwable) null);
    }

    /** With the active profiles and the parents applied. Empty if they do not say it: then jnav reads the POMs. */
    private static String release(MavenSession session, MavenProject p) {
        try {
            Xpp3Dom configuration = p.getGoalConfiguration("org.apache.maven.plugins", "maven-compiler-plugin", "default-compile", "compile");
            for (String name : new String[] {"release", "target", "source"}) {
                Xpp3Dom child = configuration == null ? null : configuration.getChild(name);
                String value = child == null ? null : child.getValue();
                if (value == null || value.trim().isEmpty()) value = session.getUserProperties().getProperty("maven.compiler." + name);
                if (value == null || value.trim().isEmpty()) value = p.getProperties().getProperty("maven.compiler." + name);
                if (value != null && !value.trim().isEmpty() && !value.contains("${")) return value.trim();
            }
        } catch (RuntimeException | LinkageError e) {
            // another Maven API: the dependencies matter more
        }
        return "";
    }

    /**
     * Makes the project's class realm current, as Maven does when it runs the project's mojos: wagons that come from
     * the project's build extensions (s3://, artifactregistry://) are looked up there. Returns the loader to restore.
     */
    private static ClassLoader enterRealm(MavenProject p) {
        ClassLoader before = Thread.currentThread().getContextClassLoader();
        if (p.getClassRealm() != null) Thread.currentThread().setContextClassLoader(p.getClassRealm());
        return before;
    }

    /** Sources jars that exist: a missing one is normal and not an error. */
    private Collection<ArtifactResult> resolveSources(MavenSession session, MavenProject p, Collection<ArtifactRequest> requests) {
        if (requests.isEmpty()) return Collections.emptyList();
        ClassLoader before = enterRealm(p);
        try {
            return repositorySystem.resolveArtifacts(session.getRepositorySession(), requests);
        } catch (ArtifactResolutionException e) {
            return e.getResults();
        } finally {
            Thread.currentThread().setContextClassLoader(before);
        }
    }

    private static Path out(MavenSession session) {
        String v = session.getUserProperties().getProperty(OUT);
        if (v == null) v = System.getProperty(OUT);
        return v == null || v.trim().isEmpty() ? null : Paths.get(v.trim());
    }

    private static String gav(String group, String artifact, String version) {
        return group + ":" + artifact + ":" + version;
    }

    private static void line(StringBuilder sb, String... fields) {
        for (int i = 0; i < fields.length; i++) {
            if (i > 0) sb.append('\t');
            String f = fields[i] == null ? "" : fields[i];
            sb.append(f.replace('\t', ' ').replace('\r', ' ').replace('\n', ' '));
        }
        sb.append('\n');
    }

    private static String join(List<String> parts) {
        StringBuilder sb = new StringBuilder();
        for (String p : parts) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(p);
        }
        return sb.toString();
    }

    /** Whole or not at all: jnav may read the file while Maven is still running only if Maven was killed. */
    private static void write(Path out, String text) throws IOException {
        Path tmp = out.resolveSibling(out.getFileName() + ".tmp");
        Files.write(tmp, text.getBytes(StandardCharsets.UTF_8));
        try {
            Files.move(tmp, out, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmp, out, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
