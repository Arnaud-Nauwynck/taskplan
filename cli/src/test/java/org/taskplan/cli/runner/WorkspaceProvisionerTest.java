package org.taskplan.cli.runner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.taskplan.cli.runner.Provisioner.ProvisionException;
import org.taskplan.cli.runner.Provisioner.Spec;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;

/** Provisioning with real git on the spike fixture ({@code cli/src/test/gitspike/fixture.sh}). */
class WorkspaceProvisionerTest {

    /** As env.sh: no user configuration, and file:// submodules allowed. */
    private static final Map<String, String> GIT_ENV = Map.of(
            "GIT_CONFIG_NOSYSTEM", "1",
            "GIT_CONFIG_GLOBAL", "/dev/null",
            "GIT_CONFIG_COUNT", "1",
            "GIT_CONFIG_KEY_0", "protocol.file.allow",
            "GIT_CONFIG_VALUE_0", "always");

    private static final JsonNode ALL = JsonNodeFactory.instance.stringNode("all");

    @TempDir
    static Path fixture;

    @TempDir
    Path root;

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

    private static Spec spec(List<String> sparsePaths, JsonNode submodules, String... setup) {
        return new Spec(
                fixture.resolve("mono.git").toUri().toString(), "main", submodules, sparsePaths, List.of(setup));
    }

    @Test
    void checksOutTheConeItsSubmodulesAndRunsTheSetupCommands() throws Exception {
        Spec spec = spec(List.of("services/api", "libs"), ALL, "echo hello-from-setup; touch setup-ran");

        provisioner.provision(1, "ws-1", spec);

        Path slot = root.resolve("slots/1");
        assertThat(slot.resolve("services/api/src")).isDirectory();
        assertThat(slot.resolve("services/web")).doesNotExist();
        assertThat(slot.resolve("libs/common/src")).isDirectory();
        assertThat(slot.resolve("services/api/proto/src")).isDirectory();
        assertThat(slot.resolve("setup-ran")).exists();
        assertThat(provisioner.logPath(1)).content().contains("hello-from-setup");
        assertThat(provisioner.mirrorPath(spec.repository())).isDirectory();
        assertThat(provisioner.isCurrent(1, "ws-1", spec)).isTrue();
        assertThat(provisioner.isCurrent(1, "ws-2", spec)).isFalse();
    }

    @Test
    void reprovisionReplacesTheCheckout() throws Exception {
        provisioner.provision(1, "ws-1", spec(List.of("services/api"), ALL, "touch leftover"));
        Spec second = spec(List.of("services/web"), null);
        assertThat(provisioner.isCurrent(1, "ws-1", second)).isFalse();

        provisioner.provision(1, "ws-1", second);

        Path slot = root.resolve("slots/1");
        assertThat(slot.resolve("services/web/src")).isDirectory();
        assertThat(slot.resolve("services/api")).doesNotExist();
        assertThat(slot.resolve("leftover")).doesNotExist();
        assertThat(provisioner.isCurrent(1, "ws-1", second)).isTrue();
    }

    @Test
    void onlyTheListedSubmodulesAreInitialised() throws Exception {
        JsonNode listed = JsonNodeFactory.instance.arrayNode().add("libs/common");

        provisioner.provision(1, "ws-1", spec(List.of(), listed));

        Path slot = root.resolve("slots/1");
        assertThat(slot.resolve("libs/common/src")).isDirectory();
        assertThat(slot.resolve("services/api/proto")).isEmptyDirectory();
    }

    @Test
    void failingSetupCommandReportsItsOutputAndLeavesTheSlotNotCurrent() {
        Spec spec = spec(List.of("assets"), null, "echo cannot-fetch-deps >&2; exit 3", "touch never");

        assertThatThrownBy(() -> provisioner.provision(1, "ws-1", spec))
                .isInstanceOf(ProvisionException.class)
                .hasMessageContaining("setup command 1")
                .hasMessageContaining("exit code 3")
                .hasMessageContaining("cannot-fetch-deps");

        assertThat(provisioner.isCurrent(1, "ws-1", spec)).isFalse();
        assertThat(root.resolve("slots/1/never")).doesNotExist();
    }

    @Test
    void unknownBaseRefFails() {
        Spec spec = new Spec(spec(List.of(), null).repository(), "no-such-branch", null, List.of(), List.of());

        assertThatThrownBy(() -> provisioner.provision(1, "ws-1", spec))
                .isInstanceOf(ProvisionException.class)
                .hasMessageContaining("git rev-parse");
    }

    @Test
    void slotsShareOneMirrorWhenProvisionedTogether() throws Exception {
        Spec spec = spec(List.of("services/api", "libs"), ALL);
        try (ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Void>> slots = new ArrayList<>();
            for (int n = 1; n <= 4; n++) {
                int slot = n;
                slots.add(threads.submit(() -> {
                    provisioner.provision(slot, "ws-" + slot, spec);
                    return null;
                }));
            }
            for (Future<Void> slot : slots) {
                slot.get();
            }
        }
        for (int n = 1; n <= 4; n++) {
            assertThat(root.resolve("slots/" + n + "/libs/common/src")).isDirectory();
        }
        try (var mirrors = Files.list(root.resolve("mirrors"))) {
            assertThat(mirrors.filter(Files::isDirectory)).hasSize(1);
        }
    }

    @Test
    void slotDirectoryBelongsToOneRunner() throws Exception {
        Spec spec = spec(List.of("assets"), null);
        provisioner.provision(1, "ws-1", spec);

        try (WorkspaceProvisioner other = new WorkspaceProvisioner(root, GIT_ENV)) {
            assertThatThrownBy(() -> other.provision(1, "ws-other", spec))
                    .isInstanceOf(ProvisionException.class)
                    .hasMessageContaining("another runner");
        }
        assertThat(provisioner.isCurrent(1, "ws-1", spec)).isTrue();
    }

