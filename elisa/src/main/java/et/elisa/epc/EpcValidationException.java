package et.elisa.epc;

/** A rejected console input, carrying the API field name it belongs to. */
public class EpcValidationException extends RuntimeException {

    private final String field;

    public EpcValidationException(String field, String message) {
        super(message);
        this.field = field;
    }

    public String field() {
        return field;
    }
}
