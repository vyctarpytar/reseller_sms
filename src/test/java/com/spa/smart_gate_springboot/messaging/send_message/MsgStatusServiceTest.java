package com.spa.smart_gate_springboot.messaging.send_message;

import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MsgStatusServiceTest {

    private final JdbcTemplate jdbc = Mockito.mock(JdbcTemplate.class);
    private final MsgStatusService service = new MsgStatusService(jdbc);

    @Test
    void aStatusIsWrittenOnceNoMatterHowOftenItIsSeen() {
        for (int i = 0; i < 5; i++) service.register("Sendername blacklisted");
        verify(jdbc, times(1)).update(anyString(), eq("Sendername blacklisted"), any());
    }

    @Test
    void blankNullAndOversizedStatusesAreIgnored() {
        service.register(null);
        service.register("   ");
        service.register("x".repeat(256));
        verify(jdbc, never()).update(anyString(), any(Object[].class));
    }

    @Test
    void aFailedInsertDoesNotThrowAndIsRetriedOnTheNextSighting() {
        when(jdbc.update(anyString(), eq("Network Failure"), any())).thenThrow(new RuntimeException("db down")).thenReturn(1);
        service.register("Network Failure");   // swallowed
        service.register("Network Failure");   // retried, succeeds
        service.register("Network Failure");   // now known
        verify(jdbc, times(2)).update(anyString(), eq("Network Failure"), any());
    }

    @Test
    void theListIsCachedAndReloadedAfterANewStatusIsRegistered() {
        when(jdbc.queryForList(anyString(), eq(String.class))).thenReturn(List.of("SENT"));
        service.all();
        service.all();
        verify(jdbc, times(1)).queryForList(anyString(), eq(String.class));

        service.register("Brand New");
        when(jdbc.queryForList(anyString(), eq(String.class))).thenReturn(List.of("Brand New", "SENT"));
        assertEquals(List.of("Brand New", "SENT"), service.all());
    }

    @Test
    void anEmptyTableIsNotCached() {
        when(jdbc.queryForList(anyString(), eq(String.class))).thenReturn(List.of());
        service.all();
        service.all();
        verify(jdbc, times(2)).queryForList(anyString(), eq(String.class));
    }
}
