package org.idempiere.cli.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NamedNodeMap;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.representer.Representer;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * Git-friendly 2Pack bridge supporting XML ({@code PackOut.xml}), YAML ({@code PackOut.yaml}),
 * and JSON ({@code PackOut.json}) descriptors as produced by iDempiere's PIPO2 serializers.
 *
 * <p>Normalizes volatile audit fields/timestamps for clean Git diffs, rebuilds valid iDempiere
 * 2Pack ZIP archives, diffs two 2Packs, and applies 2Packs via iDempiere REST API.
 */
@ApplicationScoped
public class PackService {

    private static final Set<String> VOLATILE_FIELDS = Set.of(
            "Created",
            "Updated",
            "CreatedBy",
            "UpdatedBy",
            "CreatedDate",
            "UpdateDate",
            "AD_Package_Exp_ID",
            "AD_Package_Exp_Detail_ID"
    );

    private static final List<String> PRIORITY_KEYS = List.of("package", "records", "_type", "_subtype", "_value");
    private static final List<String> TRAILING_KEYS = List.of("_children");

    private static final Pattern PACKOUT_DESCRIPTOR = Pattern.compile("^([^/]+)/dict/PackOut\\.(xml|yaml|yml|json)$");
    private static final List<String> DESCRIPTOR_FILENAMES = List.of(
            "PackOut.yaml", "PackOut.yml", "PackOut.json", "PackOut.xml");

    @Inject
    RestAuthService restAuthService;

    private final ObjectMapper mapper = new ObjectMapper();
    private final ObjectMapper prettyMapper = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

    public enum PackFormat {
        XML("xml", "PackOut.xml"),
        YAML("yaml", "PackOut.yaml"),
        JSON("json", "PackOut.json");

        private final String extension;
        private final String fileName;

        PackFormat(String extension, String fileName) {
            this.extension = extension;
            this.fileName = fileName;
        }

        public String extension() {
            return extension;
        }

        public String fileName() {
            return fileName;
        }

        public static PackFormat fromFileName(String name) {
            String lower = name.toLowerCase(Locale.ROOT);
            if (lower.endsWith(".yaml") || lower.endsWith(".yml")) {
                return YAML;
            }
            if (lower.endsWith(".json")) {
                return JSON;
            }
            return XML;
        }
    }

    public record PackMetadata(
            String packageName,
            String version,
            String clientAttribute,
            String targetClientId,
            String descriptorEntry,
            PackFormat format
    ) {
    }

    public record NormalizeResult(
            PackMetadata metadata,
            Path outputDir,
            Path normalizedDescriptorPath,
            int extractedFiles
    ) {
    }

    public record ApplyResult(
            int recordId,
            String archiveName,
            String targetClientId,
            boolean isError,
            String summary
    ) {
    }

    private record LoadedDescriptor(
            String rawContent,
            String packageName,
            String descriptorEntry,
            PackFormat format
    ) {
    }

