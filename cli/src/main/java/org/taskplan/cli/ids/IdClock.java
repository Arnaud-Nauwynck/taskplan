package org.taskplan.cli.ids;

import java.time.LocalDate;
import org.taskplan.cli.client.ApiClient;
import org.taskplan.cli.client.ApiResult;
import org.taskplan.client.Json;

/**
 * The "today" that short ids are expanded against: the server's {@code today} from {@code GET /api/v1/info}, in the server's
 * timezone (PRD.md, Id scheme). The value is fetched once per process and then cached.
 *
 * <p>If the server cannot be asked, or its answer has no usable {@code today}, the local date is used instead and nothing
 * is cached, so a later call asks the server again.
 */
public final class IdClock {

    private final ApiClient api;
    private LocalDate cached;

    public IdClock(ApiClient api) {
        this.api = api;
    }

    /** The day that short ids refer to. */
    public synchronized LocalDate today() {
        if (cached == null) {
            cached = fetchServerToday();
        }
        return cached == null ? LocalDate.now() : cached;
    }

    private LocalDate fetchServerToday() {
        ApiResult result = api.send("GET", "/info", null);
        if (result.status() < 200 || result.status() >= 300) {
            return null;
        }
        try {
            String today = Json.mapper().readTree(result.body()).path("today").asString();
            return today.isEmpty() ? null : LocalDate.parse(today);
        } catch (RuntimeException e) {
            return null;
        }
    }
}
