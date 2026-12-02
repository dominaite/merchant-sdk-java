package com.dominaite.merchant;

import java.time.Instant;

/**
 * The payment record linked to a terminal payment. Only a read carries it, and only once the
 * payment is linked to its record.
 */
public final class TerminalPaymentTransaction {

    private String id;
    private String status;
    private Instant linkedAt;

    private TerminalPaymentTransaction() {
    }

    /**
     * The id of the payment record: the {@code transactionId} of this sale's {@code payment.*}
     * webhooks. A terminal key refunds the sale with it.
     */
    public String getId() {
        return id;
    }

    /**
     * The payment record's status now, a string like the status of the terminal payment. For
     * money, the payment record wins over {@link TerminalPayment#getStatus()}.
     */
    public String getStatus() {
        return status;
    }

    /** When the request was linked to the payment record. */
    public Instant getLinkedAt() {
        return linkedAt;
    }
}
