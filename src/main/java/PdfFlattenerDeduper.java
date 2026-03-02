import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;

import java.io.*;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.util.*;

public class PdfFlattenerDeduper {

    static class DocRecord {
        final Path jsonPath;
        final int docIndex;

        final String originalName;
        final String strippedName;

        final Path sourcePdf;     // null si no existe
        final String sourceRel;   // "" si no existe
        final long size;          // 0 si no existe
        final String sha256;      // null si no existe

        DocRecord(Path jsonPath, int docIndex, String originalName, String strippedName,
                  Path sourcePdf, String sourceRel, long size, String sha256) {
            this.jsonPath = jsonPath;
            this.docIndex = docIndex;
            this.originalName = originalName;
            this.strippedName = strippedName;
            this.sourcePdf = sourcePdf;
            this.sourceRel = sourceRel;
            this.size = size;
            this.sha256 = sha256;
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            System.out.println("Uso: java PdfFlattenerDeduper <rootOrigen> <rootDestino> [--quiet]");
            System.exit(1);
        }
        boolean quiet = (args.length >= 3 && "--quiet".equalsIgnoreCase(args[2]));

        Path root = Paths.get(args[0]).toAbsolutePath().normalize();
        Path out = Paths.get(args[1]).toAbsolutePath().normalize();

        Path outUnique = out.resolve("unique");
        Path outConflicts = out.resolve("conflicts");
        Path outMetadata = out.resolve("metadata");
        Files.createDirectories(outUnique);
        Files.createDirectories(outConflicts);
        Files.createDirectories(outMetadata);

        ObjectMapper mapper = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

        // PASADA 1: recolectar (hash siempre) + detectar conflictos por strippedName
        Map<Path, List<DocRecord>> byJson = new LinkedHashMap<>();
        Map<String, Set<String>> nameToHashes = new HashMap<>();              // strippedName -> set(hash)
        Map<String, Map<String, Integer>> nameHashCounts = new HashMap<>();   // strippedName -> hash -> count

        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                if (!attrs.isRegularFile()) return FileVisitResult.CONTINUE;
                if (!file.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".json")) return FileVisitResult.CONTINUE;

