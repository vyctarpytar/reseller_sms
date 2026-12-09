package com.spa.smart_gate_springboot.messaging.send_message.safaricom_rest;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The malformed numbers seen on prod must never be batched to Safaricom. */
class SafaricomRestBulkServiceMsisdnTest {

    @Test
    void acceptsKenyanMsisdns() {
        assertTrue(SafaricomRestBulkService.isValidMsisdn("254722728824"));
        assertTrue(SafaricomRestBulkService.isValidMsisdn("254759905067"));
        assertTrue(SafaricomRestBulkService.isValidMsisdn("254114705978"));
    }

    @Test
    void rejectsMalformedMsisdns() {
        for (String bad : new String[]{
                "25415103599",      // 11 digits
                "2541170000",       // 10 digits
                "25424935011",      // 11 digits
                "25470700930150",   // 14 digits
                "0796077182",       // local format
                "0728409393",
                "245720770620",     // 12 digits, 254 typed as 245
                "254472805160",     // 12 digits, not a Kenyan mobile range
                "254421278057",
                "032605L", "062608s",
                "+254722728824", "", " ", null}) {
            assertFalse(SafaricomRestBulkService.isValidMsisdn(bad), "should be rejected: " + bad);
        }
    }
}
