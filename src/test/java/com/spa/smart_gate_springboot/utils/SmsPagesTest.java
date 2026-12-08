package com.spa.smart_gate_springboot.utils;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class SmsPagesTest {

    @Test
    void countsOneHundredFiftyCharactersPerPage() {
        assertEquals(1, SmsPages.of(null));
        assertEquals(1, SmsPages.of(""));
        assertEquals(1, SmsPages.of("a".repeat(150)));
        assertEquals(2, SmsPages.of("a".repeat(151)));
        assertEquals(2, SmsPages.of("a".repeat(160)));
        assertEquals(2, SmsPages.of("a".repeat(300)));
        assertEquals(3, SmsPages.of("a".repeat(301)));
    }
}