                try {
                    JsonNode rootNode = mapper.readTree(file.toFile());
                    JsonNode docsNode = rootNode.get("documentos");
                    if (docsNode == null || !docsNode.isArray()) return FileVisitResult.CONTINUE;

                    ArrayNode docs = (ArrayNode) docsNode;
                    Path folder = file.getParent();

                    for (int i = 0; i < docs.size(); i++) {
                        JsonNode d = docs.get(i);
                        String nombre = textOrEmpty(d.get("nombre"));
                        String stripped = strip6Digits(nombre);

                        Path pdf = findPdfInFolder(folder, nombre, stripped);
                        if (pdf == null) {
                            byJson.computeIfAbsent(file, k -> new ArrayList<>())
                                    .add(new DocRecord(file, i, nombre, stripped, null, "", 0, null));
                            continue;
                        }

                        long size = Files.size(pdf);

                        String hash;
                        try {
                            hash = sha256Hex(pdf);
                        } catch (Exception ex) {
                            byJson.computeIfAbsent(file, k -> new ArrayList<>())
                                    .add(new DocRecord(file, i, nombre, stripped, null, "", 0, null));
                            continue;
                        }

                        String sourceRel = root.relativize(pdf).toString().replace('\\','/');

                        nameToHashes.computeIfAbsent(stripped, k -> new HashSet<>()).add(hash);
                        nameHashCounts.computeIfAbsent(stripped, k -> new HashMap<>()).merge(hash, 1, Integer::sum);

                        byJson.computeIfAbsent(file, k -> new ArrayList<>())
                                .add(new DocRecord(file, i, nombre, stripped, pdf, sourceRel, size, hash));
                    }
                } catch (Exception ex) {
                    if (!quiet) System.out.println("[WARN] No puedo leer JSON: " + file + " (" + ex.getMessage() + ")");
                }
                return FileVisitResult.CONTINUE;
            }
        });

        Set<String> conflictNames = new HashSet<>();
        for (Map.Entry<String, Set<String>> e : nameToHashes.entrySet()) {
            if (e.getValue().size() > 1) conflictNames.add(e.getKey());
        }

        // PASADA 2: copiar PDFs + escribir UN SOLO metadata/index.json como ARRAY de objetos JSON
        // Para no copiar varias veces: strippedName -> (hash -> destPath)
        Map<String, Map<String, Path>> nameHashToDest = new HashMap<>();

        Path indexJson = outMetadata.resolve("index.json");

        try (OutputStream os = Files.newOutputStream(indexJson);
             BufferedOutputStream bos = new BufferedOutputStream(os);
             JsonGenerator gen = mapper.getFactory().createGenerator(bos)) {

            gen.useDefaultPrettyPrinter();
            gen.writeStartArray(); // <-- array directamente, SIN wrapper

            for (Map.Entry<Path, List<DocRecord>> entry : byJson.entrySet()) {
                Path jsonPath = entry.getKey();
                List<DocRecord> records = entry.getValue();

                JsonNode jsonRoot;
                try {
                    jsonRoot = mapper.readTree(jsonPath.toFile());
                } catch (Exception ex) {
                    if (!quiet) System.out.println("[WARN] No puedo releer JSON: " + jsonPath + " (" + ex.getMessage() + ")");
                    continue;
                }
                if (!(jsonRoot instanceof ObjectNode)) continue;

                ObjectNode obj = (ObjectNode) jsonRoot;
                ArrayNode docs = (obj.get("documentos") instanceof ArrayNode) ? (ArrayNode) obj.get("documentos") : null;
                if (docs == null) continue;

                for (DocRecord r : records) {
                    if (r.docIndex < 0 || r.docIndex >= docs.size()) continue;
                    JsonNode d = docs.get(r.docIndex);
                    if (!(d instanceof ObjectNode)) continue;
                    ObjectNode doc = (ObjectNode) d;

                    // Cambiar nombre: quitar 6 dígitos iniciales
                    doc.put("nombre", r.strippedName);

                    // ruta original del pdf (relativa a raíz origen)
                    doc.put("ruta", r.sourceRel);

                    if (r.sourcePdf == null || r.sha256 == null) {
                        doc.put("tipo", "NO_ENCONTRADO");
                        doc.put("nueva_ruta", "");
                        continue;
                    }

                    boolean isConflictName = conflictNames.contains(r.strippedName);

                    // Destino por (strippedName, hash)
                    Path dest = nameHashToDest
                            .computeIfAbsent(r.strippedName, k -> new HashMap<>())
                            .get(r.sha256);

                    if (dest == null) {
                        if (isConflictName) {
                            dest = outConflicts.resolve(withHashSuffix(r.strippedName, r.sha256));
                            if (!Files.exists(dest)) {
                                Files.copy(r.sourcePdf, dest, StandardCopyOption.COPY_ATTRIBUTES);
                            }
                        } else {
                            dest = chooseUniqueTarget(outUnique, r.strippedName, r.sha256);
                            if (!Files.exists(dest)) {
                                Files.copy(r.sourcePdf, dest, StandardCopyOption.COPY_ATTRIBUTES);
                            }
                        }
                        nameHashToDest.get(r.strippedName).put(r.sha256, dest);
                    }

                    // tipo
                    String tipo;
                    if (isConflictName) {
                        tipo = "Duplicado con distinto hash";
                    } else {
                        int occurrences = nameHashCounts.getOrDefault(r.strippedName, Collections.emptyMap())
                                .getOrDefault(r.sha256, 1);
                        tipo = (occurrences > 1) ? "Duplicado" : "Unico";
                    }
                    doc.put("tipo", tipo);

                    // nueva ruta (relativa a raíz destino)
                    String newRel = out.relativize(dest).toString().replace('\\','/');
                    doc.put("nueva_ruta", newRel);
                }

                // escribir el JSON actualizado como un elemento del array
                mapper.writeTree(gen, obj);
            }

            gen.writeEndArray();
        }
    }

    // --- Helpers ---

    static String textOrEmpty(JsonNode n) {
        return (n == null || n.isNull()) ? "" : n.asText("");
    }

    // Quita 6 dígitos iniciales si existen
    static String strip6Digits(String fileName) {
        if (fileName == null) return "";
        return fileName.replaceFirst("^\\d{6}", "");
    }

    // Busca primero por nombre original, si no existe intenta stripped
    static Path findPdfInFolder(Path folder, String originalName, String strippedName) {
        if (folder == null) return null;

        Path p1 = folder.resolve(originalName);
        if (Files.exists(p1) && Files.isRegularFile(p1)) return p1;

        Path p2 = folder.resolve(strippedName);
        if (Files.exists(p2) && Files.isRegularFile(p2)) return p2;

        try (DirectoryStream<Path> ds = Files.newDirectoryStream(folder, "*.pdf")) {
            for (Path p : ds) {
                String fn = p.getFileName().toString();
                if (fn.equalsIgnoreCase(originalName) || fn.equalsIgnoreCase(strippedName)) return p;
            }
        } catch (IOException ignored) {}
        return null;
    }

    static Path chooseUniqueTarget(Path outUnique, String strippedName, String hash) throws IOException {
        Path candidate = outUnique.resolve(strippedName);
        if (!Files.exists(candidate)) return candidate;

        Path suffixed = outUnique.resolve(withHashSuffix(strippedName, hash));
        if (!Files.exists(suffixed)) return suffixed;

        int n = 2;
        while (true) {
            Path p = outUnique.resolve(withHashSuffix(strippedName, hash.substring(0, 8) + "_" + n));
            if (!Files.exists(p)) return p;
            n++;
        }
    }

    static String withHashSuffix(String fileName, String hash) {
        int dot = fileName.lastIndexOf('.');
        String base = (dot >= 0) ? fileName.substring(0, dot) : fileName;
        String ext  = (dot >= 0) ? fileName.substring(dot) : "";
        String shortHash = hash.length() >= 8 ? hash.substring(0, 8) : hash;
        return base + "__h" + shortHash + ext;
    }

    static String sha256Hex(Path file) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        try (InputStream in = Files.newInputStream(file);
             BufferedInputStream bin = new BufferedInputStream(in)) {
            byte[] buf = new byte[1024 * 1024];
            int r;
            while ((r = bin.read(buf)) != -1) md.update(buf, 0, r);
        }
        byte[] digest = md.digest();
        StringBuilder sb = new StringBuilder(digest.length * 2);
        for (byte b : digest) sb.append(String.format("%02x", b));
        return sb.toString();
    }
}