/*
 * Copyright (c) Forge Development LLC and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */
package net.minecraftforge.forgedev.tasks.publish;

import net.minecraftforge.forgedev.ForgeDevExtension;
import net.minecraftforge.forgedev.util.MarkdownTable;
import org.gradle.api.DefaultTask;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.tasks.InputFiles;
import org.gradle.api.tasks.PathSensitive;
import org.gradle.api.tasks.PathSensitivity;
import org.gradle.api.tasks.SkipWhenEmpty;
import org.gradle.api.tasks.TaskAction;
import org.gradle.api.tasks.UntrackedTask;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

/// Prints a single table describing, for every maven publication in its scope, whether it will be
/// published and why.
///
/// By default it reports the report-data file of the project it lives on (see
/// `includeSubProjects()` to widen the scope to that project's sub-projects). It does not touch
/// any other project's task graph: sub-project rows are exchanged as files through the
/// `provideFile`/`consumeFile` outgoing-configuration helpers, so the feature stays
/// isolated-projects compatible. The decision for each row is already computed by that project's
/// `PublishReportDataTask`; this task only aggregates and formats.
@UntrackedTask(because = "Debugging/reporting helper: it reads each project's publish-report data file "
    + "(exchanged as an artifact) and prints one table. It has no meaningful outputs and is not meant "
    + "to be cached or tracked; it is intentionally excluded from task tracking.")
public abstract class RootPublishReportTask extends DefaultTask {
    private boolean subProjectsIncluded;

    public RootPublishReportTask() {
        this.setGroup("publishing");
        this.setDescription("Reports which maven publications (across all projects) will be published and why.");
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
        var rows = new ArrayList<String[]>();
        for (var file : getReportFiles())
            rows.addAll(readRows(file));

        if (rows.isEmpty()) {
            getLogger().lifecycle("publishReport: no maven publications to report");
            return;
        }

        // Merge all data rows under a single header and render one combined padded markdown table.
        var table = new MarkdownTable(ReportFormat.HEADER);
        table.addRows(rows);
        var log = getLogger();
        log.lifecycle("Publish report");
        log.lifecycle(table.render());
    }

    private static List<String[]> readRows(File file) throws IOException {
        var out = new ArrayList<String[]>();
        if (!file.exists())
            return out;
        try (BufferedReader r = Files.newBufferedReader(file.toPath(), StandardCharsets.UTF_8)) {
            String line;
            while ((line = r.readLine()) != null) {
                if (line.isBlank())
                    continue;
                if (ReportFormat.isSeparator(line))
                    continue; // skip each file's separator row
                var cells = ReportFormat.decode(line);
                if (ReportFormat.isHeader(cells))
                    continue; // skip each file's header row
                out.add(cells);
            }
        }
        return out;
    }
}
