package org.taskplan.server.core;

/** A resource or one of its fields violates the generic resource model rules: HTTP 400 {@code invalid}. */
public class ResourceValidationException extends ApiExceptions.InvalidException {

    private static final long serialVersionUID = 1L;

    public ResourceValidationException(String message) {
        super(message);
    }
}
