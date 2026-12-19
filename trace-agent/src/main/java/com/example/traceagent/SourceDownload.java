package com.example.traceagent;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.GZIPInputStream;

/**
 * Puts the deployed commit's source in a local folder for {@link CodeTools}, from
 * GitHub at start-up. Only files under SOURCE_PATH are written (the whole repo when it is
 * not set), and no path can leave the folder. If GitHub cannot be reached, it keeps trying every minute; the code tools find nothing
 * until then.
 */
final class SourceDownload {
    static final String PREFIX = System.getenv().getOrDefault("SOURCE_PATH", "").strip();

    private SourceDownload() {
    }

    /** Fills root from GitHub now, or in the background if the first try fails. */
    static void start(Path root) throws IOException {
        Files.createDirectories(root);
        if (!fetch(root)) {
            Thread retry = new Thread(() -> {
                while (!fetch(root)) {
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
    }

    private static boolean fetch(Path root) {
        try {
            int count = extract(GitHubArchive.download(), root, PREFIX);
            System.out.println("Source from GitHub: " + count + " files" + (PREFIX.isEmpty() ? "" : " under " + PREFIX));
            return true;
        } catch (IOException e) {
            System.err.println("Could not download the source from GitHub: " + e.getMessage());
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** Writes the files whose path starts with prefix, from GitHub's tar.gz, under root. Returns how many. */
    static int extract(byte[] targz, Path root, String prefix) throws IOException {
        Path base = root.toAbsolutePath().normalize();
        int count = 0;
        String nextPath = null;
        try (InputStream in = new GZIPInputStream(new ByteArrayInputStream(targz))) {
            while (true) {
                byte[] header = in.readNBytes(512);
                if (header.length < 512 || zero(header)) {
                    break;
                }
                long size = octal(header, 124, 12);
                char type = (char) header[156];
                byte[] data = in.readNBytes((int) size);
                in.skipNBytes((512 - size % 512) % 512);
                if (type == 'x') {
                    nextPath = paxPath(data);
                    continue;
                }
                String path = nextPath != null ? nextPath : name(header);
                nextPath = null;
                if (type != '0' && type != '\0') {
                    continue;
                }
                int slash = path.indexOf('/');
                String inRepo = slash < 0 ? "" : path.substring(slash + 1);
                if (inRepo.isEmpty() || !inRepo.startsWith(prefix)) {
                    continue;
                }
                Path target = base.resolve(inRepo).normalize();
                if (!target.startsWith(base)) {
                    continue;
                }
                Files.createDirectories(target.getParent());
                Files.write(target, data);
                count++;
            }
        }
        return count;
    }

    private static String name(byte[] header) {
        String name = field(header, 0, 100);
        String prefix = field(header, 345, 155);
        return prefix.isEmpty() ? name : prefix + "/" + name;
    }

    private static String paxPath(byte[] data) {
        for (String record : new String(data, StandardCharsets.UTF_8).split("\n")) {
            int space = record.indexOf(' ');
            if (space > 0 && record.startsWith("path=", space + 1)) {
                return record.substring(space + 1 + "path=".length());
            }
        }
        return null;
    }

    private static String field(byte[] header, int offset, int length) {
        int end = offset;
        while (end < offset + length && header[end] != 0) {
            end++;
        }
        return new String(header, offset, end - offset, StandardCharsets.UTF_8);
    }

    private static long octal(byte[] header, int offset, int length) {
        String text = field(header, offset, length).trim();
        return text.isEmpty() ? 0 : Long.parseLong(text, 8);
    }

    private static boolean zero(byte[] header) {
        for (byte b : header) {
            if (b != 0) {
                return false;
            }
        }
        return true;
    }
}
