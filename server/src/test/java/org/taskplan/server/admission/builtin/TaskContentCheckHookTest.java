package org.taskplan.server.admission.builtin;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.taskplan.server.admission.AdmissionRequest;
import org.taskplan.server.admission.AdmissionResponse;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** The {@code task-content-check} built-in hook: shell syntax, byte limits and secrets in task and comment texts. */
class TaskContentCheckHookTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final TaskContentCheckHook hook = new TaskContentCheckHook();

    private AdmissionResponse review(String type, ObjectNode object, ObjectNode old) {
        return hook.review(new AdmissionRequest(
                "uid", AdmissionRequest.Verb.PATCH, type, "proj", "2026-12-23:1", "u", object, old, false));
    }

    private static ObjectNode command(String line) {
        ObjectNode task = JSON.createObjectNode();
        task.putArray("contextCommands").add(line);
        return task;
    }

    @ParameterizedTest
    @ValueSource(
            strings = {"git log | head", "a; b", "a && b", "a || b", "cat < f", "cat > f", "echo $(id)", "`id`", "a\nb"
            })
    void shellSyntaxInAContextCommandIsRefused(String line) {
        AdmissionResponse response = review("task", command(line), null);
        assertThat(response.allowed()).isFalse();
        assertThat(response.code()).isEqualTo(422);
    }

    @ParameterizedTest
    @ValueSource(strings = {"taskplan show 2026-12-18:40", "git log --grep 'a|b;c' -5", "git log --format=a\\;b"})
    void plainAndQuotedArgvIsAllowed(String line) {
        assertThat(review("task", command(line), null).allowed()).isTrue();
    }

    @Test
    void secretsAreRefusedInTaskAndCommentTextsWithoutBeingRepeated() {
        String key = "tp_" + "a".repeat(43);
        for (String secret : new String[] {key, "AKIA" + "A".repeat(16), "-----BEGIN RSA PRIVATE KEY-----"}) {
            AdmissionResponse task = review("task", JSON.createObjectNode().put("spec", "use " + secret), null);
            assertThat(task.allowed()).as(secret).isFalse();
            assertThat(task.message()).doesNotContain(secret);
            assertThat(review("comment", JSON.createObjectNode().put("body", secret), null)
                            .allowed())
                    .isFalse();
        }
        assertThat(review("task", JSON.createObjectNode().put("spec", "keys start with tp_"), null)
                        .allowed())
                .isTrue();
    }

    @Test
    void byteLimitsCountUtf8() {
        ObjectNode preprompt = JSON.createObjectNode().put("preprompt", "é".repeat(8193));
        assertThat(review("task", preprompt, null).allowed()).isFalse();
        assertThat(review("task", command("é".repeat(257)), null).allowed()).isFalse();
    }

    @Test
    void anUnchangedValueIsNotCheckedAgain() {
        ObjectNode stored = command("a | b");
        ObjectNode retitled = stored.deepCopy().put("title", "renamed");
        assertThat(review("task", retitled, stored).allowed()).isTrue();
    }
}
