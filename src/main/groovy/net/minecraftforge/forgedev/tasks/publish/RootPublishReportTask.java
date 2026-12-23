/*
 * Copyright (c) Forge Development LLC and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */
package net.minecraftforge.forgedev.tasks.publish;

import net.minecraftforge.forgedev.ForgeDevExtension;
import net.minecraftforge.forgedev.util.MarkdownTable;
import org.gradle.api.DefaultTask;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.provider.Property;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.InputFiles;
import org.gradle.api.tasks.Internal;
import org.gradle.api.tasks.PathSensitive;
import org.gradle.api.tasks.PathSensitivity;
import org.gradle.api.tasks.SkipWhenEmpty;
import org.gradle.api.tasks.TaskAction;
import org.gradle.api.tasks.UntrackedTask;

import java.io.BufferedWriter;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/// Prints a report describing, for every maven publication in its scope, whether it will be
/// published and why. It reads each project's `publishReportData` file, which contains two
/// tables (per-publication **decisions** and per-artifact **files** with their SHA-1), and
/// renders from them:
///
/// - By default a concise table with one row per project (project, coordinate, and an `x` in
///   the Published column when the final decision is to publish it).
/// - With `getVerbose()` (or `-PpublishReportVerbose`) the two tables are printed as-is: the
///   decisions table (one row per publication) followed by the files table (one row per artifact,
///   each with its File and SHA-1).
///
/// By default it reports the report-data file of the project it lives on (see
/// `includeSubProjects()` to widen the scope to that project's sub-projects). It does not touch
/// any other project's task graph: sub-project data is exchanged as files through the
/// `provideFile`/`consumeFile` outgoing-configuration helpers, so the feature stays
/// isolated-projects compatible. The decision for each row is already computed by that project's
/// `PublishReportDataTask`; this task only aggregates and formats.
@UntrackedTask(because = "Debugging/reporting helper: it reads each project's publish-report data file "
    + "(exchanged as an artifact) and prints one or two tables. It has no meaningful outputs and is "
    + "not meant to be cached or tracked; it is intentionally excluded from task tracking.")
public abstract class RootPublishReportTask extends DefaultTask {
    private boolean subProjectsIncluded;

    /// The file that receives the coordinate of every publication decided `PUBLISH` (one per line),
    /// so a CI workflow can surface them (e.g. in the Discord notification).
    @Internal
    public abstract RegularFileProperty getPublishedFile();

    /// When true, print the full per-artifact table (bundling all artifacts of each coordinate and
    /// showing a File column and SHA-1) instead of the concise one-row-per-project table.
    @Input
    public abstract Property<Boolean> getVerbose();

    public RootPublishReportTask() {
        this.setGroup("publishing");
        this.setDescription("Reports which maven publications (across all projects) will be published and why.");
        this.getVerbose().convention(false);
        this.getPublishedFile().convention(
            getProject().getLayout().getBuildDirectory().file("reports/publish-report/published.txt"));
    }

    @InputFiles
    @SkipWhenEmpty
    @PathSensitive(PathSensitivity.NONE)
    public abstract ConfigurableFileCollection getReportFiles();

    /// Add every sub-project of this task's project to the report. The sub-project report files are
    /// pulled in through the `consumeFile` outgoing-configuration bridge (isolated-projects safe),
    /// which requires the `ForgeDevExtension` to already be applied to this project.
    ///
    /// No-op if there are no sub-projects or if it has already been applied. Call this during
    /// configuration (e.g. in a `configure {}` block).
    void includeSubProjects() {
        if (this.subProjectsIncluded)
            return;
        this.subProjectsIncluded = true;

        var project = getProject();
        var subProjects = project.getSubprojects();
        if (subProjects.isEmpty())
            return;

        var ext = project.getExtensions().findByType(ForgeDevExtension.class);
        if (ext == null)
            throw new IllegalStateException("includeSubProjects() requires the forgedev extension on " + project.getPath());
        for (var sub : subProjects)
            getReportFiles().from(ext.consumeFile("publishReport", sub).get());
    }

