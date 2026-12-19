package com.example.nftagent.platform;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.zip.GZIPInputStream;

/**
 * A read-only copy of the deployed commit's source. On GKE it is downloaded from GitHub at start-up
 * (the commit's tar.gz, see {@link GitHubArchive}); without GitHub settings it is read from a local
 * tar.gz made with git archive. Only text files are kept, and nothing here can change the repo.
 * The same class is in topology-agent.
 */
public final class SourceCode {
    public static final Path DEFAULT_ARCHIVE = Path.of("/source/source.tar.gz");
    static final int MAX_FILE_BYTES = 200_000;
    static final int MAX_LINES = 400;
    static final int MAX_HITS = 50;

    private volatile Map<String, String> files;
    private volatile String commit;

    SourceCode(Map<String, String> files, String commit) {
        this.files = Collections.unmodifiableMap(new TreeMap<>(files));
        this.commit = commit;
    }

    /** From GitHub when GITHUB_TOKEN and SOURCE_COMMIT are set, otherwise from the local archive. */
    public static SourceCode load() {
        if (!GitHubArchive.configured()) {
            return load(DEFAULT_ARCHIVE);
        }
        SourceCode source = new SourceCode(Map.of(), null);
        if (!source.fetch()) {
            // GitHub can be briefly unreachable at start-up: keep trying, and the code tools say so meanwhile.
            Thread retry = new Thread(() -> {
                while (!source.fetch()) {
                    try {
                        Thread.sleep(60_000);
                    } catch (InterruptedException e) {
                        return;
                    }
                }
            }, "source-from-github");
            retry.setDaemon(true);
            retry.start();
        }
        return source;
    }