    /**
     * Extracts and normalizes a 2Pack archive (or raw {@code PackOut.xml|yaml|json}) into a
     * deterministic, Git-friendly directory layout ({@code <outputDir>/dict/PackOut.<ext>}).
     */
    public NormalizeResult normalize(Path inputPath, Path outputDir) throws IOException {
        Path normalizedInput = inputPath.toAbsolutePath().normalize();
        if (!Files.exists(normalizedInput)) {
            throw new IOException("Input 2Pack not found: " + normalizedInput);
        }

        Path targetDir = outputDir.toAbsolutePath().normalize();
        Files.createDirectories(targetDir);

        int extractedCount = 0;
        LoadedDescriptor loaded = loadDescriptor(normalizedInput);

        // Extract auxiliary files safely when input is a .zip
        if (Files.isRegularFile(normalizedInput) && normalizedInput.getFileName().toString().endsWith(".zip")) {
            try (ZipFile zip = new ZipFile(normalizedInput.toFile())) {
                Enumeration<? extends ZipEntry> entries = zip.entries();
                while (entries.hasMoreElements()) {
                    ZipEntry entry = entries.nextElement();
                    if (entry.isDirectory() || entry.getName().equals(loaded.descriptorEntry())) {
                        continue;
                    }
                    String rel = stripTopLevelPrefix(entry.getName(), loaded.packageName());
                    if (rel.isEmpty()) {
                        continue;
                    }
                    Path dest = targetDir.resolve(rel).normalize();
                    if (!dest.startsWith(targetDir)) {
                        throw new IOException("Unsafe zip entry path: " + entry.getName());
                    }
                    Files.createDirectories(dest.getParent());
                    try (InputStream in = zip.getInputStream(entry)) {
                        Files.copy(in, dest, StandardCopyOption.REPLACE_EXISTING);
                    }
                    extractedCount++;
                }
            }
        }

        PackMetadata meta = extractMetadata(loaded);
        String canonical = normalizeContent(loaded);

        Path outDescriptor = targetDir.resolve("dict").resolve(loaded.format().fileName());
        Files.createDirectories(outDescriptor.getParent());
        Files.writeString(outDescriptor, canonical, StandardCharsets.UTF_8);
        extractedCount++;

        return new NormalizeResult(meta, targetDir, outDescriptor, extractedCount);
    }

    /**
     * Builds a valid iDempiere 2Pack ZIP archive ({@code <packageName>/dict/PackOut.<ext>})
     * from a normalized 2Pack directory (supporting XML, YAML, and JSON descriptors).
     */
    public Path buildArchive(Path packDir, Path outputZip) throws IOException {
        Path normDir = packDir.toAbsolutePath().normalize();
        if (!Files.isDirectory(normDir)) {
            throw new IOException("2Pack source directory does not exist: " + normDir);
        }
        Path descriptorFile = locateDescriptorInDir(normDir);
        if (descriptorFile == null) {
            throw new IOException("Expected dict/PackOut.(yaml|json|xml) or PackOut.(yaml|json|xml) in " + normDir);
        }

        PackFormat format = PackFormat.fromFileName(descriptorFile.getFileName().toString());
        LoadedDescriptor loaded = new LoadedDescriptor(
                Files.readString(descriptorFile, StandardCharsets.UTF_8),
                normDir.getFileName().toString(),
                "dict/" + format.fileName(),
                format
        );
        PackMetadata meta = extractMetadata(loaded);
        String packageFolder = (meta.packageName() != null && !meta.packageName().isBlank())
                ? sanitizeFolderName(meta.packageName())
                : normDir.getFileName().toString();

        Path outZip = outputZip != null
                ? outputZip.toAbsolutePath().normalize()
                : normDir.getParent().resolve(packageFolder + ".zip");
        if (outZip.getParent() != null) {
            Files.createDirectories(outZip.getParent());
        }

        List<Path> files;
        try (Stream<Path> walk = Files.walk(normDir)) {
            files = walk.filter(Files::isRegularFile).sorted().toList();
        }

        try (OutputStream fos = Files.newOutputStream(outZip);
             ZipOutputStream zos = new ZipOutputStream(fos)) {
            for (Path file : files) {
                String rel = normDir.relativize(file).toString().replace('\\', '/');
                if (DESCRIPTOR_FILENAMES.contains(rel)) {
                    rel = "dict/" + rel;
                }
                String entryName = packageFolder + "/" + rel;
                ZipEntry entry = new ZipEntry(entryName);
                entry.setTime(0L);
                zos.putNextEntry(entry);
                zos.write(Files.readAllBytes(file));
                zos.closeEntry();
            }
        }
        return outZip;
    }

