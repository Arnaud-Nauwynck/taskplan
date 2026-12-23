package org.taskplan.server.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.taskplan.server.core.ApiException;
import org.taskplan.server.core.ApiExceptions.AdmissionDeniedException;
import org.taskplan.server.core.ApiExceptions.AlreadyExistsException;
import org.taskplan.server.core.ApiExceptions.ForbiddenException;
import org.taskplan.server.core.ApiExceptions.GoneException;
import org.taskplan.server.core.ApiExceptions.InvalidException;
import org.taskplan.server.core.ApiExceptions.NotFoundException;
import org.taskplan.server.core.ApiExceptions.TooManyRequestsException;
import org.taskplan.server.core.ApiExceptions.UnauthorizedException;
import org.taskplan.server.core.ApiExceptions.VersionConflictException;
import org.taskplan.server.core.ErrorCode;
import org.taskplan.server.core.ResourceValidationException;

class ProblemAdviceTest {

    @RestController
    static class FailingController {

        @GetMapping("/fail/{kind}")
        String fail(@PathVariable String kind) {
            throw switch (kind) {
                case "not-found" -> new NotFoundException("no such task", "task/proj/2026-12-19:1");
                case "exists" -> new AlreadyExistsException("task already exists", "task/proj/x");
                case "conflict" -> new VersionConflictException("version 3 is stale", "task/proj/x");
                case "invalid" ->
                    new InvalidException(
                            ErrorCode.INVALID,
                            "bad field",
                            List.of(new ApiException.FieldError("/title", "must not be blank")));
                case "schema" -> new InvalidException(ErrorCode.SCHEMA_VIOLATION, "schema", List.of());
                case "cycle" -> new InvalidException(ErrorCode.CYCLE, "would close a cycle", List.of());
                case "dangling" -> new InvalidException(ErrorCode.INVALID_REFERENCE, "no such task", List.of());
                case "unauthorized" -> new UnauthorizedException("token expired");
                case "forbidden" -> new ForbiddenException("role lacks write");
                case "gone" -> new GoneException("revision 5 compacted");
                case "admission" -> new AdmissionDeniedException(422, "dag-cycle-check", "rejected by hook");
                case "throttled" -> new TooManyRequestsException("slow down");
                case "resource" -> new ResourceValidationException("title must not be blank");
                default -> new IllegalStateException("secret internal detail");
            };
        }

        @PostMapping(path = "/body", consumes = MediaType.APPLICATION_JSON_VALUE)
        String body(@RequestBody Object body) {
            return "ok";
        }
    }

    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.standaloneSetup(new FailingController())
                .setControllerAdvice(new ProblemAdvice())
                .build();
    }

    @Test
    void notFoundIsProblemJsonWithCodeAndResourceKey() throws Exception {
        mvc.perform(get("/fail/not-found"))
                .andExpect(status().isNotFound())
                .andExpect(
                        header().string("Content-Type", org.hamcrest.Matchers.startsWith("application/problem+json")))
                .andExpect(jsonPath("$.type").value("urn:taskplan:error:not_found"))
                .andExpect(jsonPath("$.title").value("Not Found"))
                .andExpect(jsonPath("$.status").value(404))
                .andExpect(jsonPath("$.detail").value("no such task"))
                .andExpect(jsonPath("$.code").value("not_found"))
                .andExpect(jsonPath("$.instance").value("/fail/not-found"))
                .andExpect(jsonPath("$.resourceKey").value("task/proj/2026-12-19:1"));
    }

    @Test
    void conflictsMapToCodesWith409() throws Exception {
        mvc.perform(get("/fail/exists"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("already_exists"));
        mvc.perform(get("/fail/conflict"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("version_conflict"));
    }

    @Test
    void invalidRequestsCarryFieldErrorsAndFollowTheirCode() throws Exception {
        mvc.perform(get("/fail/invalid"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("invalid"))
                .andExpect(jsonPath("$.errors[0].pointer").value("/title"))
                .andExpect(jsonPath("$.errors[0].message").value("must not be blank"));
        mvc.perform(get("/fail/schema"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("schema_violation"));
        mvc.perform(get("/fail/cycle"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("cycle"));
        mvc.perform(get("/fail/dangling"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("invalid_reference"));
    }

    @Test
    void authErrorsGoneAndThrottlingMapToTheirStatus() throws Exception {
        mvc.perform(get("/fail/unauthorized"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("unauthorized"));
        mvc.perform(get("/fail/forbidden"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("forbidden"));
        mvc.perform(get("/fail/gone"))
                .andExpect(status().isGone())
                .andExpect(jsonPath("$.code").value("compacted"));
        mvc.perform(get("/fail/throttled"))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value("too_many_requests"));
    }

    @Test
    void admissionDenialTakesStatusFromHookAndNamesTheHook() throws Exception {
        mvc.perform(get("/fail/admission"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("admission_denied"))
                .andExpect(jsonPath("$.hook").value("dag-cycle-check"));
    }

    @Test
    void resourceValidationIsAnInvalidRequest() throws Exception {
        mvc.perform(get("/fail/resource"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("invalid"));
    }

    @Test
    void unexpectedErrorsAreInternalAndDoNotLeakTheirMessage() throws Exception {
        mvc.perform(get("/fail/boom"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value("internal"))
                .andExpect(jsonPath("$.detail").value("Internal server error"))
                .andExpect(content()
                        .string(org.hamcrest.Matchers.not(
                                org.hamcrest.Matchers.containsString("secret internal detail"))));
    }

    @Test
    void malformedJsonIsAnInvalidRequest() throws Exception {
        mvc.perform(post("/body").contentType(MediaType.APPLICATION_JSON).content("{"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("invalid"))
                .andExpect(
                        header().string("Content-Type", org.hamcrest.Matchers.startsWith("application/problem+json")));
    }

    @Test
    void errorsRaisedBeforeAHandlerIsChosenKeepSpringsProblemBody() throws Exception {
        // Spring's DefaultHandlerExceptionResolver answers these (no handler matched), so the advice does not add
        // the taskplan code. Tracked as follow-up work; only the status and media type are asserted here.
        mvc.perform(get("/body"))
                .andExpect(status().isMethodNotAllowed())
                .andExpect(
                        header().string("Content-Type", org.hamcrest.Matchers.startsWith("application/problem+json")));
    }

    @Test
    void everyErrorCodeHasStableWireValueAndStatus() {
        assertThat(ErrorCode.values()).extracting(ErrorCode::code).doesNotHaveDuplicates();
        assertThat(ErrorCode.NOT_FOUND.status()).isEqualTo(404);
        assertThat(ErrorCode.forStatus(500)).isEqualTo(ErrorCode.INTERNAL);
        assertThat(ErrorCode.forStatus(422)).isEqualTo(ErrorCode.INVALID);
    }

    @Test
    void invalidExceptionRejectsNonInvalidCodes() {
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> new InvalidException(ErrorCode.NOT_FOUND, "x", List.of()))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
