package com.dfdyz.dpiano.client.audio;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.Locale;
import java.util.zip.ZipInputStream;

public record SurgeResources(Path library, Path dataPath) {
    private static final String LIBRARY = System.mapLibraryName("surge_jni");

    public SurgeSynth open() {
        return new SurgeSynth(library, dataPath);
    }

    // Serialize threads here and use a file lock for separate game processes sharing a config directory.
    public static synchronized SurgeResources prepare(Path configDir) throws IOException {
        String arch = System.getProperty("os.arch").toLowerCase(Locale.ROOT).replace("amd64", "x86_64");
        String bundle = "/dussek_piano/surge/" + arch + "/bundle.zip";
        String version = digest(bundle);
        Path root = Files.createDirectories(configDir.toAbsolutePath().normalize().resolve("dpiano/surge"));
        Path target = root.resolve(version);
        try (var channel = FileChannel.open(root.resolve("install.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
            channel.lock(); // Released when the channel closes.
            if (Files.notExists(target, LinkOption.NOFOLLOW_LINKS)) {
                install(bundle, root, target);
            }
            return resources(target);
        }
    }

    private static SurgeResources resources(Path dir) throws IOException {
        Path library = dir.resolve(LIBRARY);
        Path data = dir.resolve("data");
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)
                || !Files.isRegularFile(library, LinkOption.NOFOLLOW_LINKS)
                || !Files.isDirectory(data, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Incomplete Surge bundle in " + dir);
        }
        return new SurgeResources(library, data);
    }

    private static InputStream stream(String bundle) throws IOException {
        InputStream in = SurgeResources.class.getResourceAsStream(bundle);
        if (in == null) throw new IOException("Missing resource " + bundle);
        return in;
    }

    private static String digest(String bundle) throws IOException {
        try (var in = new DigestInputStream(stream(bundle), MessageDigest.getInstance("SHA-256"))) {
            in.transferTo(OutputStream.nullOutputStream());
            return HexFormat.of().formatHex(in.getMessageDigest().digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void install(String bundle, Path root, Path target) throws IOException {
        Path stage = Files.createTempDirectory(root, "install-");
        try {
            try (var zip = new ZipInputStream(new BufferedInputStream(stream(bundle)))) {
                for (var entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                    String name = entry.getName();
                    if (name.contains("\\") || name.contains(":") || !(name.equals(LIBRARY) || name.startsWith("data/"))) {
                        throw new IOException("Invalid Surge bundle entry " + name);
                    }
                    Path path = stage.resolve(name);
                    if (!path.normalize().startsWith(stage.resolve("data")) && !name.equals(LIBRARY)) {
                        throw new IOException("Invalid Surge data path " + name);
                    }
                    if (entry.isDirectory()) {
                        Files.createDirectories(path);
                    } else {
                        Files.createDirectories(path.getParent());
                        Files.copy(zip, path);
                    }
                }
            }
            resources(stage);
            Files.move(stage, target, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException | RuntimeException failure) {
            try (var paths = Files.walk(stage)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
            } catch (IOException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }
}
