package org.taskplan.cli.client;

import java.io.IOException;
import org.taskplan.client.Json;

/** Writes an {@link ApiResult} to stdout the way the PRD requires: the body as returned, indented only with {@code --pretty}. */
public final class ResultPrinter {

    private ResultPrinter() {}

    /**
     * Prints the body of {@code result} to {@code out} and returns the exit code.
     *
     * <p>Without {@code pretty} the body is written byte-for-byte, with no newline added. With {@code pretty} a JSON body is
     * re-indented; a body that is not JSON (or empty) is written unchanged.
     *
     * @param nextClaim true for {@code next --claim}, see {@link ExitCodes#of}
     */
    public static int print(ApiResult result, boolean pretty, boolean nextClaim, Appendable out) throws IOException {
        out.append(render(result.body(), pretty));
        return ExitCodes.of(result, nextClaim);
    }

    static String render(String body, boolean pretty) {
        if (!pretty || body == null || body.isBlank()) {
            return body == null ? "" : body;
        }
        try {
            return Json.write(Json.mapper().readTree(body), true);
        } catch (RuntimeException e) {
            return body;
        }
    }
}
