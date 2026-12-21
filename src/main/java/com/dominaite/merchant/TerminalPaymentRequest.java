package com.dominaite.merchant;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The body of {@link DominaiteClient#createTerminalPayment}: a card payment that your register
 * starts on one of your terminals. Immutable: build it with {@link #builder()}.
 */
@JsonPropertyOrder({"tid", "amount", "currency", "reference"})
public final class TerminalPaymentRequest {

    private final String tid;
    private final long amount;
    private final String currency;
    private final String reference;
    @JsonIgnore
    private final String idempotencyKey;
    @JsonIgnore
    private final Map<String, Object> extra;

    private TerminalPaymentRequest(Builder b) {
        this.tid = b.tid;
        this.amount = b.amount;
        this.currency = b.currency;
        this.reference = b.reference;
        this.idempotencyKey = b.idempotencyKey;
        this.extra = Collections.unmodifiableMap(new LinkedHashMap<>(b.extra));
    }

    public static Builder builder() {
        return new Builder();
    }

    /** A builder with every field of this object, to change one and build again. */
    public Builder toBuilder() {
        Builder b = new Builder();
        b.tid = tid;
        b.amount = amount;
        b.currency = currency;
        b.reference = reference;
        b.idempotencyKey = idempotencyKey;
        b.extra.putAll(extra);
        return b;
    }

    public String getTid() {
        return tid;
    }

    public long getAmount() {
        return amount;
    }

    public String getCurrency() {
        return currency;
    }

    public String getReference() {
        return reference;
    }

    public String getIdempotencyKey() {
        return idempotencyKey;
    }

    public Map<String, Object> getExtra() {
        return extra;
    }

    /** Builds a {@link TerminalPaymentRequest}. */
    public static final class Builder {

        private String tid;
        private long amount;
        private String currency;
        private String reference;
        private String idempotencyKey;
        private final Map<String, Object> extra = new LinkedHashMap<>();

        private Builder() {
        }

        /** Required. The terminal's TID, as you see it on the terminal. At most 50 characters. */
        public Builder tid(String tid) {
            this.tid = tid;
            return this;
        }

        /**
         * Required. MINOR units of the currency exponent the gateway uses: 10100 is 101.00 EUR,
         * and 1500 is 1,500 HUF (see {@link MinorUnits}). Must be positive.
         */
        public Builder amount(long amount) {
            this.amount = amount;
            return this;
        }

        /** Required. The ISO 4217 code in upper case. It must be the currency the terminal takes. */
        public Builder currency(String currency) {
            this.currency = currency;
            return this;
        }

        /** Your own reference for the sale, at most 64 characters. Echoed on reads and webhooks. */
        public Builder reference(String reference) {
            this.reference = reference;
            return this;
        }

        /**
         * Required. It travels in the header and in the signature, never in the body. Derive it
         * from YOUR sale (the receipt or basket id) and its attempt number with
         * {@link IdempotencyKeys#forOrder}, never at random per call. A retry of the same attempt
         * (network error, 5xx) sends the same key. A new attempt uses the next number. The
         * exceptions are {@code IDENTITY_UNAVAILABLE} (503) and
         * {@code TERMINAL_PAYMENT_DEVICE_OFFLINE}: the request was cancelled, so the next call
         * needs a new key, the next attempt number. The same key with the same body answers the
         * same payment and never starts a second one. A new key always starts a new payment.
         */
        public Builder idempotencyKey(String idempotencyKey) {
            this.idempotencyKey = idempotencyKey;
            return this;
        }

        /**
         * A body field this SDK version does not model yet. A field the request sets itself
         * wins over an extra one with the same name.
         */
        public Builder extra(String name, Object value) {
            this.extra.put(name, value);
            return this;
        }

        public TerminalPaymentRequest build() {
            return new TerminalPaymentRequest(this);
        }
    }
}
