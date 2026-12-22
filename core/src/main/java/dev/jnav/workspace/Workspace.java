package dev.jnav.workspace;

import dev.jnav.build.Artifact;
import dev.jnav.build.BuildDiscovery;
import dev.jnav.build.BuildInputs;
import dev.jnav.build.BuildRoot;
import dev.jnav.build.ClasspathCache;
import dev.jnav.build.GradleResolver;
import dev.jnav.build.MavenResolver;
import dev.jnav.build.ResolvedBuild;
import dev.jnav.config.Trust;
import dev.jnav.index.ClassIndex;
import dev.jnav.index.Container;
import dev.jnav.index.JarContainer;
import dev.jnav.index.JdkApi;
import dev.jnav.index.JdkContainer;
import dev.jnav.util.Log;
import dev.jnav.util.NetworkPaths;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

/**
 * All builds under a start directory and the class index built from their dependencies.
 * Dependency resolution runs in the background; queries use whatever is ready and say what is missing.
 */
public final class Workspace {
    public enum Status { PENDING, RESOLVING, READY, UNTRUSTED, FAILED }

    /** Build files and jars are checked for changes at most this often (a cheap hash and a few stats). */
    static final long RECHECK_MS = 2_000;
    /**
     * Looking for new builds takes at most this part of the time: a millisecond for a project, but many seconds for a
     * home directory.
     */
    private static final int DISCOVERY_SHARE = 20;
    /** A search that took longer is not repeated, each would hold a call: new builds there need a restart of the server. */
    private static final long MAX_DISCOVERY_MS = 5_000;
    private static final long RETRY_FAILED_MS = 120_000;
    /** {@link #awaitAll}: how soon the start of a build tool is noticed. */
    private static final long AWAIT_POLL_MS = 300;

    /** Runs Gradle or Maven for a build. Tests replace it: they must not run real build tools. */
    interface ToolRunner {
        ResolvedBuild run(BuildRoot root, String key, Path workDir) throws IOException;
    }

    static final ToolRunner BUILD_TOOLS = (root, key, work) -> root.kind() == BuildRoot.Kind.GRADLE
            ? GradleResolver.resolve(root, key, work)
            : MavenResolver.resolve(root, key, work);

    public static final class BuildState {
        public final BuildRoot root;
        public final String name;
        public volatile Status status = Status.PENDING;
        public volatile ResolvedBuild result;
        public volatile String key;
        public volatile String message;
        /** The last part of {@link #message} when the build tool failed: what the user can do; null if unknown. */
        public volatile String advice;
        public volatile boolean stale;
        public volatile long startedAt;
        /** When the cache entry for the key last changed, as seen by the last resolution (0: there was none). */
        volatile long seenEntry;
        /** Re-resolving because the build files changed: calls wait for it, as for the first resolution. */
        public volatile boolean refreshing;
        /**
         * Calls wait until this resolution is in the index (a build without a list yet, or a refresh). Cleared only
         * after the index is rebuilt: the status turns READY before that, and an index without the build would make
         * "not found" look definitive.
         */
        volatile boolean awaited = true;
        /** A resolution is queued or running; cleared with {@link #awaited}, so a new one cannot lose its flags. */
        volatile boolean queued = true;

        BuildState(BuildRoot root, String name) {
            this.root = root;
            this.name = name;
        }

        public boolean hasResult() {
            return result != null && result.usable();
        }

        /** The resolution is over and its list, if any, is in the index. */
        public boolean settled() {
            return !awaited;
        }
    }

    /**
     * The index with what it was built from, replaced as a whole: a "not found" from an index without a jar must not be
     * given without the note that the jar is absent.
     *
     * @param lists  the list of each build (null: none)
     * @param absent {@link ResolvedBuild#absentJars} of each build that has some: their classes are not in the index
     */
    private record Indexed(ClassIndex index, Map<BuildState, ResolvedBuild> lists, Map<BuildState, List<Artifact>> absent) {
        List<Artifact> absentOf(BuildState b) {
            return absent.getOrDefault(b, List.of());
        }
    }

