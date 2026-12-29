package org.idempiere.cli.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class OsgiManifestReaderTest {

    private final OsgiManifestReader reader = new OsgiManifestReader();

    @Test
    void testSplitOsgiHeaderRespectsQuotes() {
        String header = "com.google.gson;version=\"[2.9.0,3.0.0)\", javax.servlet;version=\"[4.0.0,5.0.0)\", "
                + "org.example.pkg;uses:=\"a.b,c.d\";version=\"1.0.0\"";
        List<String> clauses = OsgiManifestReader.splitOsgiHeader(header);
        assertEquals(3, clauses.size());
        assertTrue(clauses.get(0).startsWith("com.google.gson"));
        assertTrue(clauses.get(1).startsWith("javax.servlet"));
        assertTrue(clauses.get(2).contains("uses:=\"a.b,c.d\""));
    }

    @Test
    void testReadDirectoryManifest(@TempDir Path tempDir) throws IOException {
        Path metaInf = tempDir.resolve("META-INF");
        Files.createDirectories(metaInf);
        Files.writeString(metaInf.resolve("MANIFEST.MF"), """
                Manifest-Version: 1.0
                Bundle-ManifestVersion: 2
                Bundle-SymbolicName: com.trekglobal.idempiere.rest.api;singleton:=true
                Bundle-Version: 1.0.0.qualifier
                Require-Bundle: org.adempiere.base;bundle-version="[12.0.0,15.0.0)",
                 com.google.gson;bundle-version="2.9.0"
                Import-Package: javax.servlet;version="[4.0.0,5.0.0)",
                 org.osgi.framework;version="1.3.0"
                Export-Package: com.trekglobal.idempiere.rest.api;uses:="org.osgi.framework,javax.servlet",
                 com.trekglobal.idempiere.rest.api.v1
                Bundle-ClassPath: .,
                 lib/java-jwt.jar,
                 lib/jwks-rsa.jar
                """, StandardCharsets.UTF_8);

        Optional<OsgiManifestReader.BundleMetadata> metaOpt = reader.read(tempDir);
        assertTrue(metaOpt.isPresent());
        OsgiManifestReader.BundleMetadata meta = metaOpt.get();

        assertEquals("com.trekglobal.idempiere.rest.api", meta.symbolicName());
        assertEquals("1.0.0.qualifier", meta.version());
        assertFalse(meta.fragment());
        assertFalse(meta.sourceBundle());
        assertTrue(meta.directory());
        assertEquals(List.of("org.adempiere.base", "com.google.gson"), meta.requireBundles());
        assertEquals(List.of("javax.servlet", "org.osgi.framework"), meta.importPackages());
        assertEquals(List.of("com.trekglobal.idempiere.rest.api", "com.trekglobal.idempiere.rest.api.v1"),
                meta.exportPackages());
        assertEquals(List.of(".", "lib/java-jwt.jar", "lib/jwks-rsa.jar"), meta.bundleClassPath());
    }

    @Test
    void testReadJarWithUnderscoreSymbolicNameAndSourceBundle(@TempDir Path tempDir) throws IOException {
        Path specJar = createJarWithManifest(tempDir.resolve("geronimo_1.0.1.jar"), """
                Manifest-Version: 1.0
                Bundle-SymbolicName: org.apache.geronimo.specs.geronimo-j2ee-management_1.1_spec
                Bundle-Version: 1.0.1
                """);
        OsgiManifestReader.BundleMetadata specMeta = reader.read(specJar).orElseThrow();
        assertEquals("org.apache.geronimo.specs.geronimo-j2ee-management_1.1_spec", specMeta.symbolicName());
        assertEquals("1.0.1", specMeta.version());
        assertFalse(specMeta.sourceBundle());

        Path sourceJar = createJarWithManifest(tempDir.resolve("cglib.source_3.3.0.jar"), """
                Manifest-Version: 1.0
                Bundle-SymbolicName: org.apache.servicemix.bundles.cglib.source
                Bundle-Version: 3.3.0.1
                Eclipse-SourceBundle: org.apache.servicemix.bundles.cglib;version="3.3.0.1"
                """);
        OsgiManifestReader.BundleMetadata srcMeta = reader.read(sourceJar).orElseThrow();
        assertTrue(srcMeta.sourceBundle());
        assertEquals("org.apache.servicemix.bundles.cglib", srcMeta.sourceTargetSymbolicName());

        Path fragmentJar = createJarWithManifest(tempDir.resolve("frag_1.0.0.jar"), """
                Manifest-Version: 1.0
                Bundle-SymbolicName: org.example.fragment
                Bundle-Version: 1.0.0
                Fragment-Host: org.adempiere.base
                """);
        OsgiManifestReader.BundleMetadata fragMeta = reader.read(fragmentJar).orElseThrow();
        assertTrue(fragMeta.fragment());
    }

    static Path createJarWithManifest(Path jarPath, String manifestText) throws IOException {
        Files.createDirectories(jarPath.getParent());
        try (OutputStream fos = Files.newOutputStream(jarPath);
             JarOutputStream jos = new JarOutputStream(fos)) {
            jos.putNextEntry(new JarEntry("META-INF/MANIFEST.MF"));
            jos.write(manifestText.getBytes(StandardCharsets.UTF_8));
            jos.closeEntry();
        }
        return jarPath;
    }
}
