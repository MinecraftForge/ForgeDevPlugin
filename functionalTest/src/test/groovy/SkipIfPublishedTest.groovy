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

import static org.junit.jupiter.api.Assertions.*

/// Integration tests for `forgedev.publishHelper()`'s publish/skip behavior.
///
/// Layout: a root project plus two sub-projects (`subA`, `subB`), all publishing to a
/// local `file://` maven repository. The publish/skip decision is made by the plugin, so these
/// tests drive the real `publish` tasks and assert on their outcome.
class SkipIfPublishedTest {

    @TempDir
    Path projectDir

    private Path repoDir

    @BeforeEach
    void setup() {
        repoDir = projectDir.resolve('repo')
        repoDir.toFile().mkdirs()

        // settings.gradle
        projectDir.resolve('settings.gradle').text = '''
rootProject.name = 'skip-test'
include 'subA'
include 'subB'
'''

        // Root build.gradle
        projectDir.resolve('build.gradle').text = '''
plugins {
    id 'java'
    id 'maven-publish'
    id 'net.minecraftforge.forgedev'
}

group = 'com.test'
version = '1.0'

java {
    withSourcesJar()
    withJavadocJar()
}

dependencies {
    implementation project(':subA')
    implementation project(':subB')
}

publishing {
    publications {
        maven(MavenPublication) {
            from components.java
        }
    }
    repositories {
        maven {
            url = new File(projectDir, 'repo').toURI().toString()
        }
    }
}

forgedev.publishHelper().allUnpublished()
forgedev.publishHelper().getReport()

subprojects {
    apply plugin: 'net.minecraftforge.forgedev'
    afterEvaluate {
        forgedev.publishHelper().allUnpublished()
    }
}
'''

        // subA
        projectDir.resolve('subA').toFile().mkdirs()
        projectDir.resolve('subA/build.gradle').text = subProjectBuild
        projectDir.resolve('subA/src/main/java/A.java').toFile().getParentFile().mkdirs()
        projectDir.resolve('subA/src/main/java/A.java').text = 'public class A { public String v() { return "1"; } }'

        // subB
        projectDir.resolve('subB').toFile().mkdirs()
        projectDir.resolve('subB/build.gradle').text = subProjectBuild
        projectDir.resolve('subB/src/main/java/B.java').toFile().getParentFile().mkdirs()
        projectDir.resolve('subB/src/main/java/B.java').text = 'public class B { public String v() { return "1"; } }'
    }

    private static final String subProjectBuild = '''
plugins {
    id 'java'
    id 'maven-publish'
}
group = 'com.test'
version = '1.0'
java {
    withSourcesJar()
    withJavadocJar()
}
publishing {
    publications {
        maven(MavenPublication) { from components.java }
    }
    repositories {
        maven { url = new File(rootProject.projectDir, 'repo').toURI().toString() }
    }
}
'''

    private GradleRunner runner(String... tasks) {
        def args = ['--console=plain', *tasks] as String[]
        GradleRunner.create()
                .withProjectDir(projectDir.toFile())
                .withPluginClasspath()
                .withArguments(args)
    }

    private Path artifactDir(String project, String version) {
        return repoDir.resolve('com').resolve('test').resolve(project).resolve(version)
    }

    private boolean published(Path dir, String project, String version) {
        return artifactDir(project, version).resolve(project + '-' + version + '.pom').toFile().exists()
    }

    @Test
    void initialPublish_allPublished() {
        def result = runner('publish').build()

        assertEquals(TaskOutcome.SUCCESS, result.task(':publishMavenPublicationToMavenRepository').outcome)
        assertEquals(TaskOutcome.SUCCESS, result.task(':subA:publishMavenPublicationToMavenRepository').outcome)
        assertEquals(TaskOutcome.SUCCESS, result.task(':subB:publishMavenPublicationToMavenRepository').outcome)

        assertTrue(published(repoDir, 'skip-test', '1.0'), 'root artifact should be in the repo')
        assertTrue(published(repoDir, 'subA', '1.0'), 'subA artifact should be in the repo')
        assertTrue(published(repoDir, 'subB', '1.0'), 'subB artifact should be in the repo')
    }

