/*
 * Copyright (c) Forge Development LLC and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */
package net.minecraftforge.forgedev.tasks.publish;

import net.minecraftforge.forgedev.util.ArtifactCompare;
import org.gradle.api.Project;
import org.gradle.api.Task;
import org.gradle.api.file.RegularFile;
import org.gradle.api.provider.Provider;
import org.gradle.api.publish.maven.MavenArtifact;
import org.gradle.api.publish.maven.MavenPublication;
import org.gradle.api.publish.maven.tasks.PublishToMavenRepository;
import org.gradle.api.tasks.TaskProvider;
import org.gradle.api.tasks.bundling.AbstractArchiveTask;

import org.jspecify.annotations.Nullable;

import java.io.File;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

/// The single source of truth for the publish/skip decision applied by `PublishHelper`.
///
/// Both the `onlyIf` predicate (via `ForgeDevExtension`) and the `publishReport`
/// table route through the pure-data `isPublished(String, String, String, String, File, boolean, File)`
/// so the two can never diverge.
///
/// That core method is *configuration-cache and isolated-projects safe*: it takes only
/// serializable data (strings and a local jar `File`) and does the network/existence check and
/// functional comparison at execution time. The `MavenPublication`/`Project`-based and
/// `PublishToMavenRepository`-based overloads merely resolve that data and delegate, so callers
/// that run at configuration time (tests, the report data task) can keep using the familiar forms.
final class PublishChanged {
    private PublishChanged() {}

    /// The publish/skip decision plus a human readable explanation.
    record Result(boolean publish, boolean published, boolean functional, String reason) {}

    /// Decides whether a publication should be published to a repository right now, and why.
    ///
    /// @param pub     the publication.
    /// @param project the project owning the publication (version fallback and jar-task lookup).
    /// @param repoUrl the repository URL.
    /// @param isCi    whether we are running on CI.
    /// @return the decision and its reason; use `Result.publish()` for the boolean.
    static Result isPublished(MavenPublication pub, Project project, String repoUrl, boolean isCi) {
        String version = pub.getVersion() != null ? pub.getVersion().toString() : project.getVersion().toString();
        return isPublished(pub.getGroupId(), pub.getArtifactId(), version, repoUrl, findLocalJar(pub, project), isCi, project.getBuildDir());
    }

    /// Decides from a `PublishToMavenRepository` task's *own* state, without a
    /// `Project`. Suitable for an `onlyIf` spec that is evaluated at execution time: it only
    /// reads the publish task's publication, repository and artifact files (all part of that task's
    /// serialized state), so it stays configuration-cache compatible.
    ///
    /// @param task the maven publish task being evaluated.
    /// @param isCi whether we are running on CI.
    /// @param checkUrl the repository URL to check for publication status, or `null` to use the
    ///                 task's own repository URL.
    /// @return the decision and its reason.
    static Result isPublished(PublishToMavenRepository task, boolean isCi, @Nullable String checkUrl) {
        var pub = task.getPublication();
        String repoUrl = checkUrl != null ? checkUrl : task.getRepository().getUrl().toString();
        String version = pub.getVersion() != null ? pub.getVersion().toString() : "unknown";
        return isPublished(pub.getGroupId(), pub.getArtifactId(), version, repoUrl, findLocalJar(pub), isCi, task.getProject().getBuildDir());
    }

    /// The core publish/skip decision, expressed in pure data.
    ///
    /// Consolidated from the extension's inline `onlyIf` block so the `onlyIf` predicate
    /// and the `publishReport` table share one implementation:
    /// - Not published yet → publish.
    /// - Published, remote repository, on CI → skip (the CI build that publishes is authoritative).
    /// - Published, local repository or not on CI → publish only if the local build is functionally
    ///   different from the published artifact (timestamps and JAR signing are ignored).
    ///
    /// @param groupId    the publication group id (dots kept; converted to slashes for the URL here).
    /// @param artifactId the publication artifact id.
    /// @param version    the publication version.
    /// @param repoUrl    the repository URL to check against for publication status.
    /// @param localJar   the locally built main jar, or `null` if none could be located.
    /// @param isCi       whether we are running on CI.
    /// @param cacheDir   the directory to cache downloaded remote artifacts in.
    /// @return the decision and its reason.
    static Result isPublished(String groupId, String artifactId, String version, String repoUrl, File localJar, boolean isCi, File cacheDir) {
        String group = groupId.replace('.', '/');
        String base = repoUrl + "/" + group + "/" + artifactId + "/" + version + "/" + artifactId + "-" + version;

        if (!exists(base + ".pom"))
            return new Result(true, false, false, "missing");

        // A remote repository on CI: trust the artifact that was (or will be) published by this pipeline.
        if (!repoUrl.startsWith("file:") && isCi)
            return new Result(false, true, false, "identical");

        // Local repository or not on CI: re-check the actual content.
        if (localJar == null)
            return new Result(true, true, false, "unknown");

        var mavenPath = groupId.replace('.', '/') + "/" + artifactId + "/" + version + "/" + artifactId + "-" + version + ".jar";
        boolean functional = !ArtifactCompare.isFunctionallySame(localJar, base + ".jar", mavenPath, null, cacheDir);
        return new Result(functional, true, functional,
            functional ? "changed" : "identical");
    }

