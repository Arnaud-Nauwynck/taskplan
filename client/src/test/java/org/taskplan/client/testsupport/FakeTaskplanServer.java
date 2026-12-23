package org.taskplan.client.testsupport;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.taskplan.client.Json;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * A minimal in-memory taskplan server for client tests: flat resources in plans, a global version, a retained event log, and
 * NDJSON watches. Test hooks simulate the failures an informer must survive: dropped watch connections, compaction (410 on
 * resume and an ERROR event mid-stream), and open-connection counting.
 */
public final class FakeTaskplanServer implements AutoCloseable {

    private static final String PREFIX = "/api/v1";
    private static final long HEARTBEAT_NANOS = java.time.Duration.ofMillis(100).toNanos();
    /** Each kind of watch fault hits one batch in this many; a delay lasts up to the maximum below. */
    private static final int FAULT_ONE_IN = 4;

    private static final int MAX_FAULT_DELAY_MILLIS = 30;

    /** A logged change: its version, type (ADDED, MODIFIED, DELETED), plan, type and the resource as written. */
    private record Logged(long version, String event, String plan, String type, String id, ObjectNode object) {}

    private final HttpServer server;
    private final Object lock = new Object();
    private final Map<String, ObjectNode> store = new TreeMap<>(); // guarded by lock; key plan/type/id
    private final List<Logged> log = new ArrayList<>(); // guarded by lock: the retained events, in version order
    private long version; // guarded by lock
    private long floor; // guarded by lock: watches resuming from a version below this get 410
    private int dropGeneration; // guarded by lock: a watch ends when this moves past the value it started with
    private Random faults; // guarded by lock: null when no watch faults are injected
    private final AtomicInteger injectedFaults = new AtomicInteger();
    private volatile boolean running = true;
    private final AtomicInteger openWatches = new AtomicInteger();
    private final AtomicInteger watchRequests = new AtomicInteger();
    private final AtomicInteger listRequests = new AtomicInteger();