    private static Spec kept(String pushRemote) {
        Spec spec = spec(List.of("services/api", "libs"), ALL);
        return new Spec(
                spec.repository(),
                spec.baseRef(),
                spec.submodules(),
                spec.sparsePaths(),
                spec.setupCommands(),
                List.of("node_modules"),
                pushRemote);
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

    /** A modified, an untracked, an ignored and a cached file. */
    private Path dirty(Spec spec) throws Exception {
        provisioner.provision(1, "ws-1", spec);
        Path slot = root.resolve("slots/1");
        Files.writeString(slot.resolve(".gitignore"), "node_modules/\n*.log\nchanged\n");
        Files.writeString(slot.resolve("services/api/untracked.txt"), "new work\n");
        Files.writeString(slot.resolve("build.log"), "ignored\n");
        Files.createDirectories(slot.resolve("node_modules/dep"));
        Files.writeString(slot.resolve("node_modules/dep/index.js"), "cached\n");
        return slot;
    }

    @Test
    void cleaningADirtySlotKeepsOnlyTheCache() throws Exception {
        Spec spec = kept(null);
        Path slot = dirty(spec);
        Files.writeString(slot.resolve("libs/common/left-in-submodule"), "sub work\n");
        String base = git(slot, "rev-parse", "HEAD");

        Provisioner.Work work =
                provisioner.keep(1, spec, "taskplan/t", "taskplan/t-run").orElseThrow();
        assertThat(work.branch()).isNull();
        assertThat(work.diff())
                .content()
                .contains("+changed", "services/api/untracked.txt", "b/libs/common/left-in-submodule")
                .doesNotContain("node_modules/dep", "build.log", "deleted file");
        // Keeping leaves the slot as it is.
        assertThat(git(slot, "status", "--porcelain")).contains(".gitignore", "untracked.txt");

        provisioner.clean(1, spec);

        assertThat(git(slot, "status", "--porcelain")).isEmpty();
        assertThat(git(slot, "rev-parse", "HEAD")).isEqualTo(base);
        assertThat(slot.resolve("services/api/untracked.txt")).doesNotExist();
        assertThat(slot.resolve("build.log")).doesNotExist();
        assertThat(slot.resolve("libs/common/left-in-submodule")).doesNotExist();
        assertThat(slot.resolve("node_modules/dep/index.js")).hasContent("cached");
        assertThat(slot.resolve("services/web")).doesNotExist();
        assertThat(provisioner.isCurrent(1, "ws-1", spec)).isTrue();
        assertThat(provisioner.keep(1, spec, "taskplan/t", "taskplan/t-run")).isEmpty();
    }

    @Test
    void workIsPushedAsABranchOfThePushRemote(@TempDir Path remotes) throws Exception {
        Path remote = remotes.resolve("push.git");
        git(remotes, "clone", "-q", "--bare", fixture.resolve("mono.git").toString(), remote.toString());
        Spec spec = kept(remote.toUri().toString());
        Path slot = dirty(spec);
        git(slot, "add", ".gitignore");
        git(slot, "commit", "-q", "-m", "committed by the task");

        Provisioner.Work work =
                provisioner.keep(1, spec, "taskplan/t", "taskplan/t-run").orElseThrow();

        assertThat(work).isEqualTo(new Provisioner.Work("taskplan/t", null));
        assertThat(git(remote, "show", "taskplan/t:services/api/untracked.txt")).isEqualTo("new work\n");
        assertThat(git(remote, "log", "--format=%s", "taskplan/t")).contains("committed by the task");

        // A second run of the task does not overwrite the branch of the first one.
        provisioner.clean(1, spec);
        assertThat(slot.resolve(".gitignore")).content().doesNotContain("changed");
        Files.writeString(slot.resolve("services/api/second.txt"), "again\n");

        assertThat(provisioner.keep(1, spec, "taskplan/t", "taskplan/t-run"))
                .contains(new Provisioner.Work("taskplan/t-run", null));
        assertThat(git(remote, "show", "taskplan/t-run:services/api/second.txt"))
                .isEqualTo("again\n");
    }

    @Test
    void unreachablePushRemoteLeavesADiff() throws Exception {
        Spec spec = kept(root.resolve("no-such.git").toUri().toString());
        dirty(spec);

        Provisioner.Work work =
                provisioner.keep(1, spec, "taskplan/t", "taskplan/t-run").orElseThrow();

        assertThat(work.branch()).isNull();
        assertThat(work.diff()).content().contains("services/api/untracked.txt");
    }

    @Test
    void corruptedTreeCannotBeKeptNorCleaned() throws Exception {
        Spec spec = kept(null);
        Path slot = dirty(spec);
        Path index =
                Path.of(git(slot, "rev-parse", "--absolute-git-dir").strip()).resolve("index");
        Files.writeString(index, "not an index");

        assertThatThrownBy(() -> provisioner.keep(1, spec, null, null)).isInstanceOf(ProvisionException.class);
        assertThatThrownBy(() -> provisioner.clean(1, spec)).isInstanceOf(ProvisionException.class);

        // Without its link, git would work on a repository around the slot.
        Files.delete(slot.resolve(".git"));
        assertThatThrownBy(() -> provisioner.clean(1, spec))
                .isInstanceOf(ProvisionException.class)
                .hasMessageContaining("no longer a worktree");
        assertThat(slot.resolve("services/api/untracked.txt")).exists();
    }
}