    private final Path start;
    /** Replaced as a whole when builds appear or disappear: read it once per use. */
    private volatile List<BuildState> builds;
    /** Those of {@link #builds} that the last search did not find: kept, but their build files are not looked at. */
    private volatile List<BuildState> missing = List.of();
    private final boolean verbose;
    private final ExecutorService exec = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "jnav-resolver");
        t.setDaemon(true);
        return t;
    });
    private final Object settled = new Object();
    private volatile ProjectClasses projectClasses;
    private volatile long nextSourceScan;
    private volatile boolean started;
    private volatile long lastCheck;
    private volatile long nextDiscovery;
    /** Lists with gaps resolved before this time are not taken from the cache, see {@link #retryIncompleteLists}. */
    private volatile long completeSince;
    private final ReentrantLock checking = new ReentrantLock();
    private final ToolRunner tools;
    /** Null until the first index. */
    private volatile Indexed indexed;
    private volatile long nextLookAway;
    /** How many times the index was built (tests). */
    private final AtomicInteger indexBuilds = new AtomicInteger();

    public Workspace(Path start, boolean verbose) {
        this(start, verbose, BUILD_TOOLS);
    }

    Workspace(Path start, boolean verbose, ToolRunner tools) {
        this.start = start.toAbsolutePath().normalize();
        this.verbose = verbose;
        this.tools = tools;
        this.builds = List.copyOf(discover(List.of()));
    }

    /** The builds below (or around) the start directory now; those already known keep their state and list. */
    private List<BuildState> discover(List<BuildState> known) {
        long t0 = System.currentTimeMillis();
        Map<BuildRoot, BuildState> byRoot = new HashMap<>();
        for (BuildState b : known) byRoot.put(b.root, b);
        List<BuildState> found = new ArrayList<>();
        for (BuildRoot r : BuildDiscovery.discover(start)) {
            BuildState b = byRoot.get(r);
            found.add(b != null ? b : new BuildState(r, displayName(r)));
        }
        long end = System.currentTimeMillis();
        nextDiscovery = end - t0 > MAX_DISCOVERY_MS ? Long.MAX_VALUE : end + DISCOVERY_SHARE * (end - t0);
        return found;
    }

    private String displayName(BuildRoot r) {
        Path d = r.dir();
        if (d.startsWith(start)) {
            Path rel = start.relativize(d);
            String s = rel.toString().replace('\\', '/');
            if (!s.isEmpty()) return s;
        }
        Path fn = d.getFileName();
        return fn != null ? fn.toString() : d.toString();
    }

    public Path dir() {
        return start;
    }

    public List<BuildState> builds() {
        return builds;
    }

    /** Starts background resolution of all builds (once). */
    public void start() {
        if (started) return; // without the monitor: an index build may hold it
        synchronized (this) {
            if (started) return;
            started = true;
            lastCheck = System.currentTimeMillis();
            exec.submit(this::resolveAll);
        }
    }

    /**
     * First resolution of all builds. What needs no build tool (a list from the cache, an untrusted build) is settled
     * for every build first and indexed once: each index build scans the sources and jars of all builds, so one per
     * build is N² work in a folder of many repositories (16 s for 40 builds). Builds that need Gradle or Maven get a
     * task each afterwards, as at a re-check; they wait as PENDING until then.
     */
    private void resolveAll() {
        long t0 = System.nanoTime();
        List<BuildState> builds = this.builds; // those added meanwhile have a task of their own
        List<BuildState> settledHere = new ArrayList<>();
        try {
            for (BuildState b : builds) {
                // also for builds left to a build tool: "N s so far" and the retry delays count from the start
                b.startedAt = System.currentTimeMillis();
                try {
                    if (settleWithoutTool(b)) settledHere.add(b);
                } catch (Throwable e) {
                    failed(b, e);
                    settledHere.add(b);
                }
            }
        } finally {
            long t1 = System.nanoTime();
            try {
                rebuildIndex();
            } catch (Throwable e) {
                Log.error("cannot build the index of " + start, e); // a task's exception is otherwise lost in its Future
            } finally {
                for (BuildState b : settledHere) settle(b);
                Log.info("start: " + settledHere.size() + " of " + builds.size() + " builds without a build tool in "
                        + (t1 - t0) / 1_000_000 + " ms, index in " + (System.nanoTime() - t1) / 1_000_000 + " ms");
                for (BuildState b : builds) {
                    if (!settledHere.contains(b)) exec.submit(() -> resolve(b));
                }
            }
        }
    }

    /**
     * Index of JDK and resolved dependencies. Waits up to {@code maxWait} for builds without a list and for builds
     * whose build files changed, until their list is in the index; background retries keep serving the current list.
     */
    public ClassIndex index(Duration maxWait) {
        long deadline = System.currentTimeMillis() + maxWait.toMillis();
        start();
        recheckIfChanged();
        synchronized (settled) {
            while (waiting() && System.currentTimeMillis() < deadline) {
                try {
                    settled.wait(Math.max(1, Math.min(1000, deadline - System.currentTimeMillis())));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        return currentIndex();
    }

    private ClassIndex currentIndex() {
        if (indexed == null) buildFirstIndex();
        return indexed.index;
    }

    /**
     * Waits until every build is settled, however long its build tool runs (each run has its own timeout), and calls
     * {@code onChange} after a build starts its tool and after it settles. Calls may repeat without a change.
     */
    public ClassIndex awaitAll(Runnable onChange) {
        start();
        while (true) {
            boolean waiting = waiting(); // before onChange: what settles meanwhile is reported by the next round
            onChange.run();
            if (!waiting) return currentIndex(); // not index(): it would run failed builds again
            synchronized (settled) {
                try {
                    if (waiting()) settled.wait(AWAIT_POLL_MS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return currentIndex();
                }
            }
        }
    }

    /**
     * Runs the build tool again for lists with gaps resolved before now, instead of serving them from the cache until
     * they are old enough: the user may have just turned on the VPN. Call before {@link #start}.
     */
    public void retryIncompleteLists() {
        completeSince = System.currentTimeMillis();
    }

    /** Calls that found no index wait for one build of it, not one each. */
    private synchronized void buildFirstIndex() {
        if (indexed == null) rebuildIndex();
    }

    /** A build without a list yet, or with changed build files, is being resolved and not in the index yet. */
    private boolean waiting() {
        for (BuildState b : builds) {
            if (b.awaited) return true;
        }
        return false;
    }

    /** Resolves one build: from the cache if it can, else with Gradle or Maven. */
    private void resolve(BuildState b) {
        if (!builds.contains(b)) return; // deleted while it was queued
        try {
            b.status = Status.RESOLVING;
            b.startedAt = System.currentTimeMillis();
            if (!settleWithoutTool(b)) {
                runTool(b);
                if (start.startsWith(b.root.dir()) && !start.equals(b.root.dir())) lookForBuildsAgain();
            }
        } catch (Throwable e) {
            failed(b, e);
        } finally {
            try {
                if (indexOutdated()) rebuildIndex();
            } catch (Throwable e) {
                Log.error("cannot build the index of " + start, e);
            } finally {
                settle(b);
            }
        }
    }

    /**
     * The new list may show that the start directory is no module of the build, as its files made it look. Before the build
     * is settled: the calls that wait for it then wait for the right one.
     */
    private void lookForBuildsAgain() {
        checking.lock();
        try {
            replaceBuilds(discover(builds), System.currentTimeMillis());
        } finally {
            checking.unlock();
        }
    }

    /**
     * Settles the build from the cache, or as untrusted (with its last list if any); false if Gradle or Maven must run.
     * Never takes the cache lock: another process may hold it for minutes while its build tool runs.
     */
    private boolean settleWithoutTool(BuildState b) {
        String key = BuildInputs.key(b.root);
        b.key = key;
        b.seenEntry = ClasspathCache.stamp(key);
        ResolvedBuild cached = ClasspathCache.load(key, b.root);
        boolean trusted = Trust.isTrusted(b.root.dir());
        if (cached != null && (!trusted || !retried(cached))) {
            ClasspathCache.remember(b.root, cached);
            ready(b, cached, false, null);
            return true;
        }
        if (trusted) return false;
        ResolvedBuild last = ClasspathCache.loadLast(b.root);
        if (last != null) {
            ready(b, last, true, "build files changed since the last resolution, and the directory is not trusted to run " + b.root.label());
        } else {
            b.status = Status.UNTRUSTED;
            b.message = "not trusted";
        }
        return true;
    }

    private boolean retried(ResolvedBuild cached) {
        return cached.partial() && cached.timestamp() < completeSince;
    }

    private void runTool(BuildState b) throws Exception {
        String key = b.key;
        if (verbose) {
            System.err.println("jnav: resolving dependencies of " + b.name + " with " + b.root.label()
                    + " (the first run can take several minutes)...");
        }
        ResolvedBuild res = ClasspathCache.withLock(key, () -> {
            ResolvedBuild again = ClasspathCache.load(key, b.root);
            if (again != null && !retried(again)) {
                ClasspathCache.remember(b.root, again); // another copy of the build resolved it meanwhile
                return again;
            }
            Path work = ClasspathCache.workDir(key);
            ResolvedBuild r = tools.run(b.root, key, work);
            if (r.usable()) ClasspathCache.store(b.root, r);
            return r;
        });
        if (res.usable()) {
            b.advice = null;
            ready(b, res, false, null);
        } else {
            b.advice = res.hint();
            String reason = b.root.label() + " failed: " + res.error() + (res.hint() != null ? ". " + res.hint() : "");
            ResolvedBuild last = ClasspathCache.loadLast(b.root);
            if (last != null) {
                ready(b, last, true, reason);
            } else {
                b.result = null;
                b.message = reason;
                b.status = Status.FAILED;
            }
        }
    }

    private void failed(BuildState b, Throwable e) {
        Log.error("resolution failed for " + b.root.dir(), e);
        b.advice = null;
        b.message = e instanceof IOException ? b.root.label() + " failed: " + e.getMessage() : "internal error: " + e;
        if (!b.hasResult()) {
            ResolvedBuild last = ClasspathCache.loadLast(b.root);
            if (last != null) b.result = last;
        }
        // A list kept from before (e.g. mvn is not on the agent's PATH) is outdated: say so, and retry later.
        b.stale = b.hasResult();
        b.status = b.hasResult() ? Status.READY : Status.FAILED;
    }

    /** The resolution is over and its list (if any) is in the index: calls waiting for it may go on. */
    private void settle(BuildState b) {
        b.refreshing = false;
        b.awaited = false;
        b.queued = false;
        synchronized (settled) {
            settled.notifyAll();
        }
    }

    /**
     * Whether a build's list differs from the one the index was built from. A resolution that ends with the same list
     * object (untrusted or failed without a list, or a failure that keeps the current list) skips the rebuild; the
     * project's own classes are then rescanned only for an answer that does not find a class ({@link #rescanSources}).
     * A list read again from the cache is a new object and rebuilds.
     */
    private boolean indexOutdated() {
        if (indexed == null) return true;
        Map<BuildState, ResolvedBuild> in = indexed.lists;
        List<BuildState> builds = this.builds;
        if (!in.keySet().equals(Set.copyOf(builds))) return true;
        for (BuildState b : builds) {
            if (b.result != in.get(b)) return true;
        }
        return false;
    }

    private void ready(BuildState b, ResolvedBuild r, boolean stale, String why) {
        b.result = r;
        b.stale = stale;
        b.message = why;
        b.status = Status.READY;
        Log.info("build " + b.root.dir() + ": " + r.artifacts().size() + " jars" + (stale ? " (stale: " + why + ")" : ""));
    }

    /** Classes of the project's own modules (source files), never treated as dependencies. */
    public ProjectClasses projectClasses() {
        ProjectClasses pc = projectClasses;
        if (pc == null) {
            synchronized (this) {
                if (projectClasses == null) scanSources(builds);
                pc = projectClasses;
            }
        }
        return pc;
    }

    /**
     * Looks again for the project's source files, for an answer that a class does not exist: one that was written or generated
     * since the index was built is not a missing dependency. Like {@link #discover}, takes a small part of the time at most.
     */
    public void rescanSources() {
        if (System.currentTimeMillis() < nextSourceScan) return;
        nextSourceScan = Long.MAX_VALUE; // calls at the same time go on with the last scan
        scanSources(builds);
    }

    private void scanSources(List<BuildState> builds) {
        long t0 = System.currentTimeMillis();
        projectClasses = ProjectClasses.scan(roots(builds));
        long end = System.currentTimeMillis();
        nextSourceScan = end - t0 > MAX_DISCOVERY_MS ? Long.MAX_VALUE : end + Math.max(RECHECK_MS, DISCOVERY_SHARE * (end - t0));
    }

    /**
     * Builds of their own inside the project (samples, tools) and those it includes, also from outside: their dependencies
     * are not in the index, and "not found" says nothing about them. One inside another is left out: an answer for that one
     * names it. A build without a list of its projects is unresolved or outdated, and the answer says so.
     */
    public List<Path> notSearched() {
        rescanSources();
        ProjectClasses own = projectClasses();
        Set<Path> found = new TreeSet<>();
        List<BuildState> builds = this.builds;
        for (BuildState b : builds) {
            ResolvedBuild r = b.result;
            if (r == null || r.projects() == null) continue;
            Path root = b.root.dir();
            for (String build : r.includedBuilds()) found.add(includedBuild(root, build));
            Set<Path> searched = new HashSet<>();
            for (String project : r.projects()) searched.add(root.resolve(project).normalize());
            for (Path folder : own.buildFolders(root)) {
                if (!searched.contains(folder)) found.add(folder);
            }
        }
        for (BuildState b : builds) found.remove(b.root.dir());
        Set<Path> outer = new HashSet<>(found);
        // an answer for the build around this project cannot name what only this project has
        outer.removeIf(dir -> builds.stream().anyMatch(b -> b.root.dir().startsWith(dir)));
        List<Path> out = new ArrayList<>();
        for (Path build : found) if (!isBelowOne(build, outer)) out.add(build);
        return out;
    }

    /** The build tool may have named the folder as seen from the target of a link that leads to the root. */
    private static Path includedBuild(Path root, String build) {
        Path folder = root.resolve(build).normalize();
        if (NetworkPaths.isDirectory(folder)) return folder;
        try {
            return root.toRealPath().resolve(build).normalize();
        } catch (IOException e) {
            return folder;
        }
    }

    private static boolean isBelowOne(Path dir, Set<Path> dirs) {
        for (Path d = dir.getParent(); d != null; d = d.getParent()) if (dirs.contains(d)) return true;
        return false;
    }

    private static List<BuildRoot> roots(List<BuildState> builds) {
        List<BuildRoot> out = new ArrayList<>();
        for (BuildState b : builds) out.add(b.root);
        return out;
    }

    /** Tests: the next call checks the builds at once. */
    void forgetLastCheck() {
        lastCheck = 0;
        nextDiscovery = 0;
        nextSourceScan = 0;
    }

    int indexBuilds() {
        return indexBuilds.get();
    }

    private synchronized void rebuildIndex() {
        indexBuilds.incrementAndGet();
        List<BuildState> builds = this.builds;
        scanSources(builds);
        List<Container> cs = new ArrayList<>();
        cs.add(JdkContainer.get());
        // A jar container is shared with other workspaces of the process: the builds using it are kept in this index.
        Map<Container, List<Container.Use>> uses = new LinkedHashMap<>();
        Map<BuildState, ResolvedBuild> lists = new HashMap<>();
        Map<BuildState, List<Artifact>> absentByBuild = new HashMap<>();
        Map<Container, Set<String>> ownClasses = new HashMap<>();
        // One file is one jar in a workspace, whatever coordinates its builds give it (a system-scope jar declared
        // differently in two modules): the first build's coordinates win, no "Also in" or "different versions" for it.
        Map<Path, JarContainer> byFile = new HashMap<>();
        for (BuildState b : builds) {
            ResolvedBuild r = b.result;
            lists.put(b, r);
            if (r == null || r.artifacts() == null) continue;
            List<Artifact> absent = r.absentJars(b.root.dir());
            if (!absent.isEmpty()) absentByBuild.put(b, absent);
            for (Artifact a : r.artifacts()) {
                if (absent.contains(a)) continue;
                // The build's own modules may come from ~/.m2 as jars older than their sources: they are project code.
                if (projectClasses.isModule(b.root.dir(), a.coords())) continue;
                Path file = Path.of(a.jar()).toAbsolutePath().normalize();
                Path sources = a.sources() == null ? null : Path.of(a.sources());
                JarContainer c = byFile.get(file);
                if (c == null) {
                    c = JarContainer.of(file, a.coords(), sources);
                    byFile.put(file, c);
                } else {
                    c.addSources(sources); // another build of the file may know where its sources are
                }
                List<Container.Use> us = uses.get(c);
                if (us == null) {
                    us = new ArrayList<>();
                    uses.put(c, us);
                    cs.add(c);
                }
                if (a.file()) ownClasses.computeIfAbsent(c, k -> new HashSet<>()).addAll(ownClasses(b, c));
                us.add(new Container.Use(b.root.dir().toString(), b.name, a.rank(), a.scope() == null ? "?" : a.scope()));
            }
        }
        indexed = new Indexed(ClassIndex.build(cs, uses, ownClasses), lists, absentByBuild);
    }

    /**
     * Classes of the jar whose sources are in the main code of the build: a jar the build makes of its own code (a fat jar) may
     * be older than the sources, and questions about project code are answered with the source file. Not classes of tests: a
     * stub there with the name of a library class must not hide the library.
     */
    private Set<String> ownClasses(BuildState b, Container jar) {
        Set<String> own = new HashSet<>();
        for (String internal : jar.classNames()) {
            if (projectClasses.isMainClass(b.root.dir(), internal.replaceFirst("\\$.*", "").replace('/', '.'))) own.add(internal);
        }
        return own;
    }

    /** Jars the build names by file that were not there when the index was built, see {@link ResolvedBuild#absentJars}. */
    public List<Artifact> absentJars(BuildState b) {
        Indexed ix = indexed;
        return ix == null ? List.of() : ix.absentOf(b);
    }

    /** The {@link #absentJars} that make answers incomplete: the code an agent writes may use them. */
    public List<String> missingJars(BuildState b) {
        return absentJars(b).stream().filter(Artifact::onClasspath).map(Artifact::coords).toList();
    }

    /**
     * Finds builds that were added (a repository cloned into the folder) or deleted since the last check.
     * Re-resolves builds whose build files changed (calls then wait for the new list), that became
     * trusted, whose failure is old enough to retry, or whose partial list is old enough to retry
     * (in the background). Re-reads jars that changed on disk.
     */
    private void recheckIfChanged() {
        // One checker at a time, and not this object's monitor: an index build holds that for seconds, and the
        // calls arriving meanwhile must not all wait for it. A call that finds a check running goes on without one.
        if (!checking.tryLock()) return;
        try {
            recheck();
        } finally {
            checking.unlock();
        }
    }

    private void recheck() {
        long now = System.currentTimeMillis();
        if (now - lastCheck < RECHECK_MS) return;
        lastCheck = now;
        boolean outdated = now >= nextDiscovery && updateBuilds(now);
        for (BuildState b : builds) {
            // by the flag, not the status: the status is final before the previous resolution has cleared its flags
            if (b.queued || missing.contains(b)) continue;
            boolean again;
            boolean wait = false;
            if (b.status == Status.UNTRUSTED) {
                again = Trust.isTrusted(b.root.dir()) || newSharedList(b);
            } else if (b.status == Status.FAILED) {
                again = now - b.startedAt > RETRY_FAILED_MS;
            } else if (!BuildInputs.key(b.root).equals(b.key)) {
                again = wait = true;
            } else if (b.stale) {
                if (Trust.isTrusted(b.root.dir())) {
                    again = wait = now - b.startedAt > RETRY_FAILED_MS;
                } else {
                    // calls go on with the outdated list meanwhile: the resolver may be busy with another build's tool
                    again = newSharedList(b);
                }
            } else {
                again = b.result != null && b.result.partial() && now - b.result.timestamp() > ClasspathCache.PARTIAL_TTL_MS
                        && now - b.startedAt > ClasspathCache.PARTIAL_TTL_MS;
            }
            if (again) {
                b.refreshing = wait;
                // as before: calls wait for a build without a list (just trusted, retry after a failure) or for a refresh
                b.awaited = wait || !b.hasResult();
                b.queued = true;
                b.status = Status.RESOLVING;
                b.startedAt = now;
                exec.submit(() -> resolve(b));
            }
        }
        // a computer that does not answer holds up the call that looks there
        boolean lookAway = now >= nextLookAway;
        if (lookAway) nextLookAway = now + RETRY_FAILED_MS;
        for (BuildState b : builds) {
            if (!missing.contains(b) && aJarAppeared(b, lookAway)) {
                Log.info("a missing jar of " + b.root.dir() + " exists now");
                outdated = true;
            }
        }
        ClassIndex ix = indexed == null ? null : indexed.index;
        if (ix != null) {
            for (Container c : ix.containers()) {
                if (c instanceof JarContainer j && j.refreshIfChanged()) {
                    Log.info("jar changed on disk, re-reading: " + j.jar());
                    outdated = true;
                } else if (!ix.isCurrent(c)) {
                    Log.info("jar re-read by another workspace, rebuilding the index: " + c.label());
                    outdated = true;
                }
            }
        }
        if (outdated) rebuildIndex();
    }

    /** {@code lookAway}: also for jars on other computers. */
    private boolean aJarAppeared(BuildState b, boolean lookAway) {
        Path root = b.root.dir();
        List<Artifact> absent = absentJars(b);
        if (!lookAway) absent = absent.stream().filter(a -> !NetworkPaths.leadsAway(Path.of(a.jar()), root)).toList();
        return ResolvedBuild.absent(absent, root).size() < absent.size();
    }

    /**
     * Resolves builds that appeared, calls wait for them as at the start, and drops those that are gone.
     * True if the index has classes of dropped builds.
     */
    private boolean updateBuilds(long now) {
        List<BuildState> before = builds;
        List<BuildState> found = discover(before);
        List<BuildState> lost = new ArrayList<>(before);
        lost.removeAll(found);
        // Missed once is not deleted yet: git checkout and some editors delete a build file and write it again. Without the
        // root's build file every module looks like a build, and the build tool would run in each.
        lost.removeIf(b -> missing.contains(b) && gone(b, found));
        missing = List.copyOf(lost);
        found.removeIf(f -> !before.contains(f) && lost.stream().anyMatch(b -> f.root.dir().startsWith(b.root.dir())));
        found.addAll(lost);
        found.sort(Comparator.comparing(b -> b.root.dir().toString()));
        replaceBuilds(found, now);
        return !found.containsAll(before);
    }

    private void replaceBuilds(List<BuildState> found, long now) {
        List<BuildState> before = builds;
        if (found.equals(before)) return;

        Log.info("builds of " + start + " changed: " + before.size() + " before, " + found.size() + " now");
        builds = List.copyOf(found);
        for (BuildState b : found) {
            if (before.contains(b)) continue;
            b.startedAt = now;
            exec.submit(() -> resolve(b));
        }
    }

    /** Deleted, or another build took its place; not when its folder cannot be read (a network share that is away). */
    private static boolean gone(BuildState b, List<BuildState> found) {
        Path dir = b.root.dir();
        return BuildDiscovery.hasNoBuildFiles(dir)
                || found.stream().anyMatch(f -> dir.startsWith(f.root.dir()) || f.root.dir().startsWith(dir));
    }

    /**
     * Whether another copy of this untrusted build (a git worktree, a clone with the same build files) stored a list
     * since this build last looked: it can be served without running anything here.
     */
    private static boolean newSharedList(BuildState b) {
        // b.key: the build files did not change since (a change is handled before), so no new key is computed
        String key = b.key;
        if (key == null) return false;
        long stamp = ClasspathCache.stamp(key);
        return stamp != 0 && stamp != b.seenEntry;
    }

    /** Java release of each build whose release is known, by build name. */
    public Map<String, Integer> javaReleases() {
        Map<String, Integer> out = new LinkedHashMap<>();
        for (BuildState b : builds) {
            ResolvedBuild r = b.result;
            if (r != null && r.javaRelease() != null) out.put(b.name, r.javaRelease());
        }
        return out;
    }

    /** Lowest Java release the builds compile for, or null if unknown. */
    public Integer javaRelease() {
        Integer min = null;
        for (BuildState b : builds) {
            ResolvedBuild r = b.result;
            if (r != null && r.javaRelease() != null && (min == null || r.javaRelease() < min)) min = r.javaRelease();
        }
        return min;
    }

    /** The build whose directory contains the file (the innermost one), or null. */
    public BuildState buildOf(Path file) {
        Path f = file.isAbsolute() ? file.normalize() : start.resolve(file).normalize();
        BuildState best = null;
        for (BuildState b : builds) {
            if (f.startsWith(b.root.dir()) && (best == null || b.root.dir().getNameCount() > best.root.dir().getNameCount())) best = b;
        }
        return best;
    }

    private void resultNotes(BuildState b, List<String> notes) {
        if (b.stale) notes.add(b.name + ": using an outdated dependency list (" + b.message + ")");
        if (b.result != null && b.result.partial()) {
            notes.add(b.name + ": " + b.result.failures().size() + " configuration(s) or module(s) could not be resolved, e.g. "
                    + b.result.failures().get(0) + ". If a repository was unavailable, this is retried automatically "
                    + "after " + ClasspathCache.PARTIAL_TTL_MS / 60_000 + " min; `jnav cache clean` retries at once");
        }
        List<String> jars = missingJars(b);
        if (!jars.isEmpty()) {
            notes.add(b.name + ": the build names jars that were not found, so their classes are missing here: "
                    + String.join(", ", jars.subList(0, Math.min(3, jars.size()))) + (jars.size() > 3 ? " and " + (jars.size() - 3) + " more" : "")
                    + ". If the build creates them, build the project and repeat the call");
        }
        if (!b.stale && b.result != null && b.result.hint() != null) notes.add(b.name + ": " + b.result.hint());
    }

    /** Like {@link #incompleteNote()} for an answer from this index, which a build settled meanwhile may have replaced. */
    public String incompleteNote(ClassIndex used) {
        String note = incompleteNote();
        if (note != null || indexed != null && used == indexed.index) return note;
        return "Note: results may be incomplete:\n- the dependencies changed during this call; repeat it";
    }

    /** Human-readable reasons why search results may be incomplete, or null if coverage is complete. */
    public String incompleteNote() {
        List<String> notes = new ArrayList<>();
        if (builds.isEmpty()) {
            notes.add("no Gradle or Maven build found in " + start
                    + "; only JDK classes were searched (pass project_dir with the project path)");
        }
        long now = System.currentTimeMillis();
        for (BuildState b : missing) {
            notes.add(b.name + ": the last search for builds did not find it (deleted, replaced, or its folder cannot be read "
                    + "now); this answer still uses its dependencies");
        }
        for (BuildState b : builds) {
            // awaited: index() gave up waiting before the list reached the index, whatever the status says
            Status status = b.awaited ? Status.RESOLVING : b.status;
            switch (status) {
                case PENDING, RESOLVING -> {
                    long secs = b.startedAt == 0 ? 0 : (now - b.startedAt) / 1000;
                    if (!b.hasResult() || b.awaited && !b.refreshing) {
                        notes.add(b.name + ": dependencies are still being resolved by " + b.root.label()
                                + " (" + secs + " s so far); repeat the call in a minute");
                    } else if (b.refreshing) {
                        notes.add(b.name + ": the build files changed and " + b.root.label() + " is resolving the new dependency list ("
                                + secs + " s so far). This answer uses the PREVIOUS list: a dependency just added may be missing, "
                                + "one just removed may still be shown. Repeat the call in a minute");
                    } else {
                        resultNotes(b, notes); // a background retry: the current list keeps its own warnings
                    }
                }
                case UNTRUSTED -> notes.add(b.name + ": dependencies are not resolved because jnav is not allowed to run "
                        + b.root.label() + " there. Ask the user to run in a terminal: jnav init \"" + b.root.dir() + "\"");
                case FAILED -> notes.add(b.name + ": " + b.message);
                case READY -> resultNotes(b, notes);
                default -> { }
            }
        }
        ClassIndex ix = indexed == null ? null : indexed.index;
        for (Container c : ix == null ? List.<Container>of() : ix.containers()) {
            // Not current: another workspace re-read the jar, this index still has the old list (until the next check).
            // Only a current index shares the jar's snapshot, so only then is broken() about this index.
            if (!ix.isCurrent(c)) notes.add(c.label() + ": the jar changed on disk and is being re-read; repeat the call");
            else if (c.broken()) notes.add("unreadable jar skipped: " + c.label());
        }
        Integer release = javaRelease();
        int jdk = Runtime.version().feature();
        if (release != null && release > jdk) {
            notes.add("the project compiles for Java " + release + ", but jnav runs on JDK " + jdk
                    + ": JDK classes and methods added after Java " + jdk + " are missing. Ask the user to set JNAV_JAVA_HOME to a JDK "
                    + release + " or newer");
        }
        if (release != null && release < jdk && !JdkApi.get().available()) {
            notes.add("jnav runs on a Java runtime without lib/ct.sym (a JRE?): JDK methods newer than Java " + release
                    + " (the project's release) are NOT marked. Ask the user to set JNAV_JAVA_HOME to a full JDK");
        }
        return notes.isEmpty() ? null : "Note: results may be incomplete:\n- " + String.join("\n- ", notes);
    }
}
