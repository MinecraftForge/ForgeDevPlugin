/*
 * Copyright (c) Forge Development LLC and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */
import org.gradle.testkit.runner.GradleRunner
import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import java.util.jar.Manifest

import static org.junit.jupiter.api.Assertions.*

/// Integration tests for the `InstallerJarConfig` bundling decision.
///
/// Layout: a root project plus two sub-projects (`subA`, `subB`). The root builds an
/// installer jar that may bundle either sub-project jar under `maven/`. A hermetic `file://`
/// maven repository stands in for the published artifacts: an artifact is considered "published" when a
/// `<jar>.sha1` marker file is present next to it.
///
/// The flow under test (owner-approved):
///
/// ```
/// local vs remote sha first
///   same    -> download (not bundled)
///   differs -> hasUncommittedChanges
///              true  -> bundle
///              false -> timestamp/sign-aware jar compare
///                          only timestamp/signing differ -> download
///                          real difference                -> bundle
/// ```
///
/// The `hasUncommittedChanges` signal is faked by installing a stub `gitversion` extension
/// on the root project, driven by the `-PfakeUncommitted` project property, so these tests exercise
/// the real decision logic without a git repository.
class InstallerBundlingTest {

    /// Value written to a published `.sha1` marker. When the local (action) sha1 equals this,
    /// the artifact is byte-identical to the published one (download, not bundled).
    static final String MATCH_SHA = 'aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa'
    /// Value used as the local (action) sha1 to force a sha mismatch against the published marker.
    static final String LOCAL_SHA = 'bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb'

    @TempDir
    Path projectDir

    private Path repoDir

    @BeforeEach
    void setup() {
        repoDir = projectDir.resolve('repo')
        repoDir.toFile().mkdirs()

        projectDir.resolve('settings.gradle').text = '''
rootProject.name = 'install-test'
include 'subA'
include 'subB'
'''

        for (String name in ['subA', 'subB']) {
            def cls = (name == 'subA') ? 'A' : 'B'
            projectDir.resolve(name).toFile().mkdirs()
            projectDir.resolve("$name/build.gradle").text = subProjectBuild
            def src = projectDir.resolve("$name/src/main/java/${cls}.java")
            src.toFile().getParentFile().mkdirs()
            src.text = "public class $cls { public String v() { return \"1\"; } }"
        }

        publishBase()
    }

    private static final String subProjectBuild = '''
plugins { id 'java' }
group = 'com.test'
version = '1.0'
'''

    private GradleRunner runner(String... tasks) {
        def args = ['--console=plain', *tasks] as String[]
        GradleRunner.create()
                .withProjectDir(projectDir.toFile())
                .withPluginClasspath()
                .withArguments(args)
    }

    // region build script -------------------------------------------------

    private void writeRootBuild(Map args) {
        def dev = args.dev
        def offline = args.offline
        def shaA = args.shaA
        def shaB = args.shaB
        projectDir.resolve('build.gradle').text = """
plugins {
    id 'java'
    id 'net.minecraftforge.forgedev'
}
group = 'com.test'
version = '1.0'

repositories {
    maven { url = new File(projectDir, 'repo').toURI().toString() }
}

// Isolated-Projects-safe: use configurations with project dependencies instead of
// direct cross-project task references.
configurations {
    subALib
    subBLib
}
dependencies {
    subALib project(':subA')
    subBLib project(':subB')
}

// Stub gitversion extension: the installer looks up hasUncommittedChanges() per sub-project by name.
class FakeGv {
    final org.gradle.api.Project root
    FakeGv(org.gradle.api.Project root) { this.root = root }
    boolean hasUncommittedChanges() {
        def v = root.findProperty('fakeUncommitted')
        return v != null && v.toString().toBoolean()
    }
}
class FakeGvExt {
    final org.gradle.api.Project root
    FakeGvExt(org.gradle.api.Project root) { this.root = root }
    FakeGv of(org.gradle.api.file.Directory dir) { new FakeGv(root) }
}
rootProject.extensions.add('gitversion', new FakeGvExt(rootProject))

// Resolve each sub-project through its configuration (IP-safe, no cross-project task refs).
import net.minecraftforge.forgedev.legacy.values.MinimalResolvedArtifact
def subA = MinimalResolvedArtifact.from(project, configurations.subALib).map { it.get(0) }
def subB = MinimalResolvedArtifact.from(project, configurations.subBLib).map { it.get(0) }

forgedev.installer {
    dev.set(${dev})
    offline.set(${offline})
    setBase('com.test:base:1.0')
    json {
        profileVersion = '1.0'
        executablePath = 'com/test/Base.class'
        minecraft = '26.3'
    }
    launcherJson { id = 'test' }
    library(subA) { info ->
        info.downloads().artifact().url = new File(projectDir, 'repo/com/test/subA/1.0/subA-1.0.jar').toURI().toString()
        info.downloads().artifact().sha1 = '${shaA}'
        info.downloads().artifact().path = 'com/test/subA/1.0/subA-1.0.jar'
    }
    library(subB) { info ->
        info.downloads().artifact().url = new File(projectDir, 'repo/com/test/subB/1.0/subB-1.0.jar').toURI().toString()
        info.downloads().artifact().sha1 = '${shaB}'
        info.downloads().artifact().path = 'com/test/subB/1.0/subB-1.0.jar'
    }
}
"""
    }

