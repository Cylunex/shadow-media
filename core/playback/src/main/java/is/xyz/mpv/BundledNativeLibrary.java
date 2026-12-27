package is.xyz.mpv;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.Map;

/** Cache files are untrusted. Expected digests come exclusively from the installed APK. */
final class BundledNativeLibrary {
    private BundledNativeLibrary() {}

    interface Source {
        InputStream open() throws IOException;
    }

    static Map<String, String> checksums(InputStream manifest) throws IOException {
        Map<String, String> digests = new HashMap<>();
        try (BufferedReader in = new BufferedReader(new InputStreamReader(manifest, StandardCharsets.UTF_8))) {
            String line;
            while ((line = in.readLine()) != null) {
                String[] fields = line.trim().split("\\s+", 2);
                if (fields.length != 2 || !fields[0].matches("[a-f0-9]{64}") ||
                        digests.put(fields[1], fields[0]) != null) {
                    throw new IOException("Invalid MPV checksum manifest");
                }
            }
        }
        return digests;
    }

    static void prepare(File target, String expected, Source source) throws IOException {
        if (expected == null) throw new IOException("Missing checksum for " + target.getName());
        if (Files.isRegularFile(target.toPath(), LinkOption.NOFOLLOW_LINKS) &&
                !target.canWrite() && expected.equals(digest(target))) return;

        File temp = File.createTempFile("mpv-", ".tmp", target.getParentFile());
        try {
            try (FileOutputStream out = new FileOutputStream(temp); InputStream in = source.open()) {
                if (!temp.setReadOnly()) throw new IOException("Cannot protect " + target.getName());
                byte[] buffer = new byte[64 * 1024];
                int count;
                while ((count = in.read(buffer)) != -1) out.write(buffer, 0, count);
                out.getFD().sync();
            }
            if (!expected.equals(digest(temp))) throw new IOException("Invalid MPV library " + target.getName());
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp.toPath());
        }
    }

    private static String digest(File file) throws IOException {
        MessageDigest hash;
        try {
            hash = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IOException(e);
        }
        try (InputStream in = new FileInputStream(file)) {
            byte[] buffer = new byte[64 * 1024];
            int count;
            while ((count = in.read(buffer)) != -1) hash.update(buffer, 0, count);
        }
        StringBuilder hex = new StringBuilder(64);
        for (byte b : hash.digest()) {
            hex.append(Character.forDigit((b & 0xff) >>> 4, 16));
            hex.append(Character.forDigit(b & 15, 16));
        }
        return hex.toString();
    }
}
