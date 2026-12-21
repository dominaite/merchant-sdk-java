package com.dominaite.merchant;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;

/**
 * A register-started card payment on a terminal. The gateway leaves out a field that has no
 * value, so an optional field is null here.
 */
public final class TerminalPayment extends ApiResult {

    private String id;
    private String status;
    private String tid;
    private long amount;
    private String currency;
    private String reference;
    private String terminalReference;
    private Instant createdAt;
    private Instant expiresAt;
    private Instant claimedAt;
    private Instant completedAt;
    private TerminalPaymentResult result;
    private TerminalPaymentTransaction transaction;
    private String cancelReason;
    @JsonIgnore
    private JsonNode raw;

    private TerminalPayment() {
    }

    /** The id to read the payment with. */
    public String getId() {
        return id;
    }

    /**
     * One of {@link TerminalPaymentStatuses#ALL}. The value is open: a status this SDK does not
     * know arrives as sent and counts as not final.
     */
    public String getStatus() {
        return status;
    }

    public String getTid() {
        return tid;
    }

    /** In MINOR units, as you sent it. */
    public long getAmount() {
        return amount;
    }

    public String getCurrency() {
        return currency;
    }

    /** The reference you sent, or null when you sent none. */
    public String getReference() {
        return reference;
    }

    /** TP and 16 characters: the invoice number the terminal uses for the sale. */
    public String getTerminalReference() {
        return terminalReference;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    /** {@link #getCreatedAt()} plus 90 seconds: a request no app has taken by then is expired. */
    public Instant getExpiresAt() {
        return expiresAt;
    }

    /** When the app on the terminal took the request, or null before that. */
    public Instant getClaimedAt() {
        return claimedAt;
    }

    /** When the payment reached its current final status, or null before that. */
    public Instant getCompletedAt() {
        return completedAt;
    }

    /**
     * What the terminal reported. Set on {@code approved}, {@code declined} and {@code unknown}
     * only. It is an empty object, not null, on an {@code unknown} the terminal never reported.
     */
    public TerminalPaymentResult getResult() {
        return result;
    }

    /**
     * Reads only: the create and its replay leave it out. The payment record of this sale, or
     * null until the payment is linked to it. It can arrive later than the status.
     */
    public TerminalPaymentTransaction getTransaction() {
        return transaction;
    }

    /**
     * Set on a {@code cancelled} payment only, else null: the code the create answered, for
     * example {@code TERMINAL_PAYMENT_NO_DEVICE}, {@code TERMINAL_PAYMENT_MULTIPLE_DEVICES},
     * {@code TERMINAL_PAYMENT_DEVICE_OFFLINE} or {@code IDENTITY_UNAVAILABLE}. The value is open:
     * a code this SDK does not know arrives as sent.
     */
    public String getCancelReason() {
        return cancelReason;
    }

    /** The JSON object this was read from, with every field, also the ones this class does not model. */
    public JsonNode getRaw() {
        return raw;
    }

    void setRaw(JsonNode raw) {
        this.raw = raw;
    }

    /** True when the status is {@code approved}. Look at {@link #getTransaction()} for the money. */
    public boolean isApproved() {
        return TerminalPaymentStatuses.APPROVED.equals(status);
    }

    /**
     * True when the status is in {@link TerminalPaymentStatuses#FINAL}, which ends the wait. A
     * status this SDK does not know is not final. {@code unknown} is final here, but it can still
     * move to {@code approved} or {@code declined}.
     */
    public boolean isFinal() {
        return status != null && TerminalPaymentStatuses.FINAL.contains(status);
    }
}