    /// Finds the locally built main jar from a publication's artifacts only (no `Project`).
    /// Prefers the unclassified jar artifact, then any classified jar.
    ///
    /// @param pub the publication.
    /// @return the local jar file, or `null` if none could be located.
    static File findLocalJar(MavenPublication pub) {
        File classifiedFallback = null;
        for (MavenArtifact a : pub.getArtifacts()) {
            File f = resolveFile(a.getFile());
            if (f == null || !f.getName().endsWith(".jar"))
                continue;

            String classifier = a.getClassifier();
            boolean hasClassifier = classifier != null && !classifier.isEmpty();
            if (!hasClassifier)
                return f; // main (unclassified) jar: strongest match
            if (classifiedFallback == null)
                classifiedFallback = f;
        }
        return classifiedFallback;
    }

    /// Finds the locally built main jar for a publication, falling back to the project's `jar`
    /// task when the publication does not expose one.
    ///
    /// @param pub     the publication.
    /// @param project the project owning the publication (used for the `jar` task fallback).
    /// @return the local jar file, or `null` if none could be located.
    static File findLocalJar(MavenPublication pub, Project project) {
        File f = findLocalJar(pub);
        if (f != null)
            return f;
        var jar = project.getTasks().findByName("jar");
        if (jar instanceof AbstractArchiveTask at)
            return at.getArchiveFile().get().getAsFile();
        return null;
    }

    /// Checks if a maven artifact (identified by its POM file path or URL) already exists in a repository.
    ///
    /// @param pomPath the full path or URL to the POM file.
    /// @return true if the artifact exists, false otherwise (or if the check fails).
    private static boolean exists(String pomPath) {
        try {
            URI uri = URI.create(pomPath);
            if ("file".equals(uri.getScheme())) {
                return new File(uri).exists();
            } else if ("http".equals(uri.getScheme()) || "https".equals(uri.getScheme())) {
                var client = HttpClient.newHttpClient();
                var request = HttpRequest.newBuilder(uri).method("HEAD", HttpRequest.BodyPublishers.noBody()).build();
                var response = client.send(request, HttpResponse.BodyHandlers.discarding());
                return response.statusCode() == 200;
            }
        } catch (Exception e) {
            // If we can't check, assume not published (safe default: publish it)
        }
        return false;
    }

    /// Resolves a maven artifact's file reference to a concrete `File`. Gradle may hand out the
    /// reference as a `File`, a `RegularFile`, a `Provider` (possibly nested), a
    /// `TaskProvider`, or a `Task`. This method recursively unwraps all of those.
    ///
    /// Because an archive task's `getArchiveFile()` path is known at configuration time, this
    /// resolves to the (not yet existing) output path without running the task — safe to call at
    /// configuration time (the report data task) or execution time (the `onlyIf` spec).
    ///
    /// @param f the artifact file reference.
    /// @return the resolved file path, or `null` if it cannot be resolved.
    static File resolveFile(Object f) {
        if (f == null)
            return null;
        if (f instanceof File file)
            return file;
        if (f instanceof RegularFile rf)
            return rf.getAsFile();
        if (f instanceof TaskProvider<?> tp) { // TaskProvider extends Provider: check before the generic case
            try {
                return resolveFile(tp.get());
            } catch (Exception e) {
                return null;
            }
        }
        if (f instanceof Task task)
            return resolveTaskOutput(task);
        if (f instanceof Provider<?> p) {
            try {
                return resolveFile(p.get());
            } catch (Exception e) {
                return null;
            }
        }
        return null;
    }

    /// Extracts the output file from a task. Supports `AbstractArchiveTask` (jar, zip, war, etc.)
    /// and falls back to reflection for any task exposing a `getArchiveFile()` method.
    private static File resolveTaskOutput(Task task) {
        if (task instanceof AbstractArchiveTask at) {
            try {
                return at.getArchiveFile().get().getAsFile();
            } catch (Exception e) {
                return null;
            }
        }
        try {
            var method = task.getClass().getMethod("getArchiveFile");
            Object result = method.invoke(task);
            if (result instanceof Provider<?> p)
                return resolveFile(p.get());
            if (result instanceof RegularFile rf)
                return rf.getAsFile();
            if (result instanceof File file)
                return file;
        } catch (Exception ignored) {
            // Not an archive task
        }
        return null;
    }
}
