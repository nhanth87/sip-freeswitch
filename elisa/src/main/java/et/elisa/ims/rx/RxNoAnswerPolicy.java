package et.elisa.ims.rx;

/** Operator policy for an absent/unusable answer; TS 29.214 §4.4.3 leaves this to operator policy. */
public enum RxNoAnswerPolicy {
    RELEASE,
    CONTINUE
}
