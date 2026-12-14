/*
 * Copyright (c) Forge Development LLC and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */
package net.minecraftforge.forgedev.tasks.installer;

import net.minecraftforge.forgedev.legacy.tasks.DownloadDependency;
import net.minecraftforge.forgedev.legacy.values.LibraryInfo;
import net.minecraftforge.forgedev.legacy.values.MinimalResolvedArtifact;
import net.minecraftforge.forgedev.util.ArtifactCompare;
import net.minecraftforge.util.download.DownloadUtils;
import org.gradle.api.Action;
import org.gradle.api.DefaultTask;
import org.gradle.api.Project;
import org.gradle.api.artifacts.Configuration;
import org.gradle.api.file.ArchiveOperations;
import org.gradle.api.file.Directory;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.file.DuplicatesStrategy;
import org.gradle.api.provider.ListProperty;
import org.gradle.api.provider.MapProperty;
import org.gradle.api.provider.Property;
import org.gradle.api.provider.Provider;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.InputFiles;
import org.gradle.api.tasks.PathSensitive;
import org.gradle.api.tasks.PathSensitivity;
import org.gradle.api.tasks.TaskAction;
import org.gradle.api.tasks.TaskProvider;
import org.gradle.work.DisableCachingByDefault;
import org.jetbrains.annotations.ApiStatus;

import javax.inject.Inject;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Map;

@ApiStatus.Internal
@DisableCachingByDefault(because = "The libraries are complex, not sure how to cache them correctly")
public abstract class InstallerJarConfig extends DefaultTask {
    private final Provider<Installer> installer;
    private final TaskProvider<DownloadDependency> base;

    @InputFiles @PathSensitive(PathSensitivity.NONE) public abstract ConfigurableFileCollection getInput();
    @Input public abstract Property<Boolean> getDev();
    @Input public abstract Property<Boolean> getOffline();
    @Input public abstract ListProperty<MinimalResolvedArtifact> getLibraries();
    @Input public abstract MapProperty<String, Boolean> getUncommittedChanges();
    private final Map<Provider<String>, Action<LibraryInfo>> actions = new IdentityHashMap<>();

    @Inject protected abstract ArchiveOperations getArchiveOperations();

    @Inject
    public InstallerJarConfig(Provider<Installer> installer, TaskProvider<DownloadDependency> base) {
        this.installer = installer;
        this.base = base;
        this.getDev().convention(installer.flatMap(Installer::getDev));
        this.getOffline().convention(installer.flatMap(Installer::getOffline));
        // Keyed by artifact name (== sub-project name) so `pack()` can look it up via
        // `resolved.info().art().name()`; `resolveHasUncommittedChanges` matches that same name
        // against the sub-project names. Artifacts that are not sub-projects are left out of the
        // map and are therefore treated as external (always bundled when their sha differs).
        this.getUncommittedChanges().convention(getLibraries().map(list -> {
            var changes = new HashMap<String, Boolean>();
            for (var artifact : list) {
                var name = artifact.info().art().name();
                if (name == null || name.isEmpty())
                    continue;
                var result = resolveHasUncommittedChanges(name);
                if (result != null)
                    changes.put(name, result);
            }
            return changes;
        }));
    }

    @TaskAction
    protected void exec() {
        // Add the base here, so that the buildscript configuration runs first
        installer.get().jar( task -> {
            task.from(getArchiveOperations().zipTree(base.map(DownloadDependency::getOutput)), cfg -> {
                cfg.exclude("META-INF/MANIFEST.MF");
                cfg.setDuplicatesStrategy(DuplicatesStrategy.EXCLUDE);
            });
        });

        // If we are not making an offline installer, and we're on the CI don't check remote, assume we're gunna publish everything
        if (!getOffline().get() && !getDev().get()) {
            //getLogger().lifecycle("Skipping: " + artifact.path);
            return;
        }

        var actions = new HashMap<String, Action<LibraryInfo>>();
        for (var entry : this.actions.entrySet()) {
            actions.put(entry.getKey().get(), entry.getValue());
        }

        var seen = new HashSet<String>();
        // TODO: [ForgeDev][Optimization] Thread this, as it takes 30s/build because of all the network requests
        for (var artifact : getLibraries().get()) {
            var info = LibraryInfo.from(artifact);
            var action = actions.get(artifact.info().name());
            if (action != null)
                action.execute(info);

            // Check for duplicates without pinging remote servers
            if (!seen.add(info.downloads().artifact().path))
                continue;

            pack(artifact, info);
        }
    }

