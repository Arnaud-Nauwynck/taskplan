package org.taskplan.cli.cmd;

import java.io.PrintWriter;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import org.taskplan.cli.TaskplanCommand;
import org.taskplan.cli.client.ApiResult;
import org.taskplan.cli.client.ExitCodes;
import org.taskplan.cli.config.ClientConfig;
import org.taskplan.client.Json;
import org.taskplan.client.api.ApiClient.ApiWatch;
import org.taskplan.client.api.ApiClient.WatchOptions;
import org.taskplan.client.api.ApiException;
import org.taskplan.client.api.GoneException;
import org.taskplan.client.api.WatchItem;
import org.taskplan.client.http.HttpApiClient;
import picocli.CommandLine.Command;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;
import picocli.CommandLine.ParentCommand;
import picocli.CommandLine.Spec;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * {@code taskplan logs <taskrun-id> [-f]}: the output of a taskrun, read from its {@code log} artifacts (the label
 * {@code taskrun=<id>}, in chunk order). With {@code -f} it follows the run: a watch on those artifacts delivers each new chunk
 * as it is stored, and the command ends once the taskrun has ended and its last chunks are printed.
 *
 * <p>Stdout carries only JSON, as for every command: one object per chunk, {@code {"chunk": n, "artifact": id, "content": text}}.
 * The bytes of the chunks are decoded as one UTF-8 stream, so a character split between two chunks is printed whole.
 * Concatenating the {@code content} values gives the output.
 */
@Command(
        name = "logs",
        description = "Print the output of a taskrun as JSON lines, one per chunk; -f follows the run until it ends.")
public final class LogsCommand implements Callable<Integer> {

    /** How long the watch waits for an event before it checks whether the taskrun has ended. */
    static final Duration IDLE = Duration.ofSeconds(1);

    private static final String ARTIFACT = "artifact";
    private static final String TASKRUN = "taskrun";
    private static final Set<String> ENDED = Set.of("succeeded", "failed", "canceled");

    @ParentCommand
    TaskplanCommand root;

    @Spec
    CommandSpec spec;

    @Option(
            names = {"-f", "--follow"},
            description = "Keep printing the new chunks until the taskrun has ended.")
    boolean follow;

    @Parameters(index = "0", paramLabel = "<taskrun-id>", description = "Id of the taskrun, e.g. 2026-12-22:5.")
    String taskrun;

    /** The client of the watch and of the content downloads, opened on first use. */
    private HttpApiClient api;

    @Override
    public Integer call() throws InterruptedException {
        ResourceVerbs.Context ctx = ResourceVerbs.Context.of(root, spec);
        try {
            return print(ctx);
        } catch (ApiException e) {
            Map<String, Object> problem = new LinkedHashMap<>();
            problem.put("status", e.status());
            problem.put("detail", e.getMessage());
            return ctx.emit(new ApiResult(e.status(), Json.write(problem, false)));
        } finally {
            if (api != null) {
                api.close();
            }
        }
    }

    private HttpApiClient api() {
        if (api == null) {
            ClientConfig config = root.config();
            api = HttpApiClient.builder(config.url())
                    .token(config.token())
                    .userAgent("taskplan-cli")
                    .build();
        }
        return api;
    }

    private int print(ResourceVerbs.Context ctx) throws InterruptedException {
        String plan = ctx.plan();
        Printer printer = new Printer(spec.commandLine().getOut(), artifact -> api().content(plan, artifact));
        Map<String, String> selector = Map.of("labelSelector", TASKRUN + "=" + taskrun);
        String path = ResourceVerbs.resourcePath(plan, ARTIFACT, null);
        Set<String> printed = new HashSet<>();

        ApiResult listed = ResourceVerbs.listAll(ctx.client(), path, selector);
        if (listed.status() < 200 || listed.status() >= 300) {
            return ctx.emit(listed);
        }
        JsonNode list = Json.mapper().readTree(listed.body());
        printer.printAll(list.path("items"), printed);
        if (!follow) {
            printer.finish();
            return ExitCodes.OK;
        }

        long since = list.path("version").asLong();
        while (true) {
            try (ApiWatch watch = api().watch(
                            new WatchOptions(plan, List.of(ARTIFACT), true, TASKRUN + "=" + taskrun, null, since))) {
                while (true) {
                    WatchItem item = watch.next(IDLE);
                    if (item instanceof WatchItem.Change change) {
                        since = Math.max(since, change.version());
                        printer.printNew(Json.mapper().valueToTree(change.object()), printed);
                    } else if (item instanceof WatchItem.Bookmark bookmark) {
                        since = Math.max(since, bookmark.version());
                    } else if (item instanceof WatchItem.Idle && ended(ctx, plan)) {
                        // Chunks are stored before the taskrun is ended: one more list gets those the watch has not
                        // delivered.
                        ApiResult last = ResourceVerbs.listAll(ctx.client(), path, selector);
                        if (last.status() < 200 || last.status() >= 300) {
                            return ctx.emit(last);
                        }
                        printer.printAll(Json.mapper().readTree(last.body()).path("items"), printed);
                        printer.finish();
                        return ExitCodes.OK;
                    } else if (item instanceof WatchItem.Closed) {
                        break;
                    }
                }
            } catch (GoneException e) {
                // The events after the version are compacted: list again and resume from that list.
                ApiResult again = ResourceVerbs.listAll(ctx.client(), path, selector);
                if (again.status() < 200 || again.status() >= 300) {
                    return ctx.emit(again);
                }
                JsonNode relisted = Json.mapper().readTree(again.body());
                printer.printAll(relisted.path("items"), printed);
                since = relisted.path("version").asLong();
                continue;
            }
            // The connection ended: resume from the last version seen, after a pause.
            TimeUnit.MILLISECONDS.sleep(ResourceVerbs.RECONNECT_DELAY_MILLIS);
        }
    }