    @Test
    void secondPublish_allSkipped() {
        runner('publish').build() // publish everything at 1.0

        def result = runner('publish').build() // nothing changed -> all identical -> skip

        assertEquals(TaskOutcome.SKIPPED, result.task(':publishMavenPublicationToMavenRepository').outcome)
        assertEquals(TaskOutcome.SKIPPED, result.task(':subA:publishMavenPublicationToMavenRepository').outcome)
        assertEquals(TaskOutcome.SKIPPED, result.task(':subB:publishMavenPublicationToMavenRepository').outcome)
    }

    @Test
    void versionBump_onlyChangedPublished() {
        runner('publish').build() // everything at 1.0

        // Bump root and subB to 1.1 (subA stays at 1.0)
        projectDir.resolve('build.gradle').text =
            projectDir.resolve('build.gradle').getText('UTF-8').replaceFirst("version = '1.0'", "version = '1.1'")
        projectDir.resolve('subB/build.gradle').text =
            projectDir.resolve('subB/build.gradle').getText('UTF-8').replaceFirst("version = '1.0'", "version = '1.1'")

        def result = runner('publish').build()

        // New versions are not in the repo yet -> publish
        assertEquals(TaskOutcome.SUCCESS, result.task(':publishMavenPublicationToMavenRepository').outcome)
        assertEquals(TaskOutcome.SUCCESS, result.task(':subB:publishMavenPublicationToMavenRepository').outcome)
        // subA is still at 1.0, already published and identical -> skip
        assertEquals(TaskOutcome.SKIPPED, result.task(':subA:publishMavenPublicationToMavenRepository').outcome)
    }

    @Test
    void functionalChange_sameVersion_publishesChangedOnly() {
        runner('publish').build() // everything at 1.0, published

        // Change subB's source so its jar content changes, keeping the same version (1.0)
        projectDir.resolve('subB/src/main/java/B.java').text = 'public class B { public String v() { return "2"; } }'

        def result = runner('publish').build()

        // subB's jar is now functionally different from the published one -> publish
        assertEquals(TaskOutcome.SUCCESS, result.task(':subB:publishMavenPublicationToMavenRepository').outcome)
        // subA and the root are unchanged and identical to what is published -> skip
        assertEquals(TaskOutcome.SKIPPED, result.task(':subA:publishMavenPublicationToMavenRepository').outcome)
        assertEquals(TaskOutcome.SKIPPED, result.task(':publishMavenPublicationToMavenRepository').outcome)
    }

    @Test
    void publishReport_conciseShowsOneRowPerProject() {
        def result = runner('publish').build()
        def out = result.output

        // Concise report: one row per project with the coordinate and a Publish marker,
        // and no per-artifact Project/File columns.
        assertTrue(out.contains('| Coordinate'), 'expected the Coordinate column header')
        assertTrue(out.contains('| Publish'), 'expected the Publish column header')
        assertFalse(out.contains('| Published'), 'the concise header should be Publish, not Published')
        assertTrue(out.contains('skip-test'), 'expected the root row')
        assertTrue(out.contains('subA'), 'expected the subA row')
        assertTrue(out.contains('subB'), 'expected the subB row')
        // The concise table is one row per project and carries no per-artifact File column.
        assertFalse(out.contains('| File'), 'the concise table should not have a File column')
    }

    @Test
    void publishReport_verboseShowsFullTable() {
        def result = runner('publish', '-PpublishReportVerbose').build()
        def out = result.output

        // The verbose report prints two tables: the decisions table and the files table.
        // Decisions table headers.
        assertTrue(out.contains('| Repository'), 'expected the Repository column header')
        assertTrue(out.contains('| Decision'), 'expected the Decision column header')
        assertTrue(out.contains('| Reason'), 'expected the Reason column header')
        // Files table headers.
        assertTrue(out.contains('| Project'), 'expected the Project column header')
        assertTrue(out.contains('| Coordinate'), 'expected the Coordinate column header')
        assertTrue(out.contains('| File'), 'expected the File column header')
        // First publish: nothing is published yet, so every row is PUBLISH / missing.
        assertTrue(out.contains('PUBLISH'), 'expected PUBLISH decisions in the verbose report')
        assertTrue(out.contains('missing'), 'expected the "missing" reason')
        assertTrue(out.contains('com.test:skip-test:1.0'), 'expected the root coordinate')
        // The files table lists the non-default artifacts of each publication.
        assertTrue(out.contains('sources'), 'expected the sources classifier row')
        assertTrue(out.contains('javadoc'), 'expected the javadoc classifier row')

        // Verbose prints two tables (decisions + files), so there are two 'Project' header rows;
        // the old combined single table had only one.
        def projectHeaderCount = out.readLines().count { it.trim().startsWith('| Project') }
        assertTrue(projectHeaderCount >= 2, "expected two tables (decisions + files) but found ${projectHeaderCount} 'Project' header row(s)")
    }

