package org.idempiere.cli.service;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.idempiere.cli.model.DevConfig;

import java.io.Closeable;
import java.io.IOException;
import java.nio.file.FileSystems;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardWatchEventKinds;
import java.nio.file.WatchEvent;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Watches local core source modules and local source plugins for edits to {@code src/},
 * {@code META-INF/}, and {@code OSGI-INF/}, debounces bursts (such as multi-file AI agent edits),
 * triggers targeted headless compilation, and reloads the affected bundle via the OSGi console.
 */
@ApplicationScoped
public class BundleWatchService {

    private static final long DEBOUNCE_MS = 800;

    @Inject
    DevConfigService devConfigService;

    @Inject
    OsgiManifestReader manifestReader;

    @Inject
    BundleBuildService bundleBuildService;

    @Inject
    OsgiConsoleClient osgiConsoleClient;

    @Inject
    WatchStateService watchStateService;

    public record WatchedBundle(String symbolicName, Path bundleDir, boolean coreModule) {
    }

    /**
     * Starts a daemon file-watcher for all local source bundles in {@code config}.
     */
    public Closeable startWatching(
            DevConfig config,
            DevConfigService.ResolvedRuntime runtime,
            String consoleHost,
            int consolePort,
            Process equinoxProcess
    ) throws IOException {
        List<WatchedBundle> targets = collectWatchedBundles(config, runtime);
        if (targets.isEmpty()) {
            return () -> {
            };
        }

        WatchService watchService = FileSystems.getDefault().newWatchService();
        Map<WatchKey, WatchedBundle> keyToBundle = new LinkedHashMap<>();
        Map<WatchKey, Path> keyToDir = new LinkedHashMap<>();

        for (WatchedBundle target : targets) {
            for (Path srcDir : DevConfigService.resolveSourceDirs(target.bundleDir())) {
                registerSubtreeIfExists(watchService, srcDir, target, keyToBundle, keyToDir);
            }
            registerSubtreeIfExists(watchService, target.bundleDir().resolve("META-INF"), target, keyToBundle, keyToDir);
            registerSubtreeIfExists(watchService, target.bundleDir().resolve("OSGI-INF"), target, keyToBundle, keyToDir);
        }

        watchStateService.writeActive(
                config,
                consoleHost,
                consolePort,
                targets.stream().map(WatchedBundle::symbolicName).toList());

        AtomicBoolean running = new AtomicBoolean(true);
        Thread watcherThread = new Thread(() -> runLoop(
                config, watchService, keyToBundle, keyToDir, runtime.idempiereRoot(), consoleHost, consolePort,
                equinoxProcess, running), "idempiere-dev-watcher");
        watcherThread.setDaemon(true);
        watcherThread.start();

        System.out.println("[idp watch] Watching " + targets.size() + " bundle(s) across "
                + keyToDir.size() + " director(y/ies) for live compile + OSGi reload.");

        return () -> {
            running.set(false);
            watchStateService.clear(config);
            try {
                watchService.close();
            } catch (IOException ignored) {
                // ignore
            }
        };
    }

    public List<WatchedBundle> collectWatchedBundles(DevConfig config, DevConfigService.ResolvedRuntime runtime) {
        List<WatchedBundle> result = new ArrayList<>();
        for (Path coreDir : devConfigService.discoverCoreRuntimeModules(runtime)) {
            manifestReader.read(coreDir).ifPresent(meta ->
                    result.add(new WatchedBundle(meta.symbolicName(), coreDir, true)));
        }
        for (DevConfig.PluginEntry plugin : config.getPlugins()) {
            if (!plugin.isLocalPath()) {
                continue;
            }
            Path dir = config.resolvePath(plugin.getPath());
            if (dir != null && Files.isDirectory(dir)) {
                manifestReader.read(dir).ifPresent(meta ->
                        result.add(new WatchedBundle(meta.symbolicName(), dir, false)));
            }
        }
        return result;
    }

