/*
 * Copyright (c) Forge Development LLC and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */
package net.minecraftforge.forgedev.util;

import net.minecraftforge.util.download.DownloadUtils;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.Map;
import java.util.jar.Attributes;
import java.util.jar.Manifest;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/// Internal helper for deciding whether two JAR files are *functionally* the same, i.e. whether
/// the only differences are the ones a rebuild or JAR signing legitimately introduces:
/// - zip entry timestamps (embedded build time),
/// - JAR signing entries (`META-INF/*.SF/.RSA/.DSA/.EC`),
/// - signature-related manifest attributes (`Signature*`, `SHA-1-*`, `SHA-256-*`, ...).
///
/// Shared by the installer's bundling decision and the `PublishHelper` publish/skip decision
/// so both use a single, testable implementation. Any failure to compare returns `false` (treat as different), which is
/// the safe default in both callers (bundle / publish).
public final class ArtifactCompare {
    private ArtifactCompare() {}

    /// Compares the locally built jar against the published one.
    ///
    /// @param local        the local file to compare.
    /// @param remoteUrl    the URL to download the remote (published) artifact from.
    /// @param mavenPath    the relative Maven path, e.g. `net/minecraftforge/fmlloader/26.3-66.1.11/fmlloader-26.3-66.1.11.jar`.
    /// @param expectedSha1 the expected SHA-1 of the remote file (used to validate the cache), or `null`.
    /// @param cacheDir     the directory to cache downloaded artifacts in (typically the project's build dir).
    /// @return `true` when both contain the same entries with identical bytes (only timestamps or
    ///         signing differ, so the published copy is equivalent); `false` on any real difference
    ///         or any failure to compare.
    public static boolean isFunctionallySame(File local, String remoteUrl, String mavenPath, String expectedSha1, File cacheDir) {
        File remote = null;
        ZipFile localZip = null;
        ZipFile remoteZip = null;
        try {
            remote = getCachedArtifact(cacheDir, remoteUrl, mavenPath, expectedSha1);

            localZip = new ZipFile(local);
            remoteZip = new ZipFile(remote);

            var localEntries = index(localZip, ArtifactCompare::isSignEntry);
            var remoteEntries = index(remoteZip, ArtifactCompare::isSignEntry);
            if (!localEntries.keySet().equals(remoteEntries.keySet()))
                return false; // different entry set -> a real difference

            for (var name : localEntries.keySet()) {
                if (localEntries.get(name).isDirectory())
                    continue;
                if ("META-INF/MANIFEST.MF".equals(name)) {
                    if (!manifestsEqual(localZip, localEntries.get(name), remoteZip, remoteEntries.get(name)))
                        return false;
                } else if (!sameContent(localZip, localEntries.get(name), remoteZip, remoteEntries.get(name))) {
                    return false;
                }
            }
            return true; // same entries, same bytes -> only timestamps/signing differ
        } catch (Throwable t) {
            return false; // safe default: treat as different
        } finally {
            closeQuietly(localZip);
            closeQuietly(remoteZip);
        }
    }

    @FunctionalInterface
    private interface Predicate<T> {
        boolean test(T value);
    }

    private static Map<String, ZipEntry> index(ZipFile zip, Predicate<ZipEntry> exclude) throws IOException {
        var map = new HashMap<String, ZipEntry>();
        var entries = zip.entries();
        while (entries.hasMoreElements()) {
            var entry = entries.nextElement();
            if (exclude.test(entry))
                continue;
            map.put(entry.getName(), entry);
        }
        return map;
    }

    /// JAR signing produces entries under META-INF/ with specific extensions: .SF (signature files),
    /// .RSA/.DSA/.EC (block certificates). These vary per build and are not meaningful content differences.
    private static boolean isSignEntry(ZipEntry entry) {
        var name = entry.getName();
        if (!name.startsWith("META-INF/"))
            return false;
        return name.endsWith(".SF") || name.endsWith(".RSA")
            || name.endsWith(".DSA") || name.endsWith(".EC");
    }

    /// Compares two manifest entries using the `Manifest` parser, ignoring signature-related
    /// attributes (e.g. Signature-Version, SHA-256-Digest-Manifest, SHA-1-Digest-Manifest, etc.) which
    /// are added by JAR signing and vary per build.
    private static boolean manifestsEqual(ZipFile a, ZipEntry ae, ZipFile b, ZipEntry be) throws IOException {
        var manifestA = readManifest(a, ae);
        var manifestB = readManifest(b, be);

        var attrsA = filterSignAttrs(manifestA.getMainAttributes());
        var attrsB = filterSignAttrs(manifestB.getMainAttributes());
        if (!attrsA.equals(attrsB))
            return false;

        var sectionsA = manifestA.getEntries();
        var sectionsB = manifestB.getEntries();

        // Sections in local but not remote: different unless it's a signing section.
        for (var key : sectionsA.keySet()) {
            if (!sectionsB.containsKey(key)) {
                if (isSigningSection(sectionsA.get(key)))
                    continue;
                return false;
            }
            if (!filterSignAttrs(sectionsA.get(key)).equals(filterSignAttrs(sectionsB.get(key))))
                return false;
        }

        // Sections in remote but not local: OK if it only has signing attributes (signed JAR per-file entries).
        // Different if it contains non-signing attributes (real content the local is missing).
        for (var key : sectionsB.keySet()) {
            if (sectionsA.containsKey(key))
                continue;
            if (isSigningSection(sectionsB.get(key)))
                continue;
            return false;
        }
        return true;
    }

