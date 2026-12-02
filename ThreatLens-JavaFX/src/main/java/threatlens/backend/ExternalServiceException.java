package threatlens.backend;

/** An optional service (API or AI) could not give an answer. The message is safe to show to the user (it never contains keys). */
public class ExternalServiceException extends Exception {
    public final boolean retryable;
    public ExternalServiceException(String message, boolean retryable) { super(message); this.retryable = retryable; }
}
