package com.dominaite.merchant;

import java.util.List;

/**
 * The statuses of a terminal payment (a register payment). The values are plain strings, so a
 * value the SDK has never seen never throws. Treat a value you do not recognise as still open.
 *
 * <p>These are NOT checkout or charge statuses. Do not use {@code isPaid()} or
 * {@code isTerminal()} of {@link CheckoutStatus} or {@link PaymentMethodCharge} for a terminal
 * payment: {@code cancelled} is in both lists, with another meaning. Use {@link #FINAL} or
 * {@link TerminalPayment#isFinal()}.
 */
public final class TerminalPaymentStatuses {

    /** Waiting for the app on the terminal to take the request, for at most 90 seconds. */
    public static final String PENDING = "pending";
    /** The app took the request and the customer pays on the terminal. */
    public static final String CLAIMED = "claimed";
    public static final String APPROVED = "approved";
    public static final String DECLINED = "declined";
    /**
     * The terminal may have charged the card and we do not know yet. It ends the wait, but it can
     * still move to {@code approved} or {@code declined}: do not charge again by any other way.
     */
    public static final String UNKNOWN = "unknown";
    public static final String CANCELLED = "cancelled";
    public static final String EXPIRED = "expired";

    /** Every value this SDK version knows, in the gateway's order. */
    public static final List<String> ALL = ErrorCodes.list(
        PENDING, CLAIMED, APPROVED, DECLINED, UNKNOWN, CANCELLED, EXPIRED);

    /**
     * The statuses that end the wait, in the gateway's order. {@code approved}, {@code declined},
     * {@code cancelled} and {@code expired} never change. {@code unknown} can still move: read
     * the payment again later.
     */
    public static final List<String> FINAL = ErrorCodes.list(APPROVED, DECLINED, UNKNOWN, CANCELLED, EXPIRED);

    private TerminalPaymentStatuses() {
    }
}
