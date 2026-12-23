package org.taskplan.server.admission;

import com.google.protobuf.NullValue;
import dev.cel.common.CelAbstractSyntaxTree;
import dev.cel.common.CelValidationException;
import dev.cel.common.types.SimpleType;
import dev.cel.compiler.CelCompiler;
import dev.cel.compiler.CelCompilerFactory;
import dev.cel.parser.CelStandardMacro;
import dev.cel.runtime.CelEvaluationException;
import dev.cel.runtime.CelRuntime;
import dev.cel.runtime.CelRuntimeFactory;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import org.taskplan.server.core.ApiExceptions.InvalidException;
import org.taskplan.server.core.ErrorCode;
import org.taskplan.server.core.SecretFields;
import tools.jackson.databind.JsonNode;

/**
 * The CEL expressions of expression hooks (PRD.md, Admission hooks; PRD-technical.md, Expression hooks).
 *
 * <p>An expression sees {@code object} (the candidate, null on delete), {@code oldObject} (the stored object, null on
 * create) and {@code request} ({@code verb}, {@code user.name}, {@code plan}, {@code type}, {@code id}, {@code dryRun}).
 * It is compiled once per text, when the {@code admission-hook} is written, and the compiled program is cached; a text
 * that does not compile or does not produce a bool is refused with 422.
 *
 * <p>Each evaluation is capped at {@code costLimit} evaluation steps (AST nodes). Exceeding the cap aborts the
 * evaluation with an exception, which the registry turns into a hook error under the hook's {@code failurePolicy}.
 */
public final class CelExpressions {

    /** Default cost limit, in evaluation steps, of one evaluation. */
    public static final long DEFAULT_COST_LIMIT = 10_000;

    /** Cached programs before the cache is emptied; hooks are few, so this only bounds stale texts. */
    private static final int MAX_CACHED_PROGRAMS = 512;

    private final CelCompiler compiler;
    private final CelRuntime runtime;
    private final long costLimit;
    private final Map<String, CelRuntime.Program> programs = new ConcurrentHashMap<>();

    /**
     * @param costLimit maximum evaluation steps of one evaluation; positive
     * @throws IllegalArgumentException when {@code costLimit} is not positive
     */
    public CelExpressions(long costLimit) {
        if (costLimit < 1) {
            throw new IllegalArgumentException("the CEL cost limit must be positive, got " + costLimit);
        }
        this.costLimit = costLimit;
        this.compiler = CelCompilerFactory.standardCelCompilerBuilder()
                .setStandardMacros(CelStandardMacro.STANDARD_MACROS)
                .addVar("object", SimpleType.DYN)
                .addVar("oldObject", SimpleType.DYN)
                .addVar("request", SimpleType.DYN)
                .build();
        this.runtime = CelRuntimeFactory.standardCelRuntimeBuilder().build();
    }

    /**
     * Checks an expression before its hook is stored: it must compile and must return a bool (or something only known at
     * run time, which is then checked on each evaluation).
     *
     * @throws InvalidException (422) when the expression does not compile or cannot return a bool
     */
    public void check(String expression) {
        program(expression);
    }

    /**
     * Evaluates an expression for one request.
     *
     * @return the value of the expression
     * @throws IllegalStateException when the expression does not return a bool, or is stopped by the cost limit
     * @throws RuntimeException when the expression does not compile or fails to evaluate
     */
    public boolean evaluate(String expression, AdmissionRequest request) {
        CelRuntime.Program program = program(expression);
        Map<String, Object> activation = new HashMap<>();
        activation.put("object", toCel(SecretFields.redact(request.type(), request.object())));
        activation.put("oldObject", toCel(SecretFields.redact(request.type(), request.oldObject())));
        activation.put("request", requestVariable(request));
        long[] steps = {0};
        Object result;
        try {
            result = program.trace(activation, (expr, value) -> {
                if (++steps[0] > costLimit) {
                    throw new CostLimitExceededException(costLimit);
                }
            });
        } catch (CelEvaluationException error) {
            throw new IllegalStateException("expression failed: " + error.getMessage(), error);
        }
        if (!(result instanceof Boolean value)) {
            throw new IllegalStateException("expression must return bool, got "
                    + (result == null ? "null" : result.getClass().getSimpleName()));
        }
        return value;
    }

    private CelRuntime.Program program(String expression) {
        Objects.requireNonNull(expression, "expression");
        CelRuntime.Program cached = programs.get(expression);
        if (cached != null) {
            return cached;
        }
        CelAbstractSyntaxTree ast;
        try {
            ast = compiler.compile(expression).getAst();
        } catch (CelValidationException error) {
            throw new InvalidException(
                    ErrorCode.SCHEMA_VIOLATION, "expression does not compile: " + error.getMessage(), List.of());
        }
        if (!SimpleType.BOOL.equals(ast.getResultType()) && !SimpleType.DYN.equals(ast.getResultType())) {
            throw new InvalidException(
                    ErrorCode.SCHEMA_VIOLATION, "expression must return bool, not " + ast.getResultType(), List.of());
        }
        CelRuntime.Program program;
        try {
            program = runtime.createProgram(ast);
        } catch (CelEvaluationException error) {
            throw new InvalidException(
                    ErrorCode.SCHEMA_VIOLATION, "expression cannot be prepared: " + error.getMessage(), List.of());
        }
        if (programs.size() >= MAX_CACHED_PROGRAMS) {
            programs.clear();
        }
        programs.put(expression, program);
        return program;
    }

    private static Map<String, Object> requestVariable(AdmissionRequest request) {
        Map<String, Object> user = new LinkedHashMap<>();
        user.put("name", request.user());
        Map<String, Object> variable = new LinkedHashMap<>();
        variable.put("verb", verbName(request.verb()));
        variable.put("user", user);
        variable.put("plan", request.plan());
        variable.put("type", request.type());
        variable.put("id", request.id());
        variable.put("dryRun", request.dryRun());
        return variable;
    }

    /** The verb as written in {@code match.verbs}. */
    private static String verbName(AdmissionRequest.Verb verb) {
        return switch (verb) {
            case CREATE -> "create";
            case REPLACE -> "update";
            case PATCH -> "patch";
            case DELETE -> "delete";
        };
    }

    /**
     * A wire object as CEL values: integers as Long, other numbers as Double. A JSON null, and a missing object (the
     * {@code object} of a delete), become CEL's null value: a Java null would leave the variable undeclared at run time.
     */
    static Object toCel(JsonNode node) {
        if (node == null || node.isNull()) {
            return NullValue.NULL_VALUE;
        }
        if (node.isObject()) {
            Map<String, Object> map = new LinkedHashMap<>();
            for (Map.Entry<String, JsonNode> field : node.properties()) {
                map.put(field.getKey(), toCel(field.getValue()));
            }
            return map;
        }
        if (node.isArray()) {
            List<Object> list = new ArrayList<>();
            node.forEach(item -> list.add(toCel(item)));
            return list;
        }
        if (node.isBoolean()) {
            return node.asBoolean();
        }
        if (node.isIntegralNumber()) {
            return node.asLong();
        }
        if (node.isNumber()) {
            return node.asDouble();
        }
        return node.asString();
    }

    /** Stops an evaluation that took more steps than the cost limit. */
    static final class CostLimitExceededException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        CostLimitExceededException(long costLimit) {
            super("expression exceeded the cost limit of " + costLimit + " evaluation steps");
        }
    }
}
