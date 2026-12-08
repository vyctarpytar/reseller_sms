package com.spa.smart_gate_springboot.crons;

import com.spa.smart_gate_springboot.utils.AppTime;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.spa.smart_gate_springboot.messaging.send_message.MsgMessageQueueArc;
import com.spa.smart_gate_springboot.messaging.send_message.MsgMessageQueueArcRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import okhttp3.MediaType;
import okhttp3.RequestBody;
import okhttp3.ResponseBody;
import org.apache.http.util.TextUtils;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import retrofit2.Response;

import java.time.LocalDateTime;
import java.util.List;

/**
 * Cron that pushes delivery reports back to client servers.
 * <p>
 * Two flows, both POSTing a {@link ClientDeliveryPayload} to the client's callback URL:
 * <ul>
 *   <li><b>Delivery callbacks</b> – messages with a delivery report from the carrier
 *       (msg_delivered_date set) that have not yet been pushed to the client.</li>
 *   <li><b>Stuck/never-sent callbacks</b> – messages that never received a delivery
 *       report and are stuck in a non-deliverable status (e.g. PENDING_CREDIT) past a
 *       grace period, so the client is told the message was not delivered.</li>
 * </ul>
 * If the client server is unreachable the attempt is retried at most once every
 * {@code retryIntervalMinutes} (default 30), up to {@code maxRetries} times, after
 * which the row is marked {@code CALLBACK_FAILED} and dropped.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class ClientDeliveryResponses {

    private static final int PAGE_SIZE = 1000;
    /** Parallel callback streams per client host, so one big client can't take every thread. */
    private static final int STREAMS_PER_HOST = 4;
    /** Consecutive failures after which a stream stops calling that host until the next tick. */
    private static final int HOST_FAILURE_LIMIT = 3;

    /**
     * Callbacks used to go out one at a time on the scheduler thread: at 5s connect / 10s read a single
     * unreachable client cost up to 15s per row, and every other tenant's callbacks waited behind it
     * (~13/s ceiling even when everyone answered). Now hosts run in parallel on this bounded pool.
     */
    private final java.util.concurrent.ExecutorService callbackPool = java.util.concurrent.Executors.newFixedThreadPool(16, r -> {
        Thread t = new Thread(r, "clientCallback");
        t.setDaemon(true);
        return t;
    });

    @jakarta.annotation.PreDestroy
    void shutdownPool() {
        callbackPool.shutdown();
    }
    private static final MediaType JSON = MediaType.parse("application/json; charset=utf-8");

    /** How long to wait before retrying a failed callback. */
    @Value("${sms.callback.retry-interval-minutes:30}")
    private long retryIntervalMinutes;

    /** Max number of attempts before giving up (controlled via the retry counter column). */
    @Value("${sms.callback.max-retries:10}")
    private int maxRetries;

    /**
     * Grace period before a never-sent message (PENDING_CREDIT / RS_CREDIT_ISSUE) is reported to the
     * client as failed. Its only purpose is the top-up window: if the account funds within this window
     * the message is auto-resent in place (CreditService.loadCredit -> resendPendingSMSAccountCredit ->
     * SmsDispatchService.debitAndResend), which flips it out of PENDING_CREDIT so it leaves this query
     * and the client gets a real delivery callback instead of a premature failure. Kept short (15 min)
     * so a genuine out-of-credit failure reaches the client quickly rather than after hours.
     */
    @Value("${sms.callback.stuck-grace-minutes:15}")
    private long stuckGraceMinutes;

    /** Statuses that mean a message was never sent and won't progress on its own. */
    @Value("${sms.callback.failed-statuses:PENDING_CREDIT,RS_CREDIT_ISSUE}")
    private List<String> stuckStatuses;

    private final MsgMessageQueueArcRepository arcRepository;
    private final ObjectMapper objectMapper;

    /** Retrofit client; the OkHttp interceptor logs the full request and response. */
    private final ClientCallbackInterface callbackClient;

    /** Delivered messages: push the carrier delivery report to the client. */
    @Scheduled(initialDelayString = "${sms.scheduling.startup-delay-ms:60000}", fixedDelay = 15_000)
    public void sendPendingDeliveryCallbacks() {
        try {
            LocalDateTime retryBefore = AppTime.now().minusMinutes(retryIntervalMinutes);
            Pageable pageable = PageRequest.of(0, PAGE_SIZE);
            Page<MsgMessageQueueArc> page = arcRepository.findPendingClientCallbacks(
                    retryBefore, AppTime.today().minusDays(3), pageable);
            List<MsgMessageQueueArc> pending = page.getContent();
            if (pending.isEmpty()) {
                return;
            }
            log.info("Dispatching {} delivery callback(s)", pending.size());
            dispatchAll(pending);
        } catch (Exception e) {
            log.error("Error running delivery callback cron: {}", e.getMessage(), e);
        }
    }

    /** Never-sent / stuck messages: tell the client the message was not delivered. */
    @Scheduled(initialDelayString = "${sms.scheduling.startup-delay-ms:60000}", fixedDelay = 5 * 60_000)
    public void sendStuckMessageCallbacks() {
        try {
            LocalDateTime now = AppTime.now();
            LocalDateTime retryBefore = now.minusMinutes(retryIntervalMinutes);
            LocalDateTime stuckBefore = now.minusMinutes(stuckGraceMinutes);
            Pageable pageable = PageRequest.of(0, PAGE_SIZE);
            Page<MsgMessageQueueArc> page =
                    arcRepository.findStuckClientCallbacks(
                            stuckStatuses, stuckBefore, retryBefore, now.toLocalDate().minusDays(3), pageable);
            List<MsgMessageQueueArc> pending = page.getContent();
            if (pending.isEmpty()) {
                return;
            }
            log.info("Dispatching {} stuck-message callback(s)", pending.size());
            dispatchAll(pending);
        } catch (Exception e) {
            log.error("Error running stuck-message callback cron: {}", e.getMessage(), e);
        }
    }

    /**
     * Send a tick's callbacks: grouped by client host, each host split into up to STREAMS_PER_HOST
     * sequential streams, all streams in parallel on callbackPool. A stream that sees HOST_FAILURE_LIMIT
     * failures in a row leaves the rest of its rows for the next tick (untouched, so no attempt is
     * counted against them). Returns when every stream has finished.
     */
    private void dispatchAll(List<MsgMessageQueueArc> pending) {
        java.util.Map<String, List<MsgMessageQueueArc>> byHost = new java.util.LinkedHashMap<>();
        for (MsgMessageQueueArc m : pending) {
            byHost.computeIfAbsent(hostOf(m.getMsgCallbackUrl()), k -> new java.util.ArrayList<>()).add(m);
        }
        List<java.util.concurrent.Callable<Void>> streams = new java.util.ArrayList<>();
        for (List<MsgMessageQueueArc> rows : byHost.values()) {
            int n = Math.min(STREAMS_PER_HOST, rows.size());
            for (int i = 0; i < n; i++) {
                List<MsgMessageQueueArc> stream = new java.util.ArrayList<>();
                for (int j = i; j < rows.size(); j += n) stream.add(rows.get(j));
                streams.add(() -> {
                    int consecutiveFailures = 0;
                    for (MsgMessageQueueArc m : stream) {
                        if (consecutiveFailures >= HOST_FAILURE_LIMIT) {
                            log.warn("Callback host {} failing — deferring {} callback(s) to the next run",
                                    hostOf(m.getMsgCallbackUrl()), stream.size());
                            break;
                        }
                        consecutiveFailures = dispatchCallback(m) ? 0 : consecutiveFailures + 1;
                    }
                    return null;
                });
            }
        }
        try {
            callbackPool.invokeAll(streams);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static String hostOf(String url) {
        try {
            String host = java.net.URI.create(url.trim()).getHost();
            return host == null ? url : host.toLowerCase();
        } catch (Exception e) {
            return String.valueOf(url);
        }
    }

    /** @return true when the client accepted the callback (or there was nothing to send). */
    private boolean dispatchCallback(MsgMessageQueueArc m) {
        if (TextUtils.isEmpty(m.getMsgCallbackUrl())) {
            return true;
        }
        ClientDeliveryPayload payload = ClientDeliveryPayload.from(m);

        RequestBody body;
        try {
            body = RequestBody.create(objectMapper.writeValueAsString(payload), JSON);
        } catch (Exception e) {
            log.warn("Failed to serialise callback payload msgId={}: {}", m.getMsgId(), e.getMessage(), e);
            handleFailure(m, "payload serialise error: " + e);
            return true; // not the host's fault
        }

        try {
            Response<ResponseBody> response =
                    callbackClient.sendCallback(m.getMsgCallbackUrl(), body).execute();

            if (response.isSuccessful()) {
                if (response.body() != null) {
                    response.body().close();
                }
                arcRepository.markClientCallbackNotified(m.getMsgId(), AppTime.now());
                log.info("Delivery callback delivered msgId={} url={} httpStatus={}",
                        m.getMsgId(), m.getMsgCallbackUrl(), response.code());
                return true;
            } else {
                if (response.errorBody() != null) {
                    response.errorBody().close();
                }
                // Full request/response JSON is logged by CallbackLoggingInterceptor.
                handleFailure(m, response.code() + " " + response.message());
                return false;
            }
        } catch (Exception e) {
            // Log the full stack trace so the exact failure point is visible (the request may
            // never reach the interceptor, e.g. a body-serialisation error inside Retrofit).
            log.warn("Delivery callback errored msgId={} url={}", m.getMsgId(), m.getMsgCallbackUrl(), e);
            handleFailure(m, e.toString());
            return false;
        }
    }

    private void handleFailure(MsgMessageQueueArc m, String reason) {
        int attempts = m.getMsgRetryCount() + 1;
        LocalDateTime attemptTime = AppTime.now();
        if (attempts >= maxRetries) {
            // Give up: mark the client delivery as failed so it is no longer picked up.
            // msg_status is left untouched so SMS resend/credit logic is unaffected.
            arcRepository.markClientCallbackFailed(m.getMsgId(), attempts, attemptTime);
            log.warn("Delivery callback gave up msgId={} url={} attempts={} reason={}",
                    m.getMsgId(), m.getMsgCallbackUrl(), attempts, reason);
        } else {
            // Keep status PENDING and bump the counter; the next run retries after the interval.
            arcRepository.updateClientCallbackRetry(m.getMsgId(), attempts, attemptTime);
            log.warn("Delivery callback failed (retry in {}min) msgId={} url={} attempt={} reason={}",
                    retryIntervalMinutes, m.getMsgId(), m.getMsgCallbackUrl(), attempts, reason);
        }
    }
}
