/*
 * Copyright (c) Forge Development LLC and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */
package net.minecraftforge.forgedev.tasks.publish;

import net.minecraftforge.forgedev.ForgeDevExtension;
import org.gradle.api.Project;
import org.gradle.api.Task;
import org.gradle.api.provider.Provider;
import org.gradle.api.publish.maven.MavenPublication;
import org.gradle.api.publish.maven.tasks.PublishToMavenRepository;
import org.gradle.api.specs.Spec;
import org.gradle.api.tasks.TaskProvider;
import org.jspecify.annotations.Nullable;

import javax.inject.Inject;

/// A lazy, per-project helper for the "skip if already published (and unchanged)" feature and its
/// report. Obtained from `forgedev.publishHelper()`.
///
/// Every task is registered lazily (as a `TaskProvider`), matching the rest of the
/// `ForgeDevExtension`. The publish/skip decision itself lives in
/// `PublishChanged.isPublished(...)` so the `onlyIf` predicate and the `publishReport`
/// table share one implementation and never diverge.
///
/// All of this is isolated-projects safe: it only touches the project it was created on, and the
/// cross-project data (the report rows) is exchanged as files through the extension's
/// `provideFile`/`consumeFile` outgoing-configuration bridge.
public class PublishHelper {
    private final ForgeDevExtension ext;
    private final Project project;
    private final Provider<Boolean> isCi;

    private @Nullable String checkUrl;

    private @Nullable TaskProvider<PublishReportDataTask> data;
    private @Nullable TaskProvider<RootPublishReportTask> report;

    @Inject
    public PublishHelper(ForgeDevExtension ext, Project project, Provider<Boolean> isCi) {
        this.ext = ext;
        this.project = project;
        this.isCi = isCi;
    }

    /// Sets the repository URL used for the "is it already published?" check.
    /// When set, both the `onlyIf` skip logic and the publish report check this URL
    /// instead of the publish target repository.
    ///
    /// Must be called before `allUnpublished()` or `getData()` to take effect.
    public void setCheckUrl(String url) {
        this.checkUrl = url;
    }

    @Nullable
    String getCheckUrl() {
        return this.checkUrl;
    }

    /// Returns the `Spec` implementing the publish/skip decision, for applying to a
    /// *specific* publish task: `task.onlyIf(forgedev.publishHelper().getUnpublished())`.
    ///
    /// Non-maven-publish tasks always pass (return `true`), so the spec is safe to apply broadly.
    public Spec<Task> getUnpublished() {
        var isCi = this.isCi;
        var checkUrl = this.checkUrl;
        return task -> {
            if (!(task instanceof PublishToMavenRepository pubTask))
                return true; // not a maven publish task; let it run
            // Derives everything from the publish task's own state (no Project), so the spec stays
            // configuration-cache compatible even though it is evaluated at execution time.
            return PublishChanged.isPublished(pubTask, isCi.get(), checkUrl).publish();
        };
    }

    /// Applies the publish/skip decision to *every* maven publish task on this project and
    /// registers this project's `publishReportData` task so the report has a row for it.
    ///
    /// This is the "turn the feature on" call for a project. It is idempotent: the `onlyIf`
    /// predicate is applied once per task and the data task is registered at most once.
    public void allUnpublished() {
        this.project.getTasks().withType(PublishToMavenRepository.class).configureEach(task -> task.onlyIf(getUnpublished()));
        getData();
    }

    /// Returns this project's `publishReportData` task (registering it lazily on first use). Its
    /// output file is exposed as an outgoing artifact named `publishReport` so a report task can
    /// consume it, and the maven publish tasks on this project are ordered to run *after* it so
    /// the report always reflects the pre-publish state.
    public TaskProvider<PublishReportDataTask> getData() {
        if (this.data == null) {
            this.data = this.project.getTasks().register("publishReportData", PublishReportDataTask.class, this.isCi);
            if (this.checkUrl != null)
                this.data.configure(task -> task.getCheckUrl().convention(this.checkUrl));
            // Expose the output file as an artifact; the provider keeps the task as a build dependency.
            this.ext.provideFile("publishReport", this.data.flatMap(PublishReportDataTask::getOutputFile));
            // The publish tasks must run after the data task so the report reads the pre-publish state.
            this.project.getTasks().withType(PublishToMavenRepository.class).configureEach(task -> task.mustRunAfter(this.data));
        }
        return this.data;
    }

    /// Returns the `publishReport` task on this project (registering it lazily on first use).
    ///
    /// By default it reports *this* project's own data. When the task lives on the root project
    /// it automatically calls `includeSubProjects()` so it also covers every
    /// sub-project; on a non-root project call `includeSubProjects()` to opt in to its sub-projects.
    ///
    /// The task is wired into the project's `publish` lifecycle task (when one exists) so running
    /// `publish` also shows the report. Ordering is guaranteed by `getData()` (the publish
    /// tasks run after the data task), so the table reflects the pre-publish state.
    public TaskProvider<RootPublishReportTask> getReport() {
        if (this.report == null) {
            this.report = this.project.getTasks().register("publishReport", RootPublishReportTask.class, task -> {
                // By default, report this project's own data.
                task.getReportFiles().from(getData().flatMap(PublishReportDataTask::getOutputFile));
                // Print the full per-artifact table when the property is set.
                if (this.project.hasProperty("publishReportVerbose"))
                    task.getVerbose().set(true);
                // Automatically include sub-projects when the report lives on the root project.
                if (this.project == this.project.getRootProject())
                    task.includeSubProjects();
            });

            // Running 'publish' should also show the report (it reads the pre-publish state, ordered via getData()).
            if (this.project.getTasks().getNames().contains("publish"))
                this.project.getTasks().named("publish").configure(task -> task.dependsOn(this.report));
        }
        return this.report;
    }
}
