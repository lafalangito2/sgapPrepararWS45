import java.io.*;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

public class PdfFlattenerDeduperOrg {

    static class FileInfo {
        final Path path;
        final String fileName;
        final long size;
        final String relParent;
        String sha256;

        FileInfo(Path path, Path root) throws IOException {
            this.path = path;
            this.fileName = path.getFileName().toString();
            this.size = Files.size(path);
            Path parent = path.getParent();
            this.relParent = (parent == null) ? "" : root.relativize(parent).toString().replace('\\', '/');
        }
    }

    static class Stats {
        long scannedFiles = 0;
        long pdfFound = 0;

        long hashed = 0;

        long groupsByName = 0;
        long groupsSameNameMulti = 0;

        long uniqueCopied = 0;
        long uniqueAlreadyExistedByHash = 0;

        long dupSameNameSameHash = 0;
        long dupHashGlobal = 0;

        long conflictNames = 0;           // nombres que tienen >1 hash
        long conflictVariants = 0;        // nº de variantes (hashes) dentro de esos nombres (suma de hashes)
        long conflictDuplicateVariant = 0;

        long bytesCopiedToUnique = 0;
        long bytesCopiedToConflicts = 0;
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
        Files.createDirectories(outUnique);
        Files.createDirectories(outConflicts);

        Stats st = new Stats();
        long t0 = System.nanoTime();

        log(!quiet, "=== PdfFlattenerDeduper ===");
        log(!quiet, "Origen   : " + root);
        log(!quiet, "Destino  : " + out);
        log(!quiet, "Unique   : " + outUnique);
        log(!quiet, "Conflicts: " + outConflicts);
        log(!quiet, "Modo     : " + (quiet ? "quiet" : "normal"));
        log(!quiet, "");

        // 1) Recolectar PDFs agrupados por nombre
        Map<String, List<FileInfo>> byName = new HashMap<>();

        log(!quiet, "[1/4] Escaneando árbol de directorios...");
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                st.scannedFiles++;
                if (!attrs.isRegularFile()) return FileVisitResult.CONTINUE;

