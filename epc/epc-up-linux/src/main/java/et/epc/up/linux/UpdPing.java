package et.epc.up.linux;

/** {@code PING} reply of the epc-upd control protocol: daemon version and installed sessions. */
public record UpdPing(int version, int sessions) {
}
