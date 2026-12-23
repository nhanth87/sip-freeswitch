package et.epc.up.linux;

/** A daemon {@code ERR <code> <text>} reply: the request was answered and rejected. */
public final class UpdError extends RuntimeException {

    private final String code;

    public UpdError(String code, String text) {
        super(code + (text == null || text.isBlank() ? "" : " " + text));
        this.code = code;
    }

    /** Protocol error code ({@code SYNTAX}, {@code NOTFOUND}, {@code CONFLICT}, {@code LIMIT}). */
    public String code() {
        return code;
    }
}
