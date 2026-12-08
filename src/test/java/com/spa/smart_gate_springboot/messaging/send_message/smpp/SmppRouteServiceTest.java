package com.spa.smart_gate_springboot.messaging.send_message.smpp;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SmppRouteServiceTest {

    @Test
    void tanzanianNumbersInAnyShape() {
        assertTrue(SmppRouteService.isTanzanian("255712345678"));
        assertTrue(SmppRouteService.isTanzanian("+255712345678"));
        assertTrue(SmppRouteService.isTanzanian("+255 712 345-678"));
        assertTrue(SmppRouteService.isTanzanian("255612345678"));
    }

    @Test
    void kenyanAndMalformedNumbersAreNotTanzanian() {
        assertFalse(SmppRouteService.isTanzanian("254712345678"));
        assertFalse(SmppRouteService.isTanzanian("0712345678"));   // local numbers are Kenyan
        assertFalse(SmppRouteService.isTanzanian("712345678"));
        assertFalse(SmppRouteService.isTanzanian("25571234567"));  // one digit short
        assertFalse(SmppRouteService.isTanzanian("2557123456789")); // one digit long
        assertFalse(SmppRouteService.isTanzanian(null));
        assertFalse(SmppRouteService.isTanzanian(""));
    }
}