    @Test
    void publishReport_verboseShowsSkipWhenIdentical() {
        runner('publish').build() // publish everything
        def result = runner('publish', '-PpublishReportVerbose').build() // identical -> skip

        def out = result.output
        assertTrue(out.contains('SKIP'), 'expected SKIP decisions in the second verbose report')
        assertTrue(out.contains('identical'), 'expected the "identical" reason')
    }

    /// First publish (nothing in the repo yet): every row is PUBLISH, so `published.txt`
    /// carries the main-artifact coordinate of each project.
    @Test
    void publishReport_writesPublishedCoordinates() {
        runner('publishReport').build()

        def published = projectDir.resolve('build/reports/publish-report/published.txt').toFile()
        assertTrue(published.exists(), 'publishReport should write published.txt')
        def lines = published.text.readLines().findAll { it.trim() }
        assertEquals(
            ['com.test:skip-test:1.0', 'com.test:subA:1.0', 'com.test:subB:1.0'].sort(),
            lines.sort(),
            'expected all three main artifacts flagged for publishing, got:\n' + published.text)
    }

    /// Once everything is published and identical, the report has no PUBLISH rows, so
    /// `published.txt` exists but is empty.
    @Test
    void publishReport_emptyWhenAllPublished() {
        runner('publish').build() // publish everything at 1.0
        runner('publishReport').build() // now identical -> all SKIP

        def published = projectDir.resolve('build/reports/publish-report/published.txt').toFile()
        assertTrue(published.exists(), 'publishReport should still write published.txt (empty)')
        def lines = published.text.readLines().findAll { it.trim() }
        assertTrue(lines.isEmpty(), 'expected no artifacts flagged for publishing, got:\n' + published.text)
    }

    /// Reproduces the fmlcore changelog bug: a publication artifact produced by a *non-archive*
    /// task (exactly the shape of the changelog `.txt`: `publication.artifact(task.map{...})
    /// { it.builtBy(task) }`). `publishReportData` must build that artifact before hashing it, so
    /// its SHA-1 must be real (not `n/a`). Run from a clean build directory with the configuration
    /// cache enabled to also prove the captured publication records serialize.
    @Test
    void publishReportData_buildsNonArchiveArtifact_cleanBuild_configCache() {
        // Add a non-archive task producing a publication artifact, mirroring the changelog wiring.
        def rootBuild = projectDir.resolve('build.gradle')
        rootBuild.text = rootBuild.getText('UTF-8') + '''

def writeChangelog = tasks.register('writeChangelog') {
    def out = layout.buildDirectory.file('changelog.txt')
    outputs.file(out)
    doLast { out.get().asFile.text = 'changelog for root project' }
}
publishing {
    publications {
        maven {
            artifact(writeChangelog.map { it.outputs.files.singleFile }) {
                builtBy(writeChangelog)
                classifier = 'changelog'
                extension = 'txt'
            }
        }
    }
}
'''

        // Start from a clean build dir so we prove the data task's dependencies build the artifact.
        projectDir.resolve('build').toFile().deleteDir()

        // A successful run with --configuration-cache also proves the captured records serialize.
        runner(':publishReportData', '--configuration-cache').build()

        // The non-archive artifact must have been built before the data task ran (it hashes the jar).
        def changelog = projectDir.resolve('build/changelog.txt').toFile()
        assertTrue(changelog.exists(), 'publishReportData must build the changelog (a non-archive artifact) before it runs')

        // The data file should carry the publication's main-artifact row.
        def dataFile = projectDir.resolve('build/reports/publish-report/publish-report.md').toFile()
        assertTrue(dataFile.exists(), 'publishReportData should write its data file')
        def row = dataFile.text.readLines().find { it.contains('com.test:skip-test:1.0') }
        assertNotNull(row, 'expected the root main-artifact row in:\n' + dataFile.text)

        // A second run must succeed (configuration cache is reusable).
        runner(':publishReportData', '--configuration-cache').build()
    }
}
