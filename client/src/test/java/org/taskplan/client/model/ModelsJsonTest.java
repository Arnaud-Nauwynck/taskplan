package org.taskplan.client.model;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.taskplan.client.Json;
import tools.jackson.databind.JsonNode;

class ModelsJsonTest {

    private static final String TASK = """
            {"type": "task", "plan": "a.b", "id": "2026-12-22:1", "version": 7,
             "createdTime": "2026-12-22T10:00:00Z", "updatedTime": "2026-12-22T10:00:01Z",
             "createdBy": "me", "updatedBy": "me", "labels": {"ready": "true"},
             "title": "a title", "blockedBy": ["2026-12-21:3"], "customField": "kept"}""";

    @Test
    void aResourceKeepsItsBodyFieldsAcrossARoundTrip() {
        Task task = Json.mapper().readValue(TASK, Task.class);

        assertThat(task.version()).isEqualTo(7L);
        assertThat(task.createdTime()).isEqualTo(Instant.parse("2026-12-22T10:00:00Z"));
        assertThat(task.labels()).containsEntry("ready", "true");
        assertThat(task.additionalProperties()).containsOnlyKeys("customField");
        JsonNode written = Json.mapper().readTree(Json.write(task, false));
        assertThat(written).isEqualTo(Json.mapper().readTree(TASK));
    }

    @Test
    void aListMapsTheContinueToken() {
        TaskList list = Json.mapper()
                .readValue("{\"items\": [" + TASK + "], \"version\": 9, \"continue\": \"next\"}", TaskList.class);

        assertThat(list.items()).extracting(Task::id).containsExactly("2026-12-22:1");
        assertThat(list.continueToken()).isEqualTo("next");
        assertThat(Json.write(list, false)).contains("\"continue\":\"next\"");
    }

    @Test
    void aProblemReadsItsNestedErrorsAndIgnoresNewMembers() {
        Problem problem = Json.mapper()
                .readValue(
                        "{\"type\": \"about:blank\", \"title\": \"Invalid\", \"status\": 422, \"code\": \"invalid\","
                                + " \"errors\": [{\"pointer\": \"/title\", \"message\": \"required\"}],"
                                + " \"addedLater\": true}",
                        Problem.class);

        assertThat(problem.status()).isEqualTo(422);
        assertThat(problem.errors()).extracting(Problem.ErrorsItem::pointer).containsExactly("/title");
    }

    @Test
    void anInputOmitsWhatIsNotSet() {
        assertThat(Json.write(Json.mapper().readValue("{}", TaskCreate.class), false))
                .isEqualTo("{}");
    }
}