    private void runLoop(
            DevConfig config,
            WatchService watchService,
            Map<WatchKey, WatchedBundle> keyToBundle,
            Map<WatchKey, Path> keyToDir,
            Path idempiereRoot,
            String consoleHost,
            int consolePort,
            Process equinoxProcess,
            AtomicBoolean running
    ) {
        Set<WatchedBundle> pending = new LinkedHashSet<>();
        long lastChangeAt = 0;

        while (running.get() && (equinoxProcess == null || equinoxProcess.isAlive())) {
            try {
                WatchKey key = watchService.poll(250, TimeUnit.MILLISECONDS);
                if (key != null) {
                    WatchedBundle bundle = keyToBundle.get(key);
                    Path watchedDir = keyToDir.get(key);
                    for (WatchEvent<?> event : key.pollEvents()) {
                        WatchEvent.Kind<?> kind = event.kind();
                        if (kind == StandardWatchEventKinds.OVERFLOW) {
                            continue;
                        }
                        Path name = (Path) event.context();
                        if (name == null || isIgnoredFile(name.toString())) {
                            continue;
                        }
                        if (bundle != null && watchedDir != null) {
                            Path child = watchedDir.resolve(name);
                            if (kind == StandardWatchEventKinds.ENTRY_CREATE && Files.isDirectory(child)) {
                                registerSubtreeIfExists(watchService, child, bundle, keyToBundle, keyToDir);
                            }
                            pending.add(bundle);
                            lastChangeAt = System.currentTimeMillis();
                        }
                    }
                    if (!key.reset()) {
                        keyToBundle.remove(key);
                        keyToDir.remove(key);
                    }
                }
                if (!pending.isEmpty() && (System.currentTimeMillis() - lastChangeAt) >= DEBOUNCE_MS) {
                    List<WatchedBundle> batch = new ArrayList<>(pending);
                    pending.clear();
                    handleChangedBundles(config, batch, idempiereRoot, consoleHost, consolePort);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception e) {
                if (!running.get()) {
                    break;
                }
                System.err.println("[idp watch] Watcher error: " + e.getMessage());
            }
        }
    }

    private void handleChangedBundles(
            DevConfig config,
            List<WatchedBundle> changed,
            Path idempiereRoot,
            String consoleHost,
            int consolePort
    ) {
        List<WatchedBundle> coreBundles = changed.stream().filter(WatchedBundle::coreModule).toList();
        List<Path> coreDirs = coreBundles.stream().map(WatchedBundle::bundleDir).toList();
        List<WatchedBundle> external = changed.stream().filter(b -> !b.coreModule()).toList();
        List<WatchedBundle> compiled = new ArrayList<>();

        if (!coreDirs.isEmpty()) {
            for (WatchedBundle cb : coreBundles) {
                watchStateService.updateBundleState(config, cb.symbolicName(), "BUILDING", "Compiling core module...");
            }
            System.out.println("\n[idp watch] Change detected in core module(s); compiling...");
            if (bundleBuildService.buildCoreModules(idempiereRoot, coreDirs)) {
                compiled.addAll(coreBundles);
            } else {
                for (WatchedBundle cb : coreBundles) {
                    watchStateService.updateBundleState(config, cb.symbolicName(), "FAILED", "Core module compilation failed");
                }
                System.err.println("[idp watch] Core module compilation failed; skipping OSGi reload.");
            }
        }

        for (WatchedBundle ext : external) {
            watchStateService.updateBundleState(config, ext.symbolicName(), "BUILDING", "Compiling plugin...");
            System.out.println("\n[idp watch] Change detected in " + ext.symbolicName() + "; compiling...");
            if (bundleBuildService.buildExternalPlugin(ext.bundleDir(), idempiereRoot)) {
                compiled.add(ext);
            } else {
                watchStateService.updateBundleState(config, ext.symbolicName(), "FAILED", "Plugin compilation failed");
                System.err.println("[idp watch] Compilation failed for " + ext.symbolicName() + "; skipping OSGi reload.");
            }
        }

        if (compiled.isEmpty() || consolePort <= 0) {
            return;
        }
        if (!osgiConsoleClient.isReachable(consoleHost, consolePort)) {
            for (WatchedBundle b : compiled) {
                watchStateService.updateBundleState(config, b.symbolicName(), "SUCCESS", "Compiled (OSGi console offline)");
            }
            System.err.println("[idp watch] OSGi console not reachable on " + consoleHost + ":" + consolePort);
            return;
        }

        for (WatchedBundle bundle : compiled) {
            try {
                List<OsgiConsoleClient.BundleStatus> matches = osgiConsoleClient
                        .listBundles(consoleHost, consolePort, bundle.symbolicName())
                        .stream()
                        .filter(b -> b.name().equals(bundle.symbolicName())
                                || b.name().startsWith(bundle.symbolicName() + "_"))
                        .toList();
                if (matches.isEmpty()) {
                    watchStateService.updateBundleState(config, bundle.symbolicName(), "FAILED", "Bundle not installed in Equinox");
                    System.out.println("[idp watch] Bundle not found in Equinox: " + bundle.symbolicName());
                    continue;
                }
                OsgiConsoleClient.BundleStatus target = matches.get(0);
                int id = target.id();
                boolean wasActive = "ACTIVE".equalsIgnoreCase(target.state());
                osgiConsoleClient.updateAndRefresh(consoleHost, consolePort, id, wasActive, true);
                List<OsgiConsoleClient.BundleStatus> after = osgiConsoleClient
                        .listBundles(consoleHost, consolePort, bundle.symbolicName())
                        .stream()
                        .filter(b -> b.id() == id)
                        .toList();
                String state = after.isEmpty() ? "UNKNOWN" : after.get(0).state();
                String buildStatus = "INSTALLED".equalsIgnoreCase(state) ? "FAILED" : "SUCCESS";
                watchStateService.updateBundleState(
                        config, bundle.symbolicName(), buildStatus, "Compiled & reloaded (id=" + id + ") -> [" + state + "]");
                System.out.println("[idp watch] Reloaded " + bundle.symbolicName() + " (id=" + id + ") -> [" + state + "]");
            } catch (Exception e) {
                watchStateService.updateBundleState(config, bundle.symbolicName(), "FAILED", "Reload error: " + e.getMessage());
                System.err.println("[idp watch] Failed to reload " + bundle.symbolicName() + ": " + e.getMessage());
            }
        }
    }

    private void registerSubtreeIfExists(
            WatchService watchService,
            Path root,
            WatchedBundle target,
            Map<WatchKey, WatchedBundle> keyToBundle,
            Map<WatchKey, Path> keyToDir
    ) {
        if (!Files.isDirectory(root)) {
            return;
        }
        try {
            Files.walkFileTree(root, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                    WatchKey key = dir.register(
                            watchService,
                            StandardWatchEventKinds.ENTRY_CREATE,
                            StandardWatchEventKinds.ENTRY_MODIFY,
                            StandardWatchEventKinds.ENTRY_DELETE);
                    keyToBundle.put(key, target);
                    keyToDir.put(key, dir);
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            System.err.println("[idp watch] Warning: Could not register watcher for " + root + ": " + e.getMessage());
        }
    }

    public static boolean isIgnoredFile(String fileName) {
        if (fileName == null || fileName.isBlank()) {
            return true;
        }
        return fileName.startsWith(".")
                || fileName.endsWith("~")
                || fileName.endsWith(".swp")
                || fileName.endsWith(".tmp")
                || fileName.endsWith(".class");
    }
}
