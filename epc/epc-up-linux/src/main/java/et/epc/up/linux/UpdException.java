package et.epc.up.linux;

/**
 * The epc-upd daemon could not be reached or did not answer: connect/read timeout, closed
 * connection, or an unexpected reply. Distinct from {@link UpdError}, which is a daemon answer.
 */
public final class UpdException extends RuntimeException {

    public UpdException(String message) {
        super(message);
    }

    public UpdException(String message, Throwable cause) {
        super(message, cause);
    }
}
