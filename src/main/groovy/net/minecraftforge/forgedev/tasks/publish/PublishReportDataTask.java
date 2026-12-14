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

/// Computes the publish/skip report rows for *this project's* maven publications and writes
/// them to a single file. That file is exposed as an outgoing artifact (via
/// `ForgeDevExtension.provideFile`) so the root's `publishReport` task can aggregate
/// every project's rows without touching any other project's task graph at execution time.
///
/// One row is emitted per *published artifact* (main jar, sources, changelog, pom, module,
/// ...), each carrying the artifact's local file name and its SHA-1. The publish/skip decision is
/// computed once per publication and repeated on each of that publication's artifact rows.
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

    /// One published artifact's file and maven coordinates, captured at configuration time.
    public record ArtifactInfo(File file, String classifier, String extension) implements Serializable {}

    @Internal
    public abstract ListProperty<PublicationInfo> getPublications();

    @Internal
    public abstract Property<Boolean> getIsCi();

    @Internal
    public abstract Property<File> getBuildDir();

    @OutputFile
    public abstract RegularFileProperty getOutputFile();

    @Inject
    public PublishReportDataTask(Provider<Boolean> isCi) {
        this.getIsCi().convention(isCi);
        this.setGroup("publishing");
        this.setDescription("Computes the publish/skip report rows (per artifact, with SHA-1) for this project's maven publications.");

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

            var artifacts = new ArrayList<ArtifactInfo>();
            File localJar = null;
            for (MavenArtifact a : pub.getArtifacts()) {
                File file = PublishChanged.resolveFile(a.getFile());
                artifacts.add(new ArtifactInfo(file, a.getClassifier(), a.getExtension()));

                // Depend on the task(s) that produce this artifact so its output exists by the time we
                // hash it in generate(). This is what makes non-archive artifacts (e.g. the changelog
                // .txt, produced by a plain JavaExec/tool task) get built before the data task runs.
                this.dependsOn(a.getBuildDependencies());

                if (localJar == null && file != null && file.getName().endsWith(".jar")
                    && (a.getClassifier() == null || a.getClassifier().isEmpty()))
                    localJar = file;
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

        var table = new MarkdownTable(ReportFormat.HEADER);
        for (PublicationInfo pub : this.getPublications().get()) {
            // Decision is a publication-level property; compute it once and repeat on each artifact row.
            var result = PublishChanged.isPublished(
                pub.groupId(), pub.artifactId(), pub.version(), pub.repoUrl(), pub.localJar(), ci, getBuildDir().get());

            for (ArtifactInfo a : pub.artifacts()) {
                File file = a.file();
                var sha1 = (file != null && file.exists()) ? HashFunction.SHA1.hash(file) : "n/a";
                table.addRow(
                    pub.projectPath(),
                    pub.artifactId(),
                    file != null ? file.getName() : deriveFileName(pub.artifactId(), pub.version(), a),
                    pub.version(),
                    sha1,
                    pub.repoUrl(),
                    String.valueOf(result.published()),
                    String.valueOf(result.functional()),
                    result.publish() ? "PUBLISH" : "SKIP",
                    result.reason()
                );
            }
        }

        var out = getOutputFile().get().getAsFile();
        out.getParentFile().mkdirs();
        try (BufferedWriter w = Files.newBufferedWriter(out.toPath(), StandardCharsets.UTF_8)) {
            w.write(table.render());
        }
    }

    /// Fallback artifact file name when the concrete file could not be resolved at configuration time:
    /// the standard maven layout `<artifactId>-<version>[-<classifier>].<extension>`.
    private static String deriveFileName(String artifactId, String version, ArtifactInfo a) {
        var classifier = a.classifier();
        var extension = a.extension();
        return artifactId + "-" + version
            + (classifier != null && !classifier.isEmpty() ? "-" + classifier : "")
            + (extension != null && !extension.isEmpty() ? "." + extension : "");
    }
}
