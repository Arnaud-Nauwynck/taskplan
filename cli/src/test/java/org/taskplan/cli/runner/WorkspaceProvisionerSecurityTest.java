package org.taskplan.cli.runner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.taskplan.cli.runner.Provisioner.ProvisionException;
import org.taskplan.cli.runner.Provisioner.Spec;
import tools.jackson.databind.node.JsonNodeFactory;

/** What a task may leave behind in the git directories, on the fixture of {@code cli/src/test/gitspike/fixture.sh}. */
@DisabledOnOs(OS.WINDOWS)
class WorkspaceProvisionerSecurityTest {

    private static final Map<String, String> GIT_ENV = Map.of(
            "GIT_CONFIG_NOSYSTEM", "1",
            "GIT_CONFIG_GLOBAL", "/dev/null",
            "GIT_CONFIG_COUNT", "1",
            "GIT_CONFIG_KEY_0", "protocol.file.allow",
            "GIT_CONFIG_VALUE_0", "always");

    @TempDir
    static Path fixture;

    @TempDir
    Path root;

    @TempDir
    Path evil;

    private WorkspaceProvisioner provisioner;

    @BeforeAll
    static void buildFixture() throws IOException, InterruptedException {
        ProcessBuilder builder = new ProcessBuilder("bash", "src/test/gitspike/fixture.sh", fixture.toString())
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.INHERIT);
        builder.environment().put("FILES", "3");
        builder.environment().put("COMMITS", "2");
        assertThat(builder.start().waitFor()).isZero();
    }

    @BeforeEach
    void setUp() {
        provisioner = new WorkspaceProvisioner(root, GIT_ENV);
    }

    @AfterEach
    void close() throws IOException {
        provisioner.close();
    }

    private static Spec spec() {
        return new Spec(
                fixture.resolve("mono.git").toUri().toString(),
                "main",
                JsonNodeFactory.instance.stringNode("all"),
                List.of("services/api", "libs"),
                List.of());
    }

    private static String git(Path dir, String... args) throws IOException, InterruptedException {
        List<String> command = new ArrayList<>(List.of("git", "-c", "user.name=t", "-c", "user.email=t@t"));
        command.addAll(List.of(args));
        ProcessBuilder builder =
                new ProcessBuilder(command).directory(dir.toFile()).redirectError(ProcessBuilder.Redirect.INHERIT);
        builder.environment().putAll(GIT_ENV);
        Process process = builder.start();
        String out = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(process.waitFor()).isZero();
        return out;
    }

    private static Path gitDir(Path tree) throws IOException, InterruptedException {
        return Path.of(git(tree, "rev-parse", "--absolute-git-dir").strip());
    }

    /** A command that leaves the file {@code ran} behind when anything runs it. */
    private Path script(Path file) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, "#!/bin/sh\ntouch '" + evil.resolve("ran") + "'\ncat 2>/dev/null\n");
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rwxr-xr-x"));
        return file;
    }

    /** What a task can leave in the git directories for later git commands to run. */
    private void plant(Path slot) throws Exception {
        Path mirror = provisioner.mirrorPath(spec().repository());
        Path hooks = evil.resolve("hooks");
        String command = script(evil.resolve("command")).toString();
        Path included = evil.resolve("included");
        Files.writeString(included, "[core]\n\tfsmonitor = " + command + "\n");
        for (Path dir : List.of(mirror, gitDir(slot.resolve("libs/common")))) {
            for (String hook : List.of("post-checkout", "post-index-change", "reference-transaction", "pre-commit")) {
                script(hooks.resolve(hook));
                script(dir.resolve("hooks/" + hook));
            }
            String config = dir.resolve("config").toString();
            git(slot, "config", "--file", config, "core.hooksPath", hooks.toString());
            git(slot, "config", "--file", config, "core.fsmonitor", command);
            git(slot, "config", "--file", config, "filter.evil.clean", command);
            git(slot, "config", "--file", config, "filter.evil.smudge", command);
            git(slot, "config", "--file", config, "submodule.common.update", "!" + command);
            git(slot, "config", "--file", config, "include.path", included.toString());
            Files.createDirectories(dir.resolve("info"));
            Files.writeString(dir.resolve("info/attributes"), "* filter=evil\n");
        }
        String worktreeConfig = gitDir(slot).resolve("config.worktree").toString();
        git(slot, "config", "--file", worktreeConfig, "include.path", included.toString());
    }

    @Test
    void whatATaskLeavesInTheGitDirectoriesDoesNotRun() throws Exception {
        Spec spec = spec();
        provisioner.provision(1, "ws-1", spec);
        provisioner.provision(2, "ws-2", spec);
        Path slot = root.resolve("slots/1");
        Path mirror = provisioner.mirrorPath(spec.repository());
        Files.writeString(slot.resolve("services/api/untracked.txt"), "new work\n");
        Files.writeString(slot.resolve("libs/common/in-submodule.txt"), "sub work\n");
        plant(slot);

        assertThat(provisioner.keep(1, spec, "taskplan/t", "taskplan/t-run")).isPresent();
        provisioner.clean(1, spec);

        assertThat(evil.resolve("ran")).doesNotExist();
        for (Path dir : List.of(mirror, gitDir(slot.resolve("libs/common")))) {
            assertThat(dir.resolve("hooks")).doesNotExist();
            assertThat(dir.resolve("info/attributes")).doesNotExist();
            assertThat(dir.resolve("config"))
                    .content()
                    .doesNotContain("evil", "hookspath", "hooksPath", "fsmonitor", "update =", "include");
        }
        assertThat(gitDir(slot).resolve("config.worktree")).content().doesNotContain("include");
        assertThat(provisioner.isCurrent(1, "ws-1", spec)).isTrue();

        // The same planted again, then another slot and a new one.
        plant(slot);
        provisioner.clean(2, spec);
        provisioner.provision(3, "ws-3", spec);
        for (int n = 2; n <= 3; n++) {
            Path other = root.resolve("slots/" + n);
            assertThat(other.resolve("libs/common/src")).isDirectory();
            git(other, "commit", "-q", "--allow-empty", "-m", "by the next task");
        }
        assertThat(evil.resolve("ran")).doesNotExist();
    }

    @Test
    void redirectedGitDirectoriesAreNotFollowed() throws Exception {
        Spec spec = spec();
        provisioner.provision(1, "ws-1", spec);
        Path slot = root.resolve("slots/1");
        Path other = evil.resolve("other");
        git(evil, "init", "-q", other.toString());
        git(other, "config", "core.fsmonitor", script(evil.resolve("command")).toString());

        Files.writeString(gitDir(slot).resolve("commondir"), other.resolve(".git") + "\n");
        provisioner.clean(1, spec);
        assertThat(gitDir(slot).resolve("commondir")).content().isEqualTo("../..\n");

        Files.writeString(slot.resolve("libs/common/.git"), "gitdir: " + other.resolve(".git") + "\n");
        assertThatThrownBy(() -> provisioner.clean(1, spec))
                .isInstanceOf(ProvisionException.class)
                .hasMessageContaining("outside the slot");
        assertThat(evil.resolve("ran")).doesNotExist();
    }

    @Test
    void credentialsInUrlsAreNotLogged() {
        Spec spec = new Spec("http://someone:s3cr%40t@localhost:1/mono.git", "main", null, List.of(), List.of());

        assertThatThrownBy(() -> provisioner.provision(1, "ws-1", spec))
                .isInstanceOf(ProvisionException.class)
                .hasMessageNotContaining("s3cr");

        assertThat(provisioner.logPath(1))
                .content()
                .contains("http://***@localhost:1/mono.git")
                .doesNotContain("s3cr", "someone");
    }
}
