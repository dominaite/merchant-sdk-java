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
     * The payment record's own status now, one of {@link TransactionStatuses#ALL} such as
     * {@code succeeded}. It is NOT a terminal payment status: never compare it with
     * {@code approved} or {@code declined}. The value is open. For money, the payment record wins
     * over {@link TerminalPayment#getStatus()}.
     */
    public String getStatus() {
        return status;
    }

    /** When the request was linked to the payment record. */
    public Instant getLinkedAt() {
        return linkedAt;
    }
}
