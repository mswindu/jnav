package dev.jnav.mavenext;

import org.apache.maven.AbstractMavenLifecycleParticipant;
import org.apache.maven.MavenExecutionException;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.project.DefaultDependencyResolutionRequest;
import org.apache.maven.project.DependencyResolutionException;
import org.apache.maven.project.DependencyResolutionResult;
import org.apache.maven.project.MavenProject;
import org.apache.maven.project.ProjectDependenciesResolver;
import org.eclipse.aether.RepositorySystem;
import org.eclipse.aether.artifact.Artifact;
import org.eclipse.aether.artifact.DefaultArtifact;
import org.eclipse.aether.graph.Dependency;
import org.eclipse.aether.resolution.ArtifactRequest;
import org.eclipse.aether.resolution.ArtifactResolutionException;
import org.eclipse.aether.resolution.ArtifactResult;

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

/**
 * jnav's Maven core extension, loaded with {@code -Dmaven.ext.class.path}. Inert unless {@code -Djnav.probe.out} names
 * a file: then it resolves the dependencies of every module of the build inside Maven and writes them there.
 *
 * <p>The modules' build plugins are dropped before anything runs, so the {@code validate} phase jnav asks for executes
 * nothing and nothing is written into the project. Dependencies on other modules of the same build are left out of
 * the resolution: Maven reads their POMs from the build itself, so their own dependencies are still there, and no
 * module has to be installed or compiled first.
 *
 * <p>The file, one record per line, fields separated by tabs:
 * <pre>
 * probe   1                                  written when the session starts: the extension was loaded
 * dep     group artifact classifier version scope file
 * sources group artifact version file
 * error   module message                     a module whose dependencies Maven could not all resolve
 * crash   message                            this code failed (another Maven API?): jnav uses the plugin instead
 * end                                        everything was written
 * </pre>
 * Only {@code probe} means Maven failed before the projects were read (a POM, a parent, a build extension).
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

    @Override
    public void afterProjectsRead(MavenSession session) throws MavenExecutionException {
        Path out = out(session);
        if (out == null) return;
        List<String> errors = new ArrayList<String>();
        StringBuilder sb = new StringBuilder("probe\t1\n");
        try {
            List<MavenProject> projects = session.getProjects();
            for (MavenProject p : projects) {
                if (p.getBuild() != null && p.getBuild().getPlugins() != null) p.getBuild().getPlugins().clear();
            }
            final Set<String> modules = new HashSet<String>();
            for (MavenProject p : projects) modules.add(gav(p.getGroupId(), p.getArtifactId(), p.getVersion()));

            Map<String, ArtifactRequest> sources = new LinkedHashMap<String, ArtifactRequest>();
            for (MavenProject p : projects) {
                DefaultDependencyResolutionRequest request = new DefaultDependencyResolutionRequest(p, session.getRepositorySession());
                request.setResolutionFilter((node, parents) -> {
                    Dependency d = node.getDependency();
                    if (d == null || d.getArtifact() == null) return true;
                    Artifact a = d.getArtifact();
                    return !modules.contains(gav(a.getGroupId(), a.getArtifactId(), a.getBaseVersion()));
                });
                DependencyResolutionResult result;
                try {
                    result = resolver.resolve(request);
                } catch (DependencyResolutionException e) {
                    // Keep what did resolve: the agent can use it, and the answer says the rest is missing.
                    String message = e.getMessage() != null ? e.getMessage() : e.toString();
                    errors.add(message);
                    line(sb, "error", p.getArtifactId(), message);
                    result = e.getResult();
                }
                if (result == null) continue;
                for (Dependency d : result.getDependencies()) {
                    Artifact a = d.getArtifact();
                    if (a == null || a.getFile() == null) continue;
                    line(sb, "dep", a.getGroupId(), a.getArtifactId(), a.getClassifier(), a.getBaseVersion(), d.getScope(),
                            a.getFile().getAbsolutePath());
                    String key = gav(a.getGroupId(), a.getArtifactId(), a.getBaseVersion());
                    if (a.getClassifier().isEmpty() && "jar".equals(a.getExtension()) && !"system".equals(d.getScope())
                            && !sources.containsKey(key)) {
                        Artifact s = new DefaultArtifact(a.getGroupId(), a.getArtifactId(), "sources", "jar", a.getBaseVersion());
                        sources.put(key, new ArtifactRequest(s, p.getRemoteProjectRepositories(), null));
                    }
                }
            }
            for (ArtifactResult r : resolveSources(session, sources.values())) {
                Artifact a = r.getArtifact();
                if (a == null || a.getFile() == null) continue;
                line(sb, "sources", a.getGroupId(), a.getArtifactId(), a.getBaseVersion(), a.getFile().getAbsolutePath());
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
                // jnav sees no answer and falls back all the same
            }
            return;
        }
        // Maven fails as with the plugin: jnav tells "could not resolve" from a clean run by the exit code.
        if (!errors.isEmpty()) throw new MavenExecutionException(join(errors), (Throwable) null);
    }

    /** Sources jars that exist: a missing one is normal and not an error. */
    private Collection<ArtifactResult> resolveSources(MavenSession session, Collection<ArtifactRequest> requests) {
        if (requests.isEmpty()) return Collections.emptyList();
        try {
            return repositorySystem.resolveArtifacts(session.getRepositorySession(), requests);
        } catch (ArtifactResolutionException e) {
            return e.getResults();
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
