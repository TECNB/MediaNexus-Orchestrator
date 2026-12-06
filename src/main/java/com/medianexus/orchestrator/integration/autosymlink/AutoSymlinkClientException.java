package com.medianexus.orchestrator.integration.autosymlink;

public class AutoSymlinkClientException extends RuntimeException {

    public AutoSymlinkClientException(String message) {
        super(message);
    }

    public AutoSymlinkClientException(String message, Throwable cause) {
        super(message, cause);
    }

    /** Only preflight code before the generation write boundary may create this exception. */
    public static final class NotSubmitted extends AutoSymlinkClientException {
        public NotSubmitted(RuntimeException cause) {
            super(cause.getMessage(), cause);
        }
    }
}