    // region repo fixtures ------------------------------------------------

    /// Writes a "published" artifact: the jar bytes plus a `.sha1` marker whose content is the
    /// published sha. A missing jar is simply not written.
    private void publish(String name, String markerSha, byte[] jarBytes) {
        def dir = repoDir.resolve('com/test/' + name + '/1.0').toFile()
        dir.mkdirs()
        if (jarBytes != null)
            new File(dir, name + '-1.0.jar').bytes = jarBytes
        new File(dir, name + '-1.0.jar.sha1').text = markerSha
    }

    /// Builds a jar whose `com/test/B.class` and manifest differ from the locally built subB jar,
    /// so `isFunctionallySame` reports a real difference.
    private byte[] differentSubB() {
        def manifest = new Manifest()
        manifest.mainAttributes.put(new java.util.jar.Attributes.Name('Implementation-Title'), 'RemoteDifferent')
        def mo = new ByteArrayOutputStream()
        manifest.write(mo)
        def baos = new ByteArrayOutputStream()
        def zout = new ZipOutputStream(baos)
        zout.putNextEntry(new ZipEntry('META-INF/MANIFEST.MF'))
        zout.write(mo.toByteArray())
        zout.closeEntry()
        zout.putNextEntry(new ZipEntry('com/test/B.class'))
        zout.write('FAKEDIFFERENTCONTENT'.bytes)
        zout.closeEntry()
        zout.close()
        return baos.toByteArray()
    }

    /// Copies the locally built subB jar and appends JAR-signing entries (`.SF`/`.RSA`).
    /// The only differences from the local jar are the signing entries, so `isFunctionallySame`
    /// should report them as equivalent.
    private byte[] signedVariantOfSubB() {
        def local = projectDir.resolve('subB/build/libs/subB-1.0.jar').toFile()
        assertTrue(local.exists(), 'local subB jar must be built before creating the signed variant')

        def zin = new ZipInputStream(new ByteArrayInputStream(local.bytes))
        def baos = new ByteArrayOutputStream()
        def zout = new ZipOutputStream(baos)
        def entry
        while ((entry = zin.nextEntry) != null) {
            zout.putNextEntry(new ZipEntry(entry.name))
            byte[] buf = new byte[8192]
            int n
            while ((n = zin.read(buf)) != -1) {
                zout.write(buf, 0, n)
            }
            zout.closeEntry()
        }
        zin.close()

        zout.putNextEntry(new ZipEntry('META-INF/TESTSF.SF'))
        zout.write('Signature-Version: 1.0\nSHA-256-digest-manifest: abc\n'.bytes)
        zout.closeEntry()
        zout.putNextEntry(new ZipEntry('META-INF/TESTSF.RSA'))
        zout.write([1, 2, 3, 4, 5, 6, 7, 8] as byte[])
        zout.closeEntry()
        zout.close()
        return baos.toByteArray()
    }

    private void publishBase() {
        def dir = repoDir.resolve('com/test/base/1.0').toFile()
        dir.mkdirs()

        def manifest = new Manifest()
        def main = manifest.mainAttributes
        main.put(new java.util.jar.Attributes.Name('Implementation-Title'), 'Base')
        main.put(new java.util.jar.Attributes.Name('Main-Class'), 'com.test.Base')
        def mo = new ByteArrayOutputStream()
        manifest.write(mo)

        def baos = new ByteArrayOutputStream()
        def zout = new ZipOutputStream(baos)
        zout.putNextEntry(new ZipEntry('META-INF/MANIFEST.MF'))
        zout.write(mo.toByteArray())
        zout.closeEntry()
        zout.putNextEntry(new ZipEntry('com/test/Base.class'))
        zout.write('BASECLASS'.bytes)
        zout.closeEntry()
        zout.close()

        new File(dir, 'base-1.0.jar').bytes = baos.toByteArray()
        new File(dir, 'base-1.0.pom').text = '''<?xml version="1.0" encoding="UTF-8"?><project xmlns="http://maven.apache.org/POM/4.0.0"><modelVersion>4.0.0</modelVersion><groupId>com.test</groupId><artifactId>base</artifactId><version>1.0</version></project>'''
    }

    // region assertions ---------------------------------------------------

    private Path installerJar() {
        def libs = projectDir.resolve('build/libs').toFile()
        def jar = libs.listFiles().find { it.name.endsWith('-installer.jar') }
        assertNotNull(jar, 'installer jar should be produced in build/libs')
        return jar.toPath()
    }