    /** Downloads the deployed commit from GitHub into this snapshot. False if it could not. */
    private boolean fetch() {
        try (InputStream in = new GZIPInputStream(new java.io.ByteArrayInputStream(GitHubArchive.download()))) {
            SourceCode loaded = fromTar(in, true);
            this.files = loaded.files;
            this.commit = loaded.commit;
            System.out.println("Source from GitHub: " + files.size() + " files at commit " + commit);
            return true;
        } catch (IOException e) {
            System.err.println("Could not download the source from GitHub: " + e.getMessage());
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** The repo at another commit, from GitHub, such as the version deployed before this one. */
    public static SourceCode at(String commit) throws IOException, InterruptedException {
        try (InputStream in = new GZIPInputStream(new java.io.ByteArrayInputStream(GitHubArchive.download(commit)))) {
            return fromTar(in, true);
        }
    }

    /** This snapshot with some files replaced or added, as an eval's made-up change. */
    public SourceCode withFiles(Map<String, String> changed, String label) {
        Map<String, String> merged = new TreeMap<>(files);
        merged.putAll(changed);
        return new SourceCode(merged, label);
    }

    /** An empty snapshot when the archive is missing, so the agent still starts. */
    public static SourceCode load(Path archive) {
        if (!Files.isRegularFile(archive)) {
            System.err.println("No source snapshot at " + archive + "; code tools will report that");
            return new SourceCode(Map.of(), null);
        }
        try (InputStream in = new GZIPInputStream(Files.newInputStream(archive))) {
            SourceCode source = fromTar(in);
            System.out.println("Source snapshot: " + source.files.size() + " files at commit " + source.commit);
            return source;
        } catch (IOException e) {
            System.err.println("Could not read the source snapshot: " + e);
            return new SourceCode(Map.of(), null);
        }
    }

    /** Reads a plain tar stream, including the pax headers git archive writes. */
    static SourceCode fromTar(InputStream in) throws IOException {
        return fromTar(in, false);
    }

    /**
     * Reads a tar stream. GitHub puts every file under one top folder named after the repo and
     * commit; stripTop removes it, so paths match the repo.
     */
    static SourceCode fromTar(InputStream in, boolean stripTop) throws IOException {
        Map<String, String> files = new TreeMap<>();
        String commit = null;
        String nextPath = null;
        while (true) {
            byte[] header = in.readNBytes(512);
            if (header.length < 512 || isZero(header)) {
                break;
            }
            long size = octal(header, 124, 12);
            char type = (char) header[156];
            byte[] data = in.readNBytes((int) Math.min(size, Integer.MAX_VALUE));
            in.skipNBytes((512 - size % 512) % 512);
            if (type == 'g') {
                String comment = pax(data).get("comment");
                if (comment != null && comment.matches("[0-9a-f]{7,40}")) {
                    commit = comment;
                }
            } else if (type == 'x') {
                nextPath = pax(data).get("path");
            } else if (type == '0' || type == '\0') {
                String path = nextPath != null ? nextPath : name(header);
                nextPath = null;
                String text = text(data);
                if (stripTop) {
                    int slash = path.indexOf('/');
                    path = slash < 0 ? "" : path.substring(slash + 1);
                }
                if (text != null && !path.isEmpty()) {
                    files.put(normalise(path), text);
                }
            } else {
                nextPath = null;
            }
        }
        return new SourceCode(files, commit);
    }

    public boolean available() {
        return !files.isEmpty();
    }

    /** The full commit id, or null when the snapshot has none. */
    public String commit() {
        return commit;
    }

    public int fileCount() {
        return files.size();
    }

    public Optional<String> content(String path) {
        return Optional.ofNullable(files.get(normalise(path)));
    }

    /** Files under a folder, with their line counts. */
    public List<Map<String, Object>> list(String prefix, int limit) {
        String folder = normalise(prefix == null ? "" : prefix);
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map.Entry<String, String> file : files.entrySet()) {
            if (file.getKey().startsWith(folder)) {
                if (result.size() >= limit) {
                    break;
                }
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("path", file.getKey());
                entry.put("lines", file.getValue().lines().count());
                result.add(entry);
            }
        }
        return result;
    }

    /** Lines from startLine to endLine, numbered, at most MAX_LINES. 0 means the whole file. */
    public Map<String, Object> read(String path, int startLine, int endLine) {
        String text = files.get(normalise(path));
        if (text == null) {
            throw new IllegalArgumentException("No such file in the snapshot: " + path);
        }
        List<String> lines = text.lines().toList();
        int start = Math.max(1, startLine);
        int end = endLine <= 0 ? lines.size() : Math.min(endLine, lines.size());
        end = Math.min(end, start + MAX_LINES - 1);
        StringBuilder numbered = new StringBuilder();
        for (int i = start; i <= end; i++) {
            numbered.append(i).append(": ").append(lines.get(i - 1)).append('\n');
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("path", normalise(path));
        result.put("startLine", start);
        result.put("endLine", end);
        result.put("totalLines", lines.size());
        result.put("text", numbered.toString());
        return result;
    }

    /** Case-insensitive plain-text search, optionally under a folder. */
    public List<Map<String, Object>> search(String query, String prefix) {
        if (query == null || query.isBlank()) {
            throw new IllegalArgumentException("Give some text to search for");
        }
        String needle = query.toLowerCase(Locale.ROOT);
        String folder = normalise(prefix == null ? "" : prefix);
        List<Map<String, Object>> hits = new ArrayList<>();
        for (Map.Entry<String, String> file : files.entrySet()) {
            if (!file.getKey().startsWith(folder)) {
                continue;
            }
            List<String> lines = file.getValue().lines().toList();
            for (int i = 0; i < lines.size(); i++) {
                if (lines.get(i).toLowerCase(Locale.ROOT).contains(needle)) {
                    Map<String, Object> hit = new LinkedHashMap<>();
                    hit.put("path", file.getKey());
                    hit.put("line", i + 1);
                    String line = lines.get(i).strip();
                    hit.put("text", line.length() > 200 ? line.substring(0, 200) : line);
                    hits.add(hit);
                    if (hits.size() >= MAX_HITS) {
                        return hits;
                    }
                }
            }
        }
        return hits;
    }

    /** Strips ./ and leading slashes, and refuses to leave the snapshot. */
    static String normalise(String path) {
        String clean = path.replace('\\', '/').strip();
        while (clean.startsWith("./") || clean.startsWith("/")) {
            clean = clean.substring(clean.startsWith("./") ? 2 : 1);
        }
        if (clean.equals("..") || clean.startsWith("../") || clean.contains("/../")) {
            throw new IllegalArgumentException("Paths must stay inside the repo");
        }
        return clean;
    }

    private static String text(byte[] data) {
        if (data.length > MAX_FILE_BYTES) {
            return null;
        }
        for (byte b : data) {
            if (b == 0) {
                return null;
            }
        }
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(data)).toString();
        } catch (CharacterCodingException e) {
            return null;
        }
    }