    private static boolean isSigningSection(Attributes attrs) {
        for (var key : attrs.keySet()) {
            if (isSignAttrName(key.toString()))
                return true;
        }
        return false;
    }

    private static Manifest readManifest(ZipFile zip, ZipEntry entry) throws IOException {
        var manifest = new Manifest();
        manifest.read(zip.getInputStream(entry));
        return manifest;
    }

    private static Attributes filterSignAttrs(Attributes attrs) {
        var filtered = new Attributes();
        for (var key : attrs.keySet()) {
            var name = key.toString();
            if (isSignAttrName(name))
                continue;
            filtered.put(key, attrs.get(key));
        }
        return filtered;
    }

    private static boolean isSignAttrName(String name) {
        return name.startsWith("Signature")
            || name.startsWith("SHA-1-")
            || name.startsWith("SHA-256-")
            || name.startsWith("SHA-512-")
            || name.startsWith("SHA2-256-");
    }

    private static boolean sameContent(ZipFile a, ZipEntry ae, ZipFile b, ZipEntry be) throws IOException {
        if (ae.getSize() != be.getSize())
            return false;
        try (var inA = a.getInputStream(ae); var inB = b.getInputStream(be)) {
            var bufA = new byte[16 * 1024];
            var bufB = new byte[16 * 1024];
            int n;
            while ((n = inA.read(bufA)) != -1) {
                int m = readFully(inB, bufB, n);
                if (m != n)
                    return false;
                for (int i = 0; i < n; i++)
                    if (bufA[i] != bufB[i])
                        return false;
            }
            return inB.read() == -1;
        }
    }

    private static int readFully(InputStream in, byte[] buf, int len) throws IOException {
        int off = 0;
        while (off < len) {
            int r = in.read(buf, off, len - off);
            if (r == -1)
                return off;
            off += r;
        }
        return off;
    }

    private static void closeQuietly(ZipFile zip) {
        if (zip != null) {
            try {
                zip.close();
            } catch (IOException ignored) {
            }
        }
    }

    /// Returns a local copy of the remote artifact, caching it under the build directory
    /// following the Maven on-disk layout:
    /// `build/maven-cache/net/minecraftforge/forge/1.2.3/forge-1.2.3.jar`
    /// `build/maven-cache/net/minecraftforge/forge/1.2.3/forge-1.2.3.jar.sha1`
    private static File getCachedArtifact(File cacheDir, String url, String mavenPath, String expectedSha1) throws IOException {
        var base = new File(cacheDir, "maven-cache");
        var file = new File(base, mavenPath);
        var sha1File = new File(base, mavenPath + ".sha1");

        // Cache hit: file exists and SHA-1 matches.
        if (file.exists() && expectedSha1 != null) {
            try {
                var actual = sha1OfFile(file);
                if (expectedSha1.equalsIgnoreCase(actual))
                    return file;
            } catch (Exception ignored) {
                // corrupt or unreadable; fall through to re-download
            }
        }

        // Also check the .sha1 file on disk if no expectedSha1 was provided.
        if (file.exists() && expectedSha1 == null && sha1File.exists()) {
            try {
                var disk = new String(java.nio.file.Files.readAllBytes(sha1File.toPath()), java.nio.charset.StandardCharsets.UTF_8).trim();
                if (sha1OfFile(file).equalsIgnoreCase(disk))
                    return file;
            } catch (Exception ignored) {
                // fall through to re-download
            }
        }

        if (!file.getParentFile().mkdirs() && !file.getParentFile().exists())
            throw new IOException("Failed to create cache directory: " + file.getParentFile());
        DownloadUtils.downloadFile(file, url);
        writeSha1(sha1File, file);
        return file;
    }

    private static void writeSha1(File sha1File, File source) throws IOException {
        var sha1 = sha1OfFile(source);
        java.nio.file.Files.write(sha1File.toPath(), sha1.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    private static String sha1OfFile(File file) throws IOException {
        MessageDigest md;
        try {
            md = MessageDigest.getInstance("SHA-1");
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IOException("SHA-1 not available", e);
        }
        try (var in = new java.io.FileInputStream(file)) {
            var buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1)
                md.update(buf, 0, n);
        }
        var sb = new StringBuilder(40);
        for (byte b : md.digest()) sb.append(String.format("%02x", b));
        return sb.toString();
    }
}