    public FakeTaskplanServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor());
        server.createContext(PREFIX + "/plans", this::handle);
        server.start();
    }

    /** The base URL, for example {@code http://127.0.0.1:41234}. */
    public String url() {
        return "http://" + server.getAddress().getAddress().getHostAddress() + ":"
                + server.getAddress().getPort();
    }

    /** Creates or replaces a resource, logs its change and returns its new version. */
    public long put(String plan, String type, String id, String title) {
        synchronized (lock) {
            ObjectNode object = Json.mapper().createObjectNode();
            object.put("type", type);
            object.put("plan", plan);
            object.put("id", id);
            object.put("title", title);
            String key = key(plan, type, id);
            String event = store.containsKey(key) ? "MODIFIED" : "ADDED";
            version++;
            object.put("version", version);
            store.put(key, object);
            log.add(new Logged(version, event, plan, type, id, object));
            lock.notifyAll();
            return version;
        }
    }

    /** Deletes a resource if present, logs the DELETED event with its last state, and returns true if it existed. */
    public boolean delete(String plan, String type, String id) {
        synchronized (lock) {
            ObjectNode last = store.remove(key(plan, type, id));
            if (last == null) {
                return false;
            }
            version++;
            ObjectNode object = last.deepCopy();
            object.put("version", version);
            log.add(new Logged(version, "DELETED", plan, type, id, object));
            lock.notifyAll();
            return true;
        }
    }

    /** Drops the retained events: a watch resuming from before now gets 410 Gone. */
    public void compact() {
        synchronized (lock) {
            floor = version;
            log.clear();
            lock.notifyAll();
        }
    }

    /** Ends every open watch stream now (a dropped connection). Watches opened afterwards stay up. */
    public void dropWatches() {
        synchronized (lock) {
            dropGeneration++;
            lock.notifyAll();
        }
    }

    /**
     * Injects seeded faults into the watch streams opened from now on: a batch of lines may be delayed, cut off in the middle
     * of a line (the connection then ends), or dropped with the connection before it is written. The fault draws come from
     * the seed, but their interleaving with the writers is up to the scheduler, so tests assert outcomes, not sequences.
     */
    public void injectWatchFaults(long seed) {
        synchronized (lock) {
            faults = new Random(seed);
        }
    }

    /** The number of injected watch faults that fired so far (delays included). */
    public int injectedFaults() {
        return injectedFaults.get();
    }

    /** The current global version. */
    public long version() {
        synchronized (lock) {
            return version;
        }
    }

    /** The number of watch streams open now. */
    public int openWatches() {
        return openWatches.get();
    }

    /** The number of watch requests received so far, including refused ones. */
    public int watchRequests() {
        return watchRequests.get();
    }

    /** The number of list requests received so far. */
    public int listRequests() {
        return listRequests.get();
    }

    /** The resources of a plan and type as the store holds them now, by id. */
    public Map<String, ObjectNode> snapshot(String plan, String type) {
        synchronized (lock) {
            Map<String, ObjectNode> out = new TreeMap<>();
            String prefix = key(plan, type, "");
            for (Map.Entry<String, ObjectNode> entry : store.entrySet()) {
                if (entry.getKey().startsWith(prefix)) {
                    out.put(
                            entry.getValue().path("id").stringValue(),
                            entry.getValue().deepCopy());
                }
            }
            return out;
        }
    }

    @Override
    public void close() {
        running = false;
        synchronized (lock) {
            lock.notifyAll();
        }
        server.stop(0);
        ((java.util.concurrent.ExecutorService) server.getExecutor()).close();
    }

    private static String key(String plan, String type, String id) {
        return plan + "\u0000" + type + "\u0000" + id;
    }

    // ---- HTTP ----

    private void handle(com.sun.net.httpserver.HttpExchange exchange) throws IOException {
        try {
            String[] segments = exchange.getRequestURI()
                    .getPath()
                    .substring(PREFIX.length())
                    .split("/");
            // segments: "", "plans", plan, type, [id]
            if (segments.length < 4 || !"plans".equals(segments[1])) {
                respond(exchange, 404, "{\"status\":404,\"code\":\"not_found\"}");
                return;
            }
            String plan = segments[2];
            String type = segments[3];
            Map<String, String> query = query(exchange.getRequestURI().getRawQuery());
            String method = exchange.getRequestMethod();
            if (segments.length == 4 && "GET".equals(method) && "true".equals(query.get("watch"))) {
                watch(exchange, plan, type, query);
            } else if (segments.length == 4 && "GET".equals(method)) {
                list(exchange, plan, type);
            } else if (segments.length == 5 && "GET".equals(method)) {
                get(exchange, plan, type, segments[4]);
            } else {
                respond(exchange, 405, "{\"status\":405,\"code\":\"method_not_allowed\"}");
            }
        } finally {
            exchange.close();
        }
    }

    private void list(com.sun.net.httpserver.HttpExchange exchange, String plan, String type) throws IOException {
        listRequests.incrementAndGet();
        ObjectNode page = Json.mapper().createObjectNode();
        synchronized (lock) {
            page.put("version", version);
            ArrayNode items = page.putArray("items");
            for (ObjectNode object : snapshot(plan, type).values()) {
                items.add(object);
            }
        }
        respond(exchange, 200, Json.write(page, false));
    }

    private void get(com.sun.net.httpserver.HttpExchange exchange, String plan, String type, String id)
            throws IOException {
        ObjectNode object;
        synchronized (lock) {
            object = store.get(key(plan, type, id));
        }
        if (object == null) {
            respond(exchange, 404, "{\"status\":404,\"code\":\"not_found\"}");
        } else {
            respond(exchange, 200, Json.write(object, false));
        }
    }

    private void watch(
            com.sun.net.httpserver.HttpExchange exchange, String plan, String type, Map<String, String> query)
            throws IOException {
        watchRequests.incrementAndGet();
        long since = Long.parseLong(query.getOrDefault("sinceVersion", "0"));
        int generation;
        synchronized (lock) {
            if (since < floor) {
                respond(
                        exchange,
                        410,
                        "{\"type\":\"about:blank\",\"status\":410,\"code\":\"gone\",\"reason\":\"compacted\"}");
                return;
            }
            generation = dropGeneration;
        }
        exchange.getResponseHeaders().add("Content-Type", "application/x-ndjson");
        exchange.sendResponseHeaders(200, 0);
        openWatches.incrementAndGet();
        OutputStream out = exchange.getResponseBody();
        try {
            long cursor = since;
            long lastWrite = System.nanoTime();
            write(out, "{\"event\":\"BOOKMARK\",\"version\":" + cursor + "}");
            while (running) {
                List<String> lines = new ArrayList<>();
                synchronized (lock) {
                    if (dropGeneration != generation) {
                        return; // the connection is dropped on purpose
                    }
                    if (cursor < floor) {
                        lines.add("{\"event\":\"ERROR\",\"error\":{\"code\":\"gone\",\"status\":410,"
                                + "\"title\":\"Gone\",\"detail\":\"compacted during the stream\"}}");
                        write(out, lines);
                        return;
                    }
                    for (Logged event : log) {
                        if (event.version() > cursor
                                && event.plan().equals(plan)
                                && event.type().equals(type)) {
                            ObjectNode line = Json.mapper().createObjectNode();
                            line.put("event", event.event());
                            line.put("version", event.version());
                            line.set("object", event.object());
                            lines.add(Json.write(line, false));
                        }
                    }
                    if (lines.isEmpty()) {
                        lock.wait(20);
                        if (System.nanoTime() - lastWrite < HEARTBEAT_NANOS) {
                            continue;
                        }
                        // Like the server's heartbeat: an idle stream still writes, so a closed client is noticed.
                        lines.add("{\"event\":\"BOOKMARK\",\"version\":" + cursor + "}");
                    } else {
                        cursor = version;
                        lines.add("{\"event\":\"BOOKMARK\",\"version\":" + cursor + "}");
                    }
                }
                if (!writeBatch(out, lines)) {
                    return; // an injected fault ended the connection
                }
                lastWrite = System.nanoTime();
            }
        } catch (IOException e) {
            // the client closed the stream: the watch is over
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            openWatches.decrementAndGet();
            out.close();
        }
    }

    private static void write(OutputStream out, String line) throws IOException {
        write(out, List.of(line));
    }

    private static void write(OutputStream out, List<String> lines) throws IOException {
        writeText(out, text(lines));
    }

    private static void writeText(OutputStream out, String text) throws IOException {
        out.write(text.getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    private static String text(List<String> lines) {
        StringBuilder text = new StringBuilder();
        for (String line : lines) {
            text.append(line).append('\n');
        }
        return text.toString();
    }

    /**
     * Writes one batch of lines, or injects the fault drawn for it when faults are on. Returns false when the fault ended the
     * connection: a delay only pauses, a cut writes a prefix of the batch (the last line is incomplete), a drop writes
     * nothing.
     */
    private boolean writeBatch(OutputStream out, List<String> lines) throws IOException, InterruptedException {
        Random random;
        synchronized (lock) {
            random = faults;
        }
        String text = text(lines);
        if (random == null) {
            writeText(out, text);
            return true;
        }
        if (random.nextInt(FAULT_ONE_IN) == 0) {
            injectedFaults.incrementAndGet();
            Thread.sleep(random.nextInt(MAX_FAULT_DELAY_MILLIS));
        }
        if (random.nextInt(FAULT_ONE_IN) == 0) {
            injectedFaults.incrementAndGet();
            int cut = 1 + random.nextInt(text.length() - 1);
            writeText(out, text.substring(0, cut));
            return false;
        }
        if (random.nextInt(FAULT_ONE_IN) == 0) {
            injectedFaults.incrementAndGet();
            return false;
        }
        writeText(out, text);
        return true;
    }

    private static void respond(com.sun.net.httpserver.HttpExchange exchange, int status, String body)
            throws IOException {
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
        if (bytes.length > 0) {
            exchange.getResponseBody().write(bytes);
        }
    }

    private static Map<String, String> query(String raw) {
        Map<String, String> out = new HashMap<>();
        if (raw == null || raw.isEmpty()) {
            return out;
        }
        for (String pair : raw.split("&")) {
            int eq = pair.indexOf('=');
            String name = eq < 0 ? pair : pair.substring(0, eq);
            String value = eq < 0 ? "" : pair.substring(eq + 1);
            out.put(URLDecoder.decode(name, StandardCharsets.UTF_8), URLDecoder.decode(value, StandardCharsets.UTF_8));
        }
        return out;
    }
}