    @TaskAction
    public void report() throws IOException {
        var decisions = new ArrayList<String[]>();
        var files = new ArrayList<String[]>();
        for (var file : getReportFiles()) {
            var data = ReportFormat.read(file);
            decisions.addAll(data.decisions());
            files.addAll(data.files());
        }

        // Emit the coordinate of every publication decided `PUBLISH` (one per line) for downstream
        // consumers (e.g. the CI Discord notification). Written even when empty so the file always
        // exists after the task runs. Coordinates are deduplicated.
        var published = new LinkedHashSet<String>();
        for (var row : decisions)
            if (row.length > 5 && "PUBLISH".equals(row[5])) // Decision column
                published.add(row[1]);                       // Artifact/coordinate column
        writePublished(new ArrayList<>(published));

        if (decisions.isEmpty()) {
            getLogger().lifecycle("publishReport: no maven publications to report");
            return;
        }

        // Map repository URLs to short names ("repo", "repo2", ...) used by the verbose table.
        var nameByUrl = new LinkedHashMap<String, String>();
        for (var row : decisions) {
            var url = row.length > 2 ? row[2] : null;
            if (url == null || url.isEmpty() || nameByUrl.containsKey(url))
                continue;
            nameByUrl.put(url, nameByUrl.size() == 0 ? "repo" : "repo" + (nameByUrl.size() + 1));
        }

        var log = getLogger();
        if (this.getVerbose().get()) {
            log.lifecycle(renderVerbose(decisions, files, nameByUrl));
            if (!nameByUrl.isEmpty()) {
                log.lifecycle("");
                log.lifecycle("Repositories:");
                nameByUrl.forEach((url, name) -> log.lifecycle(" - " + name + ": " + url));
            }
        } else {
            log.lifecycle(renderConcise(decisions));
        }
    }

    /// The concise report: one row per project, with the coordinate and a marker in the
    /// Publish column when the publication will be published.
    private String renderConcise(List<String[]> decisions) {
        var table = new MarkdownTable("Coordinate", "Publish");
        var seen = new LinkedHashSet<String>();
        for (var row : decisions) {
            // row: [Project, Artifact, Repository, Published, Changed, Decision, Reason]
            var key = row[0] + '\u0000' + row[1];
            if (!seen.add(key))
                continue;
            // The Publish column marks the final decision: an x when this publication will be published.
            table.addRow(row[1], "PUBLISH".equals(row[5]) ? "x" : "");
        }
        return table.render();
    }

    /// The verbose report: the two data tables printed as-is, separated by a blank line. First the
    /// decisions table (one row per publication, repository URLs replaced by short names), then the
    /// files table (one row per artifact, with its File and SHA-1).
    private String renderVerbose(List<String[]> decisions, List<String[]> files, Map<String, String> nameByUrl) {
        var dec = new MarkdownTable("Project", "Artifact", "Repository", "Published", "Changed", "Decision", "Reason");
        for (var d : decisions) {
            // d: [Project, Artifact, Repository, Published, Changed, Decision, Reason]
            var repo = d.length > 2 && d[2] != null && !d[2].isEmpty() ? nameByUrl.getOrDefault(d[2], d[2]) : "";
            dec.addRow(
                d[0],
                d.length > 1 ? d[1] : "",
                repo,
                d.length > 3 ? d[3] : "",
                d.length > 4 ? d[4] : "",
                d.length > 5 ? d[5] : "",
                d.length > 6 ? d[6] : ""
            );
        }

        // Group file rows by (project, coordinate) so a project's artifacts are laid out together,
        // and only repeat the Project/Coordinate on the group's first row (empty after that).
        var fil = new MarkdownTable("Project", "Coordinate", "File", "SHA1");
        var grouped = new LinkedHashMap<String, List<String[]>>();
        for (var f : files) {
            if (f.length <= 3)
                continue;
            var key = f[0] + '\u0000' + f[1];
            grouped.computeIfAbsent(key, k -> new ArrayList<>()).add(f);
        }
        for (var group : grouped.values()) {
            // Put the default artifact (empty File) first, then the rest in their original order.
            group.sort((a, b) -> (a[2].isEmpty() ? 0 : 1) - (b[2].isEmpty() ? 0 : 1));
            var first = true;
            for (var f : group) {
                fil.addRow(
                    first ? f[0] : "",
                    first ? f[1] : "",
                    f[2],
                    f[3]
                );
                first = false;
            }
        }

        return dec.render() + "\n\n" + fil.render();
    }

    private void writePublished(List<String> coordinates) throws IOException {
        var out = getPublishedFile().get().getAsFile();
        out.getParentFile().mkdirs();
        try (BufferedWriter w = Files.newBufferedWriter(out.toPath(), StandardCharsets.UTF_8)) {
            for (var c : coordinates)
                w.write(c + '\n');
        }
    }
}