                String name = file.getFileName().toString();
                if (name.toLowerCase(Locale.ROOT).endsWith(".pdf")) {
                    st.pdfFound++;
                    byName.computeIfAbsent(name, k -> new ArrayList<>()).add(new FileInfo(file, root));
                    if (!quiet && st.pdfFound % 1000 == 0) {
                        log(true, "  PDFs encontrados: " + st.pdfFound);
                    }
                }
                return FileVisitResult.CONTINUE;
            }
        });

        st.groupsByName = byName.size();
        for (List<FileInfo> l : byName.values()) if (l.size() > 1) st.groupsSameNameMulti++;

        log(!quiet, "Escaneo terminado.");
        log(!quiet, "  Ficheros escaneados : " + st.scannedFiles);
        log(!quiet, "  PDFs encontrados    : " + st.pdfFound);
        log(!quiet, "  Nombres distintos   : " + st.groupsByName);
        log(!quiet, "  Nombres repetidos   : " + st.groupsSameNameMulti);
        log(!quiet, "");

        // Mapa global: hash -> path canonical en unique
        Map<String, Path> globalHashToUnique = new ConcurrentHashMap<>();

        // CSV
        Path index = out.resolve("index.csv");

        log(!quiet, "[2/4] Procesando grupos por nombre, calculando SHA-256 y copiando...");
        long lastProgressLog = System.nanoTime();

        try (BufferedWriter w = Files.newBufferedWriter(index)) {
            w.write("file_name,source_path_rel,source_parent_rel,size_bytes,sha256,status,unique_dest,conflict_dest\n");

            int nameGroupCounter = 0;
            for (Map.Entry<String, List<FileInfo>> e : byName.entrySet()) {
                nameGroupCounter++;
                String name = e.getKey();
                List<FileInfo> sameNameFiles = e.getValue();

                // Hashear SIEMPRE y agrupar por hash dentro del mismo nombre
                Map<String, List<FileInfo>> byHash = new LinkedHashMap<>();
                for (FileInfo fi : sameNameFiles) {
                    fi.sha256 = sha256Hex(fi.path);
                    st.hashed++;
                    byHash.computeIfAbsent(fi.sha256, k -> new ArrayList<>()).add(fi);

                    if (!quiet && st.hashed % 500 == 0) {
                        log(true, "  Hasheados: " + st.hashed + " / " + st.pdfFound);
                    }

                    // log temporal (cada ~5s) sin saturar
                    if (!quiet && Duration.ofNanos(System.nanoTime() - lastProgressLog).getSeconds() >= 5) {
                        log(true, "  Progreso: grupos " + nameGroupCounter + "/" + byName.size()
                                + " | hasheados " + st.hashed + "/" + st.pdfFound);
                        lastProgressLog = System.nanoTime();
                    }
                }

                boolean nameHasConflicts = byHash.size() > 1;
                if (nameHasConflicts) {
                    st.conflictNames++;
                    st.conflictVariants += byHash.size();
                    if (!quiet) {
                        log(true, "  [CONFLICTO] \"" + name + "\" -> " + byHash.size()
                                + " variantes (hash) / " + sameNameFiles.size() + " ficheros");
                    }
                }

                // Procesar cada variante (hash) de ese nombre
                for (Map.Entry<String, List<FileInfo>> he : byHash.entrySet()) {
                    String hash = he.getKey();
                    List<FileInfo> sameHash = he.getValue();

                    // Copia "canonical" del contenido a unique (si no existe ya por hash)
                    Path uniqueDest = globalHashToUnique.get(hash);
                    String statusCanonical;

                    if (uniqueDest == null) {
                        uniqueDest = chooseUniqueTarget(outUnique, sameHash.get(0).fileName, hash);
                        Files.copy(sameHash.get(0).path, uniqueDest, StandardCopyOption.COPY_ATTRIBUTES);
                        globalHashToUnique.put(hash, uniqueDest);

                        st.uniqueCopied++;
                        st.bytesCopiedToUnique += sameHash.get(0).size;
                        statusCanonical = "COPIED_TO_UNIQUE";

                        if (!quiet && st.uniqueCopied % 200 == 0) {
                            log(true, "  Copiados a unique: " + st.uniqueCopied);
                        }
                    } else {
                        st.uniqueAlreadyExistedByHash++;
                        statusCanonical = "DUPLICATE_HASH_GLOBAL";
                    }

                    // Si hay conflicto por nombre, guardo 1 representante por hash en conflicts
                    Path conflictDest = null;
                    if (nameHasConflicts) {
                        conflictDest = outConflicts.resolve(withHashSuffix(sameHash.get(0).fileName, hash));
                        if (!Files.exists(conflictDest)) {
                            Files.copy(sameHash.get(0).path, conflictDest, StandardCopyOption.COPY_ATTRIBUTES);
                            st.bytesCopiedToConflicts += sameHash.get(0).size;
                        }
                    }

                    // Una fila por cada fichero origen
                    for (int i = 0; i < sameHash.size(); i++) {
                        FileInfo fi = sameHash.get(i);

                        String perFileStatus;
                        if (nameHasConflicts) {
                            if (i == 0) {
                                perFileStatus = "CONFLICT_VARIANT";
                            } else {
                                perFileStatus = "CONFLICT_DUPLICATE_VARIANT";
                                st.conflictDuplicateVariant++;
                            }
                        } else {
                            if (i == 0) {
                                perFileStatus = statusCanonical;
                                if ("DUPLICATE_HASH_GLOBAL".equals(statusCanonical)) st.dupHashGlobal++;
                            } else {
                                perFileStatus = "DUPLICATE_SAME_NAME_SAME_HASH";
                                st.dupSameNameSameHash++;
                            }
                        }

                        writeCsv(w, fi, root, hash, perFileStatus, uniqueDest, conflictDest);
                    }
                }
            }
        }

        log(!quiet, "");
        log(!quiet, "[3/4] CSV generado: " + index);
        log(!quiet, "[4/4] Hecho.");

        long t1 = System.nanoTime();
        Duration dur = Duration.ofNanos(t1 - t0);

        // Resumen final
        System.out.println();
        System.out.println("=========== RESUMEN ===========");
        System.out.println("Origen                 : " + root);
        System.out.println("Destino                : " + out);
        System.out.println("PDFs encontrados       : " + st.pdfFound);
        System.out.println("Nombres distintos      : " + st.groupsByName);
        System.out.println("Nombres repetidos      : " + st.groupsSameNameMulti);
        System.out.println();
        System.out.println("Hasheados (SHA-256)     : " + st.hashed);
        System.out.println("Copiados a unique       : " + st.uniqueCopied + " (bytes: " + st.bytesCopiedToUnique + ")");
        System.out.println("Duplicados por hash global (ya existía unique por hash): " + st.uniqueAlreadyExistedByHash);
        System.out.println("Duplicados mismo nombre+mismo hash                    : " + st.dupSameNameSameHash);
        System.out.println();
        System.out.println("Nombres en conflicto (mismo nombre, distinto hash)     : " + st.conflictNames);
        System.out.println("Variantes totales (suma de hashes en conflictos)       : " + st.conflictVariants);
        System.out.println("Duplicados dentro de variantes de conflicto            : " + st.conflictDuplicateVariant);
        System.out.println("Bytes copiados a conflicts                             : " + st.bytesCopiedToConflicts);
        System.out.println();
        System.out.println("Index CSV              : " + index);
        System.out.println("Unique folder          : " + outUnique);
        System.out.println("Conflicts folder       : " + outConflicts);
        System.out.println("Tiempo total           : " + formatDuration(dur));
        System.out.println("================================");
    }

    static void log(boolean enabled, String msg) {
        if (enabled) System.out.println(msg);
    }

    static String formatDuration(Duration d) {
        long s = d.getSeconds();
        long h = s / 3600;
        long m = (s % 3600) / 60;
        long sec = s % 60;
        if (h > 0) return h + "h " + m + "m " + sec + "s";
        if (m > 0) return m + "m " + sec + "s";
        return sec + "s";
    }

    static Path chooseUniqueTarget(Path outUnique, String fileName, String hash) throws IOException {
        Path candidate = outUnique.resolve(fileName);
        if (!Files.exists(candidate)) return candidate;

        Path suffixed = outUnique.resolve(withHashSuffix(fileName, hash));
        if (!Files.exists(suffixed)) return suffixed;

        int n = 2;
        while (true) {
            String alt = withHashSuffix(fileName, hash.substring(0, 8) + "_" + n);
            Path p = outUnique.resolve(alt);
            if (!Files.exists(p)) return p;
            n++;
        }
    }

    static void writeCsv(BufferedWriter w, FileInfo fi, Path root, String hash, String status,
                         Path uniqueDest, Path conflictDest) throws IOException {
        String sourceRel = root.relativize(fi.path).toString().replace('\\', '/');
        w.write(csv(fi.fileName) + "," +
                csv(sourceRel) + "," +
                csv(fi.relParent) + "," +
                fi.size + "," +
                csv(hash) + "," +
                csv(status) + "," +
                csv(pathOrEmpty(uniqueDest)) + "," +
                csv(pathOrEmpty(conflictDest)) + "\n");
    }

    static String pathOrEmpty(Path p) {
        return (p == null) ? "" : p.toString().replace('\\', '/');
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
            while ((r = bin.read(buf)) != -1) {
                md.update(buf, 0, r);
            }
        }
        byte[] digest = md.digest();
        StringBuilder sb = new StringBuilder(digest.length * 2);
        for (byte b : digest) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    static String csv(String s) {
        if (s == null) return "\"\"";
        return "\"" + s.replace("\"", "\"\"") + "\"";
    }
}