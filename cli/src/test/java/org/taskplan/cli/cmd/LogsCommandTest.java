package org.taskplan.cli.cmd;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashSet;
import org.junit.jupiter.api.Test;
import org.taskplan.client.Json;
import tools.jackson.databind.JsonNode;

class LogsCommandTest {

    private static JsonNode chunk(int n, byte[] bytes) {
        String json = "{\"id\":\"2026-12-22:" + (n + 1) + "\",\"chunk\":" + n
                + ",\"contentEncoding\":\"base64\",\"content\":\""
                + Base64.getEncoder().encodeToString(bytes) + "\"}";
        return Json.mapper().readTree(json);
    }

    @Test
    void aCharacterSplitBetweenTwoChunksIsPrintedWhole() {
        byte[] e = "é".getBytes(StandardCharsets.UTF_8); // two bytes
        StringWriter text = new StringWriter();
        LogsCommand.Printer printer = new LogsCommand.Printer(new PrintWriter(text), id -> new byte[0]);
        HashSet<String> printed = new HashSet<>();
        // Output "a", "é" (two bytes, split between chunks 0 and 1), "\n", "b": listed out of order on purpose.
        printer.printAll(
                Json.mapper()
                        .createArrayNode()
                        .add(chunk(2, new byte[] {'b'}))
                        .add(chunk(0, new byte[] {'a', e[0]}))
                        .add(chunk(1, new byte[] {e[1], '\n'})),
                printed);
        printer.finish();

        String[] lines = text.toString().strip().split("\n");
        // chunk 0 prints 'a' and keeps the first byte of é; chunk 1 completes é; chunk 2 prints 'b'
        assertThat(lines).hasSize(3);
        StringBuilder content = new StringBuilder();
        for (String line : lines) {
            content.append(Json.mapper().readTree(line).path("content").stringValue());
        }
        assertThat(content.toString()).isEqualTo("aé\nb");
    }

    @Test
    void chunksAreNotPrintedTwice() {
        StringWriter text = new StringWriter();
        LogsCommand.Printer printer = new LogsCommand.Printer(new PrintWriter(text), id -> new byte[0]);
        HashSet<String> printed = new HashSet<>();
        JsonNode first = chunk(0, "one".getBytes(StandardCharsets.UTF_8));
        printer.printNew(first, printed);
        printer.printNew(first, printed);

        assertThat(text.toString().strip().split("\n")).hasSize(1);
    }
}
