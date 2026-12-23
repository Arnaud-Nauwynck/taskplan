package org.taskplan.cli.client;

/**
 * Maps an API result to the process exit code agents branch on (PRD.md, Exit codes).
 *
 * <ul>
 *   <li>{@value #OK}: 2xx</li>
 *   <li>{@value #NOTHING_READY}: 204 from {@code next --claim}, nothing could be claimed</li>
 *   <li>{@value #CONFLICT}: 409</li>
 *   <li>{@value #NOT_FOUND}: 404</li>
 *   <li>{@value #INVALID_INPUT}: 400, 422 and other client errors</li>
 *   <li>{@value #AUTH}: 401, 403</li>
 *   <li>{@value #UNAVAILABLE}: 5xx, 429, network errors and any other status</li>
 * </ul>
 */
public final class ExitCodes {

    public static final int OK = 0;
    public static final int NOTHING_READY = 2;
    public static final int CONFLICT = 3;
    public static final int NOT_FOUND = 4;
    public static final int INVALID_INPUT = 5;
    public static final int AUTH = 6;
    public static final int UNAVAILABLE = 7;

    private ExitCodes() {}

    /**
     * The exit code for {@code result}.
     *
     * @param nextClaim true for {@code next --claim}, where an empty 204 means that nothing was ready
     */
    public static int of(ApiResult result, boolean nextClaim) {
        int status = result.status();
        if (status == ApiResult.NO_RESPONSE) {
            return UNAVAILABLE;
        }
        if (status >= 200 && status < 300) {
            return status == 204 && nextClaim ? NOTHING_READY : OK;
        }
        return switch (status) {
            case 401, 403 -> AUTH;
            case 404 -> NOT_FOUND;
            case 409 -> CONFLICT;
            case 429 -> UNAVAILABLE;
            default -> status >= 400 && status < 500 ? INVALID_INPUT : UNAVAILABLE;
        };
    }
}