    /** Whether the taskrun has ended; a taskrun that cannot be read counts as not ended. */
    private boolean ended(ResourceVerbs.Context ctx, String plan) {
        ApiResult run = ctx.client().send("GET", ResourceVerbs.resourcePath(plan, TASKRUN, taskrun), null);
        if (run.status() < 200 || run.status() >= 300) {
            return false;
        }
        String phase = ResourceVerbs.textOf(Json.mapper().readTree(run.body()), "phase");
        return phase != null && ENDED.contains(phase);
    }

    /** Prints the chunks as JSON lines, decoding their bytes as one UTF-8 stream. */
    static final class Printer {

        private final PrintWriter out;
        private final CharsetDecoder decoder = StandardCharsets.UTF_8
                .newDecoder()
                .onMalformedInput(CodingErrorAction.REPLACE)
                .onUnmappableCharacter(CodingErrorAction.REPLACE);
        private final Function<String, byte[]> download;
        private byte[] carry = new byte[0];

        /** @param download the content of an artifact id, for the chunks that do not carry it themselves */
        Printer(PrintWriter out, Function<String, byte[]> download) {
            this.out = out;
            this.download = download;
        }

        /** Prints the artifacts of {@code items} that are not printed yet, in chunk order. */
        void printAll(JsonNode items, Set<String> printed) {
            List<JsonNode> sorted = new ArrayList<>();
            items.forEach(sorted::add);
            sorted.sort(Comparator.comparingLong(item -> item.path("chunk").asLong(0)));
            for (JsonNode item : sorted) {
                printNew(item, printed);
            }
        }

        /** Prints one chunk unless it was printed before. */
        void printNew(JsonNode artifact, Set<String> printed) {
            String id = ResourceVerbs.textOf(artifact, "id");
            if (id == null || !printed.add(id)) {
                return;
            }
            byte[] bytes =
                    ResourceVerbs.textOf(artifact, "contentRef") == null ? bytesOf(artifact) : download.apply(id);
            String text = feed(bytes, false);
            ObjectNode line = Json.mapper().createObjectNode();
            line.put("chunk", artifact.path("chunk").asLong(0));
            line.put("artifact", id);
            line.put("content", text);
            print(line);
        }

        /** Prints the bytes the decoder still holds (an incomplete character at the end of the output), if any. */
        void finish() {
            String text = feed(new byte[0], true);
            if (!text.isEmpty()) {
                ObjectNode line = Json.mapper().createObjectNode();
                line.putNull("chunk");
                line.putNull("artifact");
                line.put("content", text);
                print(line);
            }
        }

        private void print(ObjectNode line) {
            out.println(Json.write(line, false));
            out.flush();
        }

        private static byte[] bytesOf(JsonNode artifact) {
            String content = ResourceVerbs.textOf(artifact, "content");
            if (content == null) {
                return new byte[0];
            }
            if ("base64".equals(ResourceVerbs.textOf(artifact, "contentEncoding"))) {
                return Base64.getDecoder().decode(content);
            }
            return content.getBytes(StandardCharsets.UTF_8);
        }

        private String feed(byte[] bytes, boolean last) {
            byte[] all = new byte[carry.length + bytes.length];
            System.arraycopy(carry, 0, all, 0, carry.length);
            System.arraycopy(bytes, 0, all, carry.length, bytes.length);
            ByteBuffer in = ByteBuffer.wrap(all);
            // Malformed bytes are replaced one by one, so the text never has more chars than the bytes.
            CharBuffer chars = CharBuffer.allocate(all.length + 8);
            decoder.decode(in, chars, last);
            if (last) {
                decoder.flush(chars);
            }
            carry = new byte[in.remaining()];
            in.get(carry);
            chars.flip();
            return chars.toString();
        }
    }
}
