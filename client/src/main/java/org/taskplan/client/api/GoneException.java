package org.taskplan.client.api;

/** 410 Gone: the watch cannot resume from its version (compacted or ahead of the server). The caller lists again. */
public final class GoneException extends ApiException {

    private static final long serialVersionUID = 1L;

    public GoneException(String message, String body) {
        super(410, message, body);
    }
}
