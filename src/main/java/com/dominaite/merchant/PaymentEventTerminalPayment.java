package com.dominaite.merchant;

/**
 * Which terminal payment a {@code payment.*} event belongs to. Set on a payment taken on a
 * terminal that you started with {@link DominaiteClient#createTerminalPayment}.
 */
public final class PaymentEventTerminalPayment {

    private String id;
    private String terminalReference;
    private String reference;

    private PaymentEventTerminalPayment() {
    }

    /** The same id as on the terminal payment's read. */
    public String getId() {
        return id;
    }

    /** TP and 16 characters: the invoice number the terminal used for the sale. */
    public String getTerminalReference() {
        return terminalReference;
    }

    /** The reference your register sent with the terminal payment, or null when it sent none. */
    public String getReference() {
        return reference;
    }
}
