package org.taskplan.client.api;

/** The server refused a request or ended a watch with an error status. */
public class ApiException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final int status;
    private final String body;

    /**
     * @param status the HTTP status (or the status of a watch's ERROR event)
     * @param body the problem document the server sent, as received (may be empty)
     */
    public ApiException(int status, String message, String body) {
        super(message);
        this.status = status;
        this.body = body == null ? "" : body;
    }

    /** The HTTP status of the refusal. */
    public int status() {
        return status;
    }

    /** The problem+json body the server sent, as received. */
    public String body() {
        return body;
    }
}
