/*
 * Copyright (c) Forge Development LLC and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */
package net.minecraftforge.forgedev.tasks.publish;

import net.minecraftforge.forgedev.util.MarkdownTable;
import net.minecraftforge.util.hash.HashFunction;
import org.gradle.api.DefaultTask;
import org.gradle.api.provider.ListProperty;
import org.gradle.api.provider.Provider;
import org.gradle.api.provider.Property;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.publish.maven.MavenArtifact;
import org.gradle.api.publish.maven.MavenPublication;
import org.gradle.api.publish.maven.tasks.PublishToMavenRepository;
import org.gradle.api.tasks.Internal;
import org.gradle.api.tasks.OutputFile;
import org.gradle.api.tasks.TaskAction;
import org.gradle.api.tasks.UntrackedTask;
import org.gradle.api.tasks.bundling.AbstractArchiveTask;

import javax.inject.Inject;
import java.io.BufferedWriter;
import java.io.File;
import java.io.IOException;
import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

/// Computes the publish/skip report for *this project's* maven publications and writes it to a
/// single file. That file is exposed as an outgoing artifact (via
/// `ForgeDevExtension.provideFile`) so the root's `publishReport` task can aggregate every
/// project's data without touching any other project's task graph at execution time.
///
/// The data file always contains *two* tables:
/// 1. **Decisions** — one row per publication (`Project | Artifact | Repository | Published |
///    Changed | Decision | Reason`); the publish/skip decision is computed once per publication.
/// 2. **Files** — one row per artifact (`Project | Coordinate | File | SHA1`), so the verbose
///    report can list every file a publication would publish along with its SHA-1.
///
/// Isolated-projects *and* configuration-cache safe: the publication data (group/artifact/
/// version, repository URL, and the resolved local file paths) is captured at *configuration*
/// time into the serializable `getPublications()` property. The `generate()` task action
/// then reads only that captured data (plus `getIsCi()`), never the `Project` or the live
/// task graph, and performs the network check / hashing at execution time.
@UntrackedTask(because = "Its single output is a report-data file consumed by the root's "
    + "publishReport task; the content is derived from remote repository state at execution time "
    + "and is not meant to be cached or tracked.")
public abstract class PublishReportDataTask extends DefaultTask {

    /// A publication's decision-relevant data, captured at configuration time.
    public record PublicationInfo(
        String projectPath, String groupId, String artifactId, String version, String repoUrl,
        File localJar, List<ArtifactInfo> artifacts) implements Serializable {}

    /// A single artifact of a publication: its display name for the File column (`classifier`, or
    /// `classifier@ext`, empty for the default main jar) and the local file used to compute its
    /// SHA-1 for the files table (`null` if no resolvable local file).
    public record ArtifactInfo(String file, File f) implements Serializable {}

    @Internal
    public abstract ListProperty<PublicationInfo> getPublications();

    @Internal
    public abstract Property<Boolean> getIsCi();

    @Internal
    public abstract Property<String> getCheckUrl();

    @Internal
    public abstract Property<File> getBuildDir();

    @OutputFile
    public abstract RegularFileProperty getOutputFile();

    @Inject
    public PublishReportDataTask(Provider<Boolean> isCi) {
        this.getIsCi().convention(isCi);
        this.setGroup("publishing");
        this.setDescription("Computes the publish/skip report rows (one per publication, main artifact) for this project's maven publications.");

        var project = getProject();
        var tasks = project.getTasks();
        var pubs = this.getPublications();

        // Depend on all archive tasks so their outputs are available for hashing.
        this.dependsOn(tasks.withType(AbstractArchiveTask.class));

        // Capture every publication's decision data at configuration time.
        tasks.withType(PublishToMavenRepository.class).all(publishTask -> {
            MavenPublication pub = publishTask.getPublication();
            String repoUrl = publishTask.getRepository().getUrl().toString();
            String groupId = pub.getGroupId();
            String artifactId = pub.getArtifactId();
            String version = pub.getVersion() != null ? pub.getVersion().toString() : project.getVersion().toString();

            File localJar = null;
            var artifacts = new ArrayList<ArtifactInfo>();
            for (MavenArtifact a : pub.getArtifacts()) {
                File file = PublishChanged.resolveFile(a.getFile());

                // Depend on the task(s) that produce this artifact so its output exists by the time we
                // hash it in generate(). This is what makes non-archive artifacts (e.g. the changelog
                // .txt, produced by a plain JavaExec/tool task) get built before the data task runs.
                this.dependsOn(a.getBuildDependencies());

                if (localJar == null && file != null && file.getName().endsWith(".jar")
                    && (a.getClassifier() == null || a.getClassifier().isEmpty()))
                    localJar = file;
                artifacts.add(new ArtifactInfo(fileFor(a.getClassifier(), a.getExtension()), file));
            }
            pubs.add(new PublicationInfo(project.getPath(), groupId, artifactId, version, repoUrl, localJar, artifacts));
        });

        this.getBuildDir().convention(project.getLayout().getBuildDirectory().getAsFile());
        this.getOutputFile().convention(
            project.getLayout().getBuildDirectory().file("reports/publish-report/publish-report.md"));
    }

    @TaskAction
    public void generate() throws IOException {
        boolean ci = this.getIsCi().get();
        String checkUrl = this.getCheckUrl().getOrNull();

        var decisions = new MarkdownTable(ReportFormat.DECISIONS);
        var files = new MarkdownTable(ReportFormat.FILES);
        for (PublicationInfo pub : this.getPublications().get()) {
            // Use the override URL for the check if set, otherwise the publication's own target.
            String effectiveUrl = checkUrl != null ? checkUrl : pub.repoUrl();
            // Compute the publish/skip decision once per publication, then emit its files.
            var result = PublishChanged.isPublished(
                pub.groupId(), pub.artifactId(), pub.version(), effectiveUrl, pub.localJar(), ci, getBuildDir().get());
            String coordinate = pub.groupId() + ":" + pub.artifactId() + ":" + pub.version();

            decisions.addRow(
                pub.projectPath(),
                coordinate,
                effectiveUrl,
                String.valueOf(result.published()),
                String.valueOf(result.functional()),
                result.publish() ? "PUBLISH" : "SKIP",
                result.reason()
            );

            for (ArtifactInfo art : pub.artifacts()) {
                String sha = art.f() != null ? HashFunction.SHA1.sneakyHash(art.f()) : "n/a";
                files.addRow(pub.projectPath(), coordinate, art.file(), sha);
            }
        }

        var out = getOutputFile().get().getAsFile();
        out.getParentFile().mkdirs();
        try (BufferedWriter w = Files.newBufferedWriter(out.toPath(), StandardCharsets.UTF_8)) {
            w.write(decisions.render());
            w.write("\n\n");
            w.write(files.render());
        }
    }

    /// The File column value for an artifact: the classifier when it has one, the extension when it
    /// is not the default `jar`, and both joined with `@` otherwise. Empty for the default main jar.
    private static String fileFor(String classifier, String ext) {
        boolean hasClass = classifier != null && !classifier.isEmpty();
        boolean isJar = ext == null || ext.isEmpty() || ext.equals("jar");
        if (!hasClass && isJar)
            return "";
        var parts = new ArrayList<String>();
        if (hasClass)
            parts.add(classifier);
        if (!isJar && ext != null && !ext.isEmpty())
            parts.add(ext);
        return String.join("@", parts);
    }
}