    private static String name(byte[] header) {
        String name = cString(header, 0, 100);
        boolean ustar = cString(header, 257, 6).startsWith("ustar");
        String prefix = ustar ? cString(header, 345, 155) : "";
        return prefix.isEmpty() ? name : prefix + "/" + name;
    }

    private static Map<String, String> pax(byte[] data) {
        Map<String, String> records = new LinkedHashMap<>();
        int pos = 0;
        while (pos < data.length) {
            int space = pos;
            while (space < data.length && data[space] != ' ') {
                space++;
            }
            if (space >= data.length) {
                break;
            }
            int length = Integer.parseInt(new String(data, pos, space - pos, StandardCharsets.US_ASCII));
            if (length <= 0 || pos + length > data.length) {
                break;
            }
            String record = new String(data, space + 1, pos + length - space - 2, StandardCharsets.UTF_8);
            int equals = record.indexOf('=');
            if (equals > 0) {
                records.put(record.substring(0, equals), record.substring(equals + 1));
            }
            pos += length;
        }
        return records;
    }

    private static long octal(byte[] header, int offset, int length) {
        int i = offset;
        int end = offset + length;
        while (i < end && (header[i] == ' ' || header[i] == 0)) {
            i++;
        }
        long value = 0;
        for (; i < end && header[i] >= '0' && header[i] <= '7'; i++) {
            value = value * 8 + (header[i] - '0');
        }
        return value;
    }

    private static String cString(byte[] header, int offset, int length) {
        int end = offset;
        while (end < offset + length && header[end] != 0) {
            end++;
        }
        return new String(header, offset, end - offset, StandardCharsets.UTF_8);
    }

    private static boolean isZero(byte[] block) {
        for (byte b : block) {
            if (b != 0) {
                return false;
            }
        }
        return true;
    }

    /** Builds a tar in memory, for tests. */
    static byte[] tar(Map<String, String> files, String commit) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (commit != null) {
            entry(out, "pax_global_header", 'g', paxRecord("comment", commit));
        }
        for (Map.Entry<String, String> file : files.entrySet()) {
            byte[] data = file.getValue().getBytes(StandardCharsets.UTF_8);
            if (file.getKey().length() > 99) {
                entry(out, "PaxHeader", 'x', paxRecord("path", file.getKey()));
                entry(out, file.getKey().substring(0, 99), '0', data);
            } else {
                entry(out, file.getKey(), '0', data);
            }
        }
        out.write(new byte[1024]);
        return out.toByteArray();
    }

    private static byte[] paxRecord(String key, String value) {
        String body = " " + key + "=" + value + "\n";
        int length = body.length();
        length += String.valueOf(length + String.valueOf(length).length()).length();
        return (length + body).getBytes(StandardCharsets.UTF_8);
    }

    private static void entry(ByteArrayOutputStream out, String name, char type, byte[] data) throws IOException {
        byte[] header = new byte[512];
        byte[] nameBytes = name.getBytes(StandardCharsets.UTF_8);
        System.arraycopy(nameBytes, 0, header, 0, Math.min(nameBytes.length, 100));
        byte[] size = String.format("%011o", data.length).getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(size, 0, header, 124, size.length);
        header[156] = (byte) type;
        System.arraycopy("ustar".getBytes(StandardCharsets.US_ASCII), 0, header, 257, 5);
        out.write(header);
        out.write(data);
        out.write(new byte[(int) ((512 - data.length % 512) % 512)]);
    }
}
