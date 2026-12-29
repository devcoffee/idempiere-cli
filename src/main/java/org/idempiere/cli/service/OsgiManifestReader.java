package org.idempiere.cli.service;

import jakarta.enterprise.context.ApplicationScoped;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.Manifest;

/**
 * Reads OSGi bundle metadata from {@code META-INF/MANIFEST.MF} inside either a JAR archive
 * or an exploded/source bundle directory.
 *
 * <p>Uses {@link java.util.jar.Manifest} rather than filename heuristics so bundle symbolic names
 * containing underscores (for example {@code org.apache.geronimo.specs.geronimo-j2ee-management_1.1_spec})
 * and quoted OSGi version ranges (for example {@code version="[2.9.0,3.0.0)"}) are parsed accurately.
 */
@ApplicationScoped
public class OsgiManifestReader {

    public record BundleMetadata(
            String symbolicName,
            String version,
            boolean fragment,
            String fragmentHost,
            boolean sourceBundle,
            String sourceTargetSymbolicName,
            List<String> bundleClassPath,
            List<String> requireBundles,
            List<String> importPackages,
            List<String> exportPackages,
            Path location,
            boolean directory
    ) {
    }

    /**
     * Reads bundle metadata from a JAR file or an exploded bundle directory.
     */
    public Optional<BundleMetadata> read(Path bundlePath) {
        if (bundlePath == null || !Files.exists(bundlePath)) {
            return Optional.empty();
        }
        try {
            if (Files.isDirectory(bundlePath)) {
                return readFromDirectory(bundlePath);
            }
            if (Files.isRegularFile(bundlePath) && bundlePath.getFileName().toString().endsWith(".jar")) {
                return readFromJar(bundlePath);
            }
        } catch (IOException ignored) {
            return Optional.empty();
        }
        return Optional.empty();
    }

    private Optional<BundleMetadata> readFromDirectory(Path dir) throws IOException {
        Path manifestPath = dir.resolve("META-INF/MANIFEST.MF");
        if (!Files.isRegularFile(manifestPath)) {
            return Optional.empty();
        }
        try (InputStream in = Files.newInputStream(manifestPath)) {
            Manifest manifest = new Manifest(in);
            return parseManifest(manifest, dir.toAbsolutePath().normalize(), true);
        }
    }

    private Optional<BundleMetadata> readFromJar(Path jarPath) throws IOException {
        try (JarFile jarFile = new JarFile(jarPath.toFile())) {
            Manifest manifest = jarFile.getManifest();
            if (manifest == null) {
                JarEntry entry = jarFile.getJarEntry("META-INF/MANIFEST.MF");
                if (entry == null) {
                    return Optional.empty();
                }
                try (InputStream in = jarFile.getInputStream(entry)) {
                    manifest = new Manifest(in);
                }
            }
            return parseManifest(manifest, jarPath.toAbsolutePath().normalize(), false);
        }
    }

    private Optional<BundleMetadata> parseManifest(Manifest manifest, Path location, boolean directory) {
        Attributes attrs = manifest.getMainAttributes();
        String rawBsn = attrs.getValue("Bundle-SymbolicName");
        if (rawBsn == null || rawBsn.isBlank()) {
            return Optional.empty();
        }
        String symbolicName = stripParameters(rawBsn);
        String version = attrs.getValue("Bundle-Version");
        if (version == null || version.isBlank()) {
            version = "0.0.0";
        } else {
            version = version.trim();
        }

        String rawFragmentHost = attrs.getValue("Fragment-Host");
        boolean fragment = rawFragmentHost != null && !rawFragmentHost.isBlank();
        String fragmentHost = fragment ? stripParameters(rawFragmentHost) : null;
        String rawSource = attrs.getValue("Eclipse-SourceBundle");
        boolean sourceBundle = rawSource != null && !rawSource.isBlank();
        String sourceTarget = sourceBundle ? stripParameters(rawSource) : null;

        List<String> bundleClassPath = extractClauseNames(attrs.getValue("Bundle-ClassPath"));
        List<String> requireBundles = extractClauseNames(attrs.getValue("Require-Bundle"));
        List<String> importPackages = extractClauseNames(attrs.getValue("Import-Package"));
        List<String> exportPackages = extractClauseNames(attrs.getValue("Export-Package"));

        return Optional.of(new BundleMetadata(
                symbolicName,
                version,
                fragment,
                fragmentHost,
                sourceBundle,
                sourceTarget,
                bundleClassPath,
                requireBundles,
                importPackages,
                exportPackages,
                location,
                directory
        ));
    }

    /**
     * Splits a comma-separated OSGi manifest header while respecting double-quoted attributes
     * (such as {@code version="[2.9.0,3.0.0)"} or {@code uses:="a,b,c"}).
     */
    public static List<String> splitOsgiHeader(String headerValue) {
        List<String> clauses = new ArrayList<>();
        if (headerValue == null || headerValue.isBlank()) {
            return clauses;
        }
        StringBuilder current = new StringBuilder();
        boolean inQuotes = false;
        for (int i = 0; i < headerValue.length(); i++) {
            char c = headerValue.charAt(i);
            if (c == '"') {
                inQuotes = !inQuotes;
                current.append(c);
            } else if (c == ',' && !inQuotes) {
                String token = current.toString().trim();
                if (!token.isEmpty()) {
                    clauses.add(token);
                }
                current.setLength(0);
            } else {
                current.append(c);
            }
        }
        String tail = current.toString().trim();
        if (!tail.isEmpty()) {
            clauses.add(tail);
        }
        return clauses;
    }

    private static List<String> extractClauseNames(String headerValue) {
        List<String> names = new ArrayList<>();
        for (String clause : splitOsgiHeader(headerValue)) {
            // A single clause may list multiple targets separated by ';' before parameters: pkg1;pkg2;version="..."
            for (String part : clause.split(";")) {
                String trimmed = part.trim();
                if (trimmed.isEmpty() || trimmed.contains("=") || trimmed.contains(":=")) {
                    break;
                }
                names.add(trimmed);
            }
        }
        return names;
    }

    private static String stripParameters(String clause) {
        int idx = clause.indexOf(';');
        return (idx >= 0 ? clause.substring(0, idx) : clause).trim();
    }
}