    private boolean bundled(String name) {
        def entry = 'maven/com/test/' + name + '/1.0/' + name + '-1.0.jar'
        def zf = new ZipFile(installerJar().toFile())
        try {
            return zf.getEntry(entry) != null
        } finally {
            zf.close()
        }
    }

    private void assertBundling(boolean subA, boolean subB, String why) {
        def result = runner('installerJar').build()
        assertEquals(TaskOutcome.SUCCESS, result.task(':installerJar').outcome, "installerJar should succeed: $why")
        assertEquals(subA, bundled('subA'), "subA bundling unexpected ($why)")
        assertEquals(subB, bundled('subB'), "subB bundling unexpected ($why)")
    }

    // region scenarios ----------------------------------------------------

    @Test
    void nothingPublished_bothBundled() {
        // No .sha1 markers at all -> "remote hash absent" -> force inclusion (dev=true so exec proceeds).
        writeRootBuild(dev: true, offline: false, shaA: MATCH_SHA, shaB: MATCH_SHA)
        assertBundling(true, true, 'nothing published -> both bundled')
    }

    @Test
    void ciBuild_bundlesNothing() {
        // dev=false (CI): exec() early-returns, so no libraries are bundled at all.
        writeRootBuild(dev: false, offline: false, shaA: MATCH_SHA, shaB: MATCH_SHA)
        publish('subA', MATCH_SHA, new byte[0])
        publish('subB', MATCH_SHA, new byte[0])
        assertBundling(false, false, 'CI build bundles nothing')
    }

    @Test
    void onlySubBPublished_onlySubBDownloaded() {
        // subA published + sha match -> download (not bundled); subB not published -> bundle.
        writeRootBuild(dev: true, offline: false, shaA: MATCH_SHA, shaB: MATCH_SHA)
        publish('subA', MATCH_SHA, new byte[0])
        assertBundling(false, true, 'sha-match downloaded, unpublished bundled')
    }

    @Test
    void bothPublishedMatch_neitherBundled() {
        // Both published with matching shas -> both downloaded, nothing bundled.
        writeRootBuild(dev: true, offline: false, shaA: MATCH_SHA, shaB: MATCH_SHA)
        publish('subA', MATCH_SHA, new byte[0])
        publish('subB', MATCH_SHA, new byte[0])
        assertBundling(false, false, 'both sha-match -> neither bundled')
    }

    @Test
    void subBDiffers_functionalChange_bundled() {
        // subA: sha match -> download. subB: sha differs, no uncommitted changes, and the published
        // copy is functionally different -> bundle.
        writeRootBuild(dev: true, offline: false, shaA: MATCH_SHA, shaB: LOCAL_SHA)
        publish('subA', MATCH_SHA, new byte[0])
        publish('subB', MATCH_SHA, differentSubB())
        assertBundling(false, true, 'functional difference -> bundle subB')
    }

    @Test
    void subBDiffers_onlySigningChanged_downloaded() {
        // subA: sha match -> download. subB: sha differs, no uncommitted changes, and the published
        // copy differs only by JAR-signing entries -> treated as equivalent -> download (not bundled).
        writeRootBuild(dev: true, offline: false, shaA: MATCH_SHA, shaB: LOCAL_SHA)
        runner(':subB:jar').build() // produce the local subB jar first
        publish('subA', MATCH_SHA, new byte[0])
        publish('subB', MATCH_SHA, signedVariantOfSubB())
        assertBundling(false, false, 'signing-only difference -> download subB')
    }

    @Test
    void subBDiffers_uncommitted_bundled_despiteFunctionallySame() {
        // subA: sha match -> download. subB: sha differs, and its published copy is functionally
        // IDENTICAL to the local build (only JAR-signing entries differ). Without a signal, step 6
        // would say "download". But subB reports uncommitted changes, so step 5 fires first and forces
        // a bundle. This isolates the uncommitted-changes branch: it is the identical remote as the
        // signing-only scenario above, differing only by the uncommitted signal.
        writeRootBuild(dev: true, offline: false, shaA: MATCH_SHA, shaB: LOCAL_SHA)
        runner(':subB:jar').build() // produce the local subB jar first
        publish('subA', MATCH_SHA, new byte[0])
        publish('subB', MATCH_SHA, signedVariantOfSubB()) // functionally same as the local build

        def result = runner('-PfakeUncommitted=true', 'installerJar').build()
        assertEquals(TaskOutcome.SUCCESS, result.task(':installerJar').outcome)
        assertFalse(bundled('subA'), 'subA should stay downloaded (sha match)')
        assertTrue(bundled('subB'), 'uncommitted changes must force bundle even when functionally same')
    }

    @Test
    void offline_forcesBundle_evenIfPublished() {
        // Offline: step 1 forces bundling regardless of published state.
        writeRootBuild(dev: true, offline: true, shaA: MATCH_SHA, shaB: MATCH_SHA)
        publish('subA', MATCH_SHA, new byte[0])
        publish('subB', MATCH_SHA, new byte[0])
        assertBundling(true, true, 'offline -> force bundle both')
    }
}
