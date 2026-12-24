package org.taskplan.server.admission.builtin;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.taskplan.server.admission.AdmissionRequest;
import org.taskplan.server.admission.AdmissionResponse;
import org.taskplan.server.core.Resource;
import org.taskplan.server.core.ResourceStore;
import org.taskplan.server.core.TypeCatalog;
import org.taskplan.server.store.memory.InMemoryResourceStore;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** The {@code view-query-check} built-in hook (PRD.md, Saved queries): a view's stored query must be valid at write time. */
class ViewQueryHookTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-22T10:00:00Z"), ZoneOffset.UTC);

    private ResourceStore store;
    private ViewQueryHook hook;

    @BeforeEach
    void setUp() {
        store = new InMemoryResourceStore(CLOCK);
        // a target type with two indexed fields and one text field, like task
        ObjectNode task = (ObjectNode) JSON.readTree("{\"idStrategy\":\"day\",\"scope\":\"plan\","
                + "\"indexedFields\":[\"status\",\"priority\"],\"textFields\":[\"title\"],"
                + "\"schema\":{\"type\":\"object\",\"properties\":{\"priority\":{\"type\":\"integer\"}}}}");
        Instant now = CLOCK.instant();
        store.create(new Resource("type", "root", "task", 0, now, now, "tester", "tester", null, null, task));
        TypeCatalog types = new TypeCatalog(store);
        types.load();
        hook = new ViewQueryHook(types);
    }

    private AdmissionResponse review(ObjectNode view, AdmissionRequest.Verb verb) {
        return hook.review(
                new AdmissionRequest("uid", verb, "view", "proj", "ready-tasks", "alice", view, null, false));
    }

    /** A view body over {@code targetType}, with the given query fields (null leaves one out). */
    private static ObjectNode view(String targetType, String labels, String fields, String sort, String q) {
        ObjectNode view = JSON.createObjectNode();
        view.put("targetType", targetType);
        if (labels != null) {
            view.put("labelSelector", labels);
        }
        if (fields != null) {
            view.put("fieldSelector", fields);
        }
        if (sort != null) {
            view.put("sort", sort);
        }
        if (q != null) {
            view.put("q", q);
        }
        return view;
    }

    @Test
    void validViewIsAllowed() {
        ObjectNode view = view("task", "ready=true", "status=unstarted,priority<=2", "priority,-createdTime", "auth");
        assertThat(review(view, AdmissionRequest.Verb.CREATE).allowed()).isTrue();
    }

    @Test
    void viewWithOnlyTargetTypeIsAllowed() {
        assertThat(review(view("task", null, null, null, null), AdmissionRequest.Verb.CREATE)
                        .allowed())
                .isTrue();
    }

    @Test
    void deleteIsNotChecked() {
        assertThat(hook.review(new AdmissionRequest(
                                "uid", AdmissionRequest.Verb.DELETE, "view", "proj", "v", "alice", null, null, false))
                        .allowed())
                .isTrue();
    }

    @Test
    void unknownTargetTypeIsRejected() {
        AdmissionResponse response = review(view("nope", null, null, null, null), AdmissionRequest.Verb.CREATE);
        assertThat(response.allowed()).isFalse();
        assertThat(response.code()).isEqualTo(422);
        assertThat(response.message()).contains("'nope'");
    }

    @Test
    void malformedLabelSelectorIsRejected() {
        AdmissionResponse response =
                review(view("task", "bad key!=x", null, null, null), AdmissionRequest.Verb.REPLACE);
        assertThat(response.allowed()).isFalse();
        assertThat(response.code()).isEqualTo(422);
        assertThat(response.message()).contains("invalid view query");
    }

    @Test
    void malformedFieldSelectorIsRejected() {
        AdmissionResponse response =
                review(view("task", null, "status ~~ done", null, null), AdmissionRequest.Verb.PATCH);
        assertThat(response.allowed()).isFalse();
        assertThat(response.code()).isEqualTo(422);
    }

    @Test
    void fieldSelectorOnUndeclaredFieldIsRejected() {
        AdmissionResponse response =
                review(view("task", null, "owner=alice", null, null), AdmissionRequest.Verb.CREATE);
        assertThat(response.allowed()).isFalse();
        assertThat(response.message()).contains("'owner'").contains("not declared as indexed");
    }

    @Test
    void sortOnUndeclaredFieldIsRejected() {
        AdmissionResponse response = review(view("task", null, null, "title", null), AdmissionRequest.Verb.CREATE);
        assertThat(response.allowed()).isFalse();
        assertThat(response.message()).contains("'title'").contains("cannot be sorted on");
    }

    @Test
    void sortOnListPathIsRejected() {
        AdmissionResponse response = review(view("task", null, null, "labels[]", null), AdmissionRequest.Verb.CREATE);
        assertThat(response.allowed()).isFalse();
    }

    @Test
    void tooManySortKeysAreRejected() {
        String sort =
                "priority,priority,priority,priority,priority,priority,priority,priority,priority,priority,priority";
        AdmissionResponse response = review(view("task", null, null, sort, null), AdmissionRequest.Verb.CREATE);
        assertThat(response.allowed()).isFalse();
        assertThat(response.message()).contains("sort has more than 10 keys");
    }

    @Test
    void tooLongFullTextQueryIsRejected() {
        String q = "a".repeat(257);
        AdmissionResponse response = review(view("task", null, null, null, q), AdmissionRequest.Verb.CREATE);
        assertThat(response.allowed()).isFalse();
    }
}