    /**
     * Normalizes two 2Pack inputs (ZIP, directory, or {@code PackOut.xml|yaml|json}) and returns a
     * line-level unified diff string (empty if semantically identical after normalization).
     */
    public String diff(Path left, Path right) throws IOException {
        String leftNorm = readAndNormalize(left);
        String rightNorm = readAndNormalize(right);
        if (leftNorm.equals(rightNorm)) {
            return "";
        }
        List<String> a = List.of(leftNorm.split("\n", -1));
        List<String> b = List.of(rightNorm.split("\n", -1));
        return computeUnifiedDiff(left.getFileName().toString(), right.getFileName().toString(), a, b);
    }

    /**
     * Validates a 2Pack ZIP archive (XML, YAML, or JSON) and extracts its target client and package metadata.
     */
    public PackMetadata inspectArchive(Path zipPath) throws IOException {
        Path norm = zipPath.toAbsolutePath().normalize();
        if (!Files.isRegularFile(norm)) {
            throw new IOException("2Pack archive not found: " + norm);
        }
        LoadedDescriptor loaded = loadDescriptor(norm);
        return extractMetadata(loaded);
    }

    /**
     * Applies a 2Pack archive (or normalized directory) to a running iDempiere server via REST API:
     * {@code POST /api/v1/models/AD_Package_Imp_Proc} -> upload attachment -> {@code POST /api/v1/processes/packin}.
     */
    public ApplyResult apply(
            Path inputPath,
            String baseUrl,
            String user,
            String password,
            String explicitClientId,
            String roleId,
            String orgId,
            boolean overrideDict,
            boolean logMigrationScript,
            String migrationComment,
            boolean dryRun
    ) throws IOException, InterruptedException {
        Path normInput = inputPath.toAbsolutePath().normalize();
        Path tempZip = null;
        Path archivePath;
        try {
            if (Files.isDirectory(normInput)) {
                tempZip = Files.createTempFile("idempiere-2pack-", ".zip");
                archivePath = buildArchive(normInput, tempZip);
            } else {
                archivePath = normInput;
            }

            PackMetadata meta = inspectArchive(archivePath);
            String targetClientId = (explicitClientId != null && !explicitClientId.isBlank())
                    ? explicitClientId.trim()
                    : (meta.targetClientId() != null ? meta.targetClientId() : "0");
            String archiveName = Files.isDirectory(normInput)
                    ? meta.packageName() + ".zip"
                    : archivePath.getFileName().toString();

            if (dryRun) {
                String summary = "Dry run: validated 2Pack '" + meta.packageName()
                        + "' (format=" + meta.format().extension()
                        + ", descriptor=" + meta.descriptorEntry()
                        + ", targetClientId=" + targetClientId
                        + ", baseUrl=" + baseUrl + ")";
                return new ApplyResult(0, archiveName, targetClientId, false, summary);
            }

            RestAuthService.AuthTokenResult auth = restAuthService.authenticate(new RestAuthService.AuthRequest(
                    baseUrl, user, password, targetClientId, roleId, orgId, null, "en_US"));

            HttpClient client = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(15))
                    .build();
            String base = RestAuthService.stripTrailingSlash(baseUrl);

            // Step 1: Create AD_Package_Imp_Proc record
            Map<String, Object> createPayload = new LinkedHashMap<>();
            createPayload.put("Name", archiveName);
            createPayload.put("AD_Override_Dict", overrideDict);
            JsonNode created = postJson(client, base + "/api/v1/models/AD_Package_Imp_Proc", auth.token(), createPayload);
            if (!created.has("id")) {
                throw new IOException("Failed to create AD_Package_Imp_Proc record: " + created);
            }
            int recordId = created.get("id").asInt();

            // Step 2: Upload 2Pack ZIP attachment (base64 encoded)
            String base64Zip = Base64.getEncoder().encodeToString(Files.readAllBytes(archivePath));
            Map<String, Object> attachPayload = new LinkedHashMap<>();
            attachPayload.put("name", archiveName);
            attachPayload.put("data", base64Zip);
            postJson(client, base + "/api/v1/models/AD_Package_Imp_Proc/" + recordId + "/attachments",
                    auth.token(), attachPayload);

            // Step 3: Execute PackIn process
            Map<String, Object> procPayload = new LinkedHashMap<>();
            procPayload.put("record-id", recordId);
            if (logMigrationScript) {
                procPayload.put("logMigrationScript", true);
            }
            if (migrationComment != null && !migrationComment.isBlank()) {
                procPayload.put("migrationScriptComment", migrationComment.trim());
            }
            JsonNode procResp = postJson(client, base + "/api/v1/processes/packin", auth.token(), procPayload);
            boolean isError = procResp.has("isError") && procResp.get("isError").asBoolean();
            String summary = procResp.has("summary") ? procResp.get("summary").asText() : procResp.toString();

            return new ApplyResult(recordId, archiveName, targetClientId, isError, summary);
        } finally {
            if (tempZip != null) {
                Files.deleteIfExists(tempZip);
            }
        }
    }

    /**
     * Reads and canonically normalizes the descriptor ({@code PackOut.xml|yaml|json}) from a ZIP,
     * directory, or standalone file.
     */
    public String readAndNormalize(Path input) throws IOException {
        LoadedDescriptor loaded = loadDescriptor(input.toAbsolutePath().normalize());
        return normalizeContent(loaded);
    }

    private LoadedDescriptor loadDescriptor(Path norm) throws IOException {
        if (Files.isRegularFile(norm) && norm.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".zip")) {
            try (ZipFile zip = new ZipFile(norm.toFile())) {
                ZipEntry entry = findPackOutEntry(zip);
                if (entry == null) {
                    throw new IOException("Archive does not contain <package>/dict/PackOut.(xml|yaml|json): " + norm);
                }
                String entryName = entry.getName();
                PackFormat fmt = PackFormat.fromFileName(entryName);
                return new LoadedDescriptor(readEntryString(zip, entry), extractTopLevelDir(entryName), entryName, fmt);
            }
        }
        if (Files.isDirectory(norm)) {
            Path descriptor = locateDescriptorInDir(norm);
            if (descriptor == null) {
                throw new IOException("No PackOut.(yaml|json|xml) found in directory: " + norm);
            }
            PackFormat fmt = PackFormat.fromFileName(descriptor.getFileName().toString());
            return new LoadedDescriptor(
                    Files.readString(descriptor, StandardCharsets.UTF_8),
                    norm.getFileName().toString(),
                    norm.relativize(descriptor).toString().replace('\\', '/'),
                    fmt);
        }
        String fname = norm.getFileName().toString();
        PackFormat fmt = PackFormat.fromFileName(fname);
        return new LoadedDescriptor(Files.readString(norm, StandardCharsets.UTF_8), stripExtension(fname), fname, fmt);
    }

    private PackMetadata extractMetadata(LoadedDescriptor loaded) throws IOException {
        return switch (loaded.format()) {
            case XML -> extractXmlMetadata(parseXmlSecurely(loaded.rawContent()), loaded);
            case YAML -> extractMapMetadata(parseYaml(loaded.rawContent()), loaded);
            case JSON -> extractMapMetadata(parseJson(loaded.rawContent()), loaded);
        };
    }

    private String normalizeContent(LoadedDescriptor loaded) throws IOException {
        return switch (loaded.format()) {
            case XML -> normalizeDocumentToXml(parseXmlSecurely(loaded.rawContent()));
            case YAML -> serializeNormalizedYaml(normalizeObject(parseYaml(loaded.rawContent())));
            case JSON -> serializeNormalizedJson(normalizeObject(parseJson(loaded.rawContent())));
        };
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> parseYaml(String raw) throws IOException {
        try {
            Yaml yaml = new Yaml(new SafeConstructor(new LoaderOptions()));
            Object loaded = yaml.load(raw);
            if (loaded == null) {
                return new LinkedHashMap<>();
            }
            if (!(loaded instanceof Map<?, ?> map)) {
                throw new IOException("Expected top-level YAML mapping in PackOut.yaml");
            }
            return (Map<String, Object>) map;
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("Failed to parse PackOut.yaml: " + e.getMessage(), e);
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> parseJson(String raw) throws IOException {
        try {
            Object loaded = mapper.readValue(raw, Map.class);
            return loaded != null ? (Map<String, Object>) loaded : new LinkedHashMap<>();
        } catch (Exception e) {
            throw new IOException("Failed to parse PackOut.json: " + e.getMessage(), e);
        }
    }

    private PackMetadata extractMapMetadata(Map<String, Object> root, LoadedDescriptor loaded) {
        Map<?, ?> pkg = (root.get("package") instanceof Map<?, ?> m) ? m : root;
        String name = asString(pkg.get("Name"));
        if (name == null || name.isBlank()) {
            name = loaded.packageName();
        }
        String version = asString(pkg.get("Version"));
        String clientAttr = asString(pkg.get("Client"));
        return new PackMetadata(
                name,
                version != null ? version : "",
                clientAttr != null ? clientAttr : "",
                parseClientIdPrefix(clientAttr),
                loaded.descriptorEntry(),
                loaded.format()
        );
    }

    private Object normalizeObject(Object node) {
        if (node instanceof Map<?, ?> rawMap) {
            // Collect non-volatile entries
            Map<String, Object> filtered = new TreeMap<>();
            for (Map.Entry<?, ?> entry : rawMap.entrySet()) {
                if (entry.getKey() == null) {
                    continue;
                }
                String key = String.valueOf(entry.getKey());
                if (VOLATILE_FIELDS.contains(key)) {
                    continue;
                }
                filtered.put(key, normalizeObject(entry.getValue()));
            }
            // Deterministic key ordering: priority keys -> alphabetical keys -> trailing keys (_children)
            Map<String, Object> ordered = new LinkedHashMap<>();
            for (String p : PRIORITY_KEYS) {
                if (filtered.containsKey(p)) {
                    ordered.put(p, filtered.remove(p));
                }
            }
            Map<String, Object> trailing = new LinkedHashMap<>();
            for (String t : TRAILING_KEYS) {
                if (filtered.containsKey(t)) {
                    trailing.put(t, filtered.remove(t));
                }
            }
            ordered.putAll(filtered);
            ordered.putAll(trailing);
            return ordered;
        }
        if (node instanceof List<?> rawList) {
            List<Object> normalized = new ArrayList<>(rawList.size());
            for (Object item : rawList) {
                normalized.add(normalizeObject(item));
            }
            return normalized;
        }
        return node;
    }

    private String serializeNormalizedYaml(Object data) {
        DumperOptions opts = new DumperOptions();
        opts.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
        opts.setIndent(2);
        opts.setPrettyFlow(false);
        opts.setLineBreak(DumperOptions.LineBreak.UNIX);
        opts.setWidth(120);
        Representer representer = new Representer(opts);
        Yaml yaml = new Yaml(representer, opts);
        String dumped = yaml.dump(data);
        return dumped.endsWith("\n") ? dumped : dumped + "\n";
    }

    private String serializeNormalizedJson(Object data) throws IOException {
        String json = prettyMapper.writeValueAsString(data).replace("\r\n", "\n");
        return json.endsWith("\n") ? json : json + "\n";
    }

    private JsonNode postJson(HttpClient client, String url, String bearerToken, Map<String, Object> payload)
            throws IOException, InterruptedException {
        String body = mapper.writeValueAsString(payload);
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(120))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .header("Authorization", "Bearer " + bearerToken)
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();
        HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new IOException("POST " + url + " failed (HTTP " + resp.statusCode() + "): " + resp.body());
        }
        return resp.body() != null && !resp.body().isBlank() ? mapper.readTree(resp.body()) : mapper.createObjectNode();
    }

    private Document parseXmlSecurely(String xml) throws IOException {
        try {
            DocumentBuilderFactory dbf = DocumentBuilderFactory.newInstance();
            dbf.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            dbf.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            dbf.setFeature("http://xml.org/sax/features/external-general-entities", false);
            dbf.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            dbf.setXIncludeAware(false);
            dbf.setExpandEntityReferences(false);
            DocumentBuilder db = dbf.newDocumentBuilder();
            return db.parse(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IOException("Failed to parse PackOut XML: " + e.getMessage(), e);
        }
    }

    private PackMetadata extractXmlMetadata(Document doc, LoadedDescriptor loaded) {
        Element root = doc.getDocumentElement();
        String name = root.getAttribute("Name");
        if (name == null || name.isBlank()) {
            name = loaded.packageName();
        }
        String version = root.getAttribute("Version");
        String clientAttr = root.getAttribute("Client");
        return new PackMetadata(
                name,
                version != null ? version : "",
                clientAttr != null ? clientAttr : "",
                parseClientIdPrefix(clientAttr),
                loaded.descriptorEntry(),
                PackFormat.XML
        );
    }

    public static String parseClientIdPrefix(String clientAttr) {
        if (clientAttr == null || clientAttr.isBlank()) {
            return null;
        }
        int dash = clientAttr.indexOf('-');
        String prefix = dash > 0 ? clientAttr.substring(0, dash).trim() : clientAttr.trim();
        return prefix.chars().allMatch(Character::isDigit) && !prefix.isEmpty() ? prefix : null;
    }

    private String normalizeDocumentToXml(Document doc) {
        StringBuilder sb = new StringBuilder();
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n");
        writeNormalizedElement(doc.getDocumentElement(), 0, sb);
        return sb.toString();
    }

    private void writeNormalizedElement(Element el, int depth, StringBuilder sb) {
        String tag = el.getTagName();
        if (VOLATILE_FIELDS.contains(tag)) {
            return;
        }
        indent(sb, depth);
        sb.append('<').append(tag);

        TreeMap<String, String> sortedAttrs = new TreeMap<>();
        NamedNodeMap attrs = el.getAttributes();
        for (int i = 0; i < attrs.getLength(); i++) {
            Node a = attrs.item(i);
            if (!VOLATILE_FIELDS.contains(a.getNodeName())) {
                sortedAttrs.put(a.getNodeName(), a.getNodeValue());
            }
        }
        for (Map.Entry<String, String> entry : sortedAttrs.entrySet()) {
            sb.append(' ').append(entry.getKey()).append("=\"").append(escapeXmlAttr(entry.getValue())).append('"');
        }

        List<Element> childElements = new ArrayList<>();
        StringBuilder textContent = new StringBuilder();
        NodeList children = el.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node child = children.item(i);
            if (child instanceof Element childEl) {
                if (!VOLATILE_FIELDS.contains(childEl.getTagName())) {
                    childElements.add(childEl);
                }
            } else if (child.getNodeType() == Node.TEXT_NODE || child.getNodeType() == Node.CDATA_SECTION_NODE) {
                textContent.append(child.getNodeValue());
            }
        }

        String text = textContent.toString().trim();
        if (childElements.isEmpty() && text.isEmpty()) {
            sb.append("/>\n");
        } else if (childElements.isEmpty()) {
            sb.append('>').append(escapeXmlText(text)).append("</").append(tag).append(">\n");
        } else {
            sb.append(">\n");
            for (Element child : childElements) {
                writeNormalizedElement(child, depth + 1, sb);
            }
            indent(sb, depth);
            sb.append("</").append(tag).append(">\n");
        }
    }

    private static ZipEntry findPackOutEntry(ZipFile zip) {
        Enumeration<? extends ZipEntry> entries = zip.entries();
        ZipEntry fallback = null;
        while (entries.hasMoreElements()) {
            ZipEntry e = entries.nextElement();
            if (e.isDirectory()) {
                continue;
            }
            Matcher m = PACKOUT_DESCRIPTOR.matcher(e.getName());
            if (m.matches()) {
                return e;
            }
            for (String fname : DESCRIPTOR_FILENAMES) {
                if (e.getName().endsWith("/" + fname) || e.getName().equals(fname)) {
                    fallback = e;
                }
            }
        }
        return fallback;
    }

    private static Path locateDescriptorInDir(Path dir) {
        for (String fname : DESCRIPTOR_FILENAMES) {
            Path dictCandidate = dir.resolve("dict").resolve(fname);
            if (Files.isRegularFile(dictCandidate)) {
                return dictCandidate;
            }
        }
        for (String fname : DESCRIPTOR_FILENAMES) {
            Path rootCandidate = dir.resolve(fname);
            if (Files.isRegularFile(rootCandidate)) {
                return rootCandidate;
            }
        }
        return null;
    }

    private static String extractTopLevelDir(String entryName) {
        int slash = entryName.indexOf('/');
        return slash > 0 ? entryName.substring(0, slash) : "2Pack";
    }

    private static String stripTopLevelPrefix(String entryName, String topLevel) {
        String prefix = topLevel + "/";
        return entryName.startsWith(prefix) ? entryName.substring(prefix.length()) : entryName;
    }

    private static String readEntryString(ZipFile zip, ZipEntry entry) throws IOException {
        try (InputStream in = zip.getInputStream(entry)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static String stripExtension(String name) {
        int idx = name.lastIndexOf('.');
        return idx > 0 ? name.substring(0, idx) : name;
    }

    private static String sanitizeFolderName(String name) {
        return name.trim().replaceAll("[^A-Za-z0-9._-]+", "_");
    }

    private static String asString(Object value) {
        return value == null ? null : String.valueOf(value).trim();
    }

    private static void indent(StringBuilder sb, int depth) {
        for (int i = 0; i < depth; i++) {
            sb.append("  ");
        }
    }

    private static String escapeXmlAttr(String s) {
        return s.replace("&", "&amp;")
                .replace("\"", "&quot;")
                .replace("<", "&lt;")
                .replace(">", "&gt;");
    }

    private static String escapeXmlText(String s) {
        return s.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;");
    }

    /**
     * Computes a compact LCS-based unified diff between two normalized descriptor line lists.
     */
    static String computeUnifiedDiff(String leftLabel, String rightLabel, List<String> a, List<String> b) {
        int m = a.size();
        int n = b.size();
        int[][] dp = new int[m + 1][n + 1];
        for (int i = m - 1; i >= 0; i--) {
            for (int j = n - 1; j >= 0; j--) {
                if (a.get(i).equals(b.get(j))) {
                    dp[i][j] = dp[i + 1][j + 1] + 1;
                } else {
                    dp[i][j] = Math.max(dp[i + 1][j], dp[i][j + 1]);
                }
            }
        }

        StringBuilder out = new StringBuilder();
        out.append("--- ").append(leftLabel).append('\n');
        out.append("+++ ").append(rightLabel).append('\n');
        int i = 0;
        int j = 0;
        while (i < m && j < n) {
            if (a.get(i).equals(b.get(j))) {
                i++;
                j++;
            } else if (dp[i + 1][j] >= dp[i][j + 1]) {
                out.append("- ").append(a.get(i++)).append('\n');
            } else {
                out.append("+ ").append(b.get(j++)).append('\n');
            }
        }
        while (i < m) {
            out.append("- ").append(a.get(i++)).append('\n');
        }
        while (j < n) {
            out.append("+ ").append(b.get(j++)).append('\n');
        }
        return out.toString();
    }
}
