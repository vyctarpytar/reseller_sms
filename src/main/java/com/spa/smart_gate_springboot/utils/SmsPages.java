package com.spa.smart_gate_springboot.utils;

/**
 * The ONE rule for how many billable pages an SMS is: {@value #CHARS_PER_PAGE} characters per page,
 * rounded up, minimum 1. Every billing path (gate, API, Airtel, system SMS, top-up resend) and the
 * usage reports must use this, so what we charge and what we report can never drift apart.
 *
 * <p>150 is deliberately below the carriers' own split (160 single / 153 per part of a multi-part
 * GSM-7 SMS), so a long message is never billed fewer pages than the carrier sends.
 */
public final class SmsPages {

    public static final int CHARS_PER_PAGE = 150;

    private SmsPages() {
    }

    public static int of(String message) {
        if (message == null || message.isEmpty()) return 1;
        return Math.max(1, (message.length() + CHARS_PER_PAGE - 1) / CHARS_PER_PAGE);
    }
}