    @ApiStatus.Internal
    public void libraries(Configuration config) {
        this.getInput().from(config);
        this.getLibraries().addAll(MinimalResolvedArtifact.from(getProject(), config));
    }

    @ApiStatus.Internal
    public void library(Provider<MinimalResolvedArtifact> info, Action<LibraryInfo> action) {
        this.getInput().from(info.map(MinimalResolvedArtifact::file));
        this.getLibraries().add(info);
        actions.put(info.map(artifact -> artifact.info().name()), action);
    }

    private void pack(MinimalResolvedArtifact resolved, LibraryInfo info) {
        if (!shouldBundle(resolved, info))
            return;

        var artifact = info.downloads().artifact();
        this.installer.get().getJar().configure(task -> {
            task.from(resolved.file(), spec -> {
                spec.rename(name -> {
                    getLogger().lifecycle("Adding: " + artifact.path);
                    return "maven/" + artifact.path;
                });
                spec.setDuplicatesStrategy(DuplicatesStrategy.EXCLUDE);
            });
        });
    }

    /// Determines whether the given artifact should be bundled into the installer jar.
    /// 1. Offline or non-downloadable → always bundle.
    /// 2. Remote SHA absent → bundle (except Mojang, which is always downloadable).
    /// 3. Local and remote SHA match → already published, download instead.
    /// 4. SHA differs, not a sub-project → bundle (can't reason about provenance).
    /// 5. SHA differs, sub-project with uncommitted changes → bundle.
    /// 6. SHA differs, sub-project clean → compare ignoring timestamps; bundle if functionally different.
    private boolean shouldBundle(MinimalResolvedArtifact resolved, LibraryInfo info) {
        var artifact = info.downloads().artifact();

        // (1) Offline jars and generated (non-downloadable) artifacts are always bundled.
        if (getOffline().get() || artifact.url.isEmpty())
            return true;

        // (2) Local vs remote SHA check.
        var localSha = artifact.sha1;
        var remoteSha = DownloadUtils.tryDownloadString(artifact.url + ".sha1");

        // (3) Remote hash absent → force inclusion (Mojang's maven never serves .sha1 markers).
        if (remoteSha == null)
            return !artifact.url.startsWith("https://libraries.minecraft.net/");

        // (4) Byte-identical to the published artifact → already there, download it.
        if (localSha != null && localSha.equalsIgnoreCase(remoteSha.trim()))
            return false;

        // (5) Bytes differ. Only sub-projects get the extra checks.
        var changes = getUncommittedChanges().get();
        var name = resolved.info().art().name();

        // Not a sub-project → bundle (can't reason about provenance).
        if (!changes.containsKey(name))
            return true;

        // Sub-project with uncommitted changes that would move its version → bundle.
        if (changes.get(name))
            return true;

        // (6) No pending changes; compare ignoring timestamps.
        return !ArtifactCompare.isFunctionallySame(resolved.file(), artifact.url, resolved.info().path(), remoteSha, getProject().getBuildDir());
    }

    /// Returns `true`/`false` when the name corresponds to a sub-project, indicating
    /// whether it has uncommitted changes that count toward its version. Returns `null` when
    /// the name is not a known sub-project (i.e. it is an external artifact).
    /// Reached reflectively so this plugin does not compile against the gitversion plugin.
    /// Any problem degrades to `null`, treated as external.
    private Boolean resolveHasUncommittedChanges(String moduleName) {
        try {
            var root = getProject().getRootProject();
            var project = root.getSubprojects().stream()
                .filter(p -> p.getName().equals(moduleName))
                .findFirst()
                .orElse(null);
            if (project == null)
                return null;

            var dir = project.getIsolated().getProjectDirectory();
            var ext = root.getExtensions().getByName("gitversion");
            var gv = ext.getClass().getMethod("of", Directory.class).invoke(ext, dir);
            return Boolean.TRUE.equals(gv.getClass().getMethod("hasUncommittedChanges").invoke(gv));
        } catch (Throwable t) {
            return null;
        }
    }
}
