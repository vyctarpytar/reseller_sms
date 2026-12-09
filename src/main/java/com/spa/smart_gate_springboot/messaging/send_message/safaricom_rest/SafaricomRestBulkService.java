package com.spa.smart_gate_springboot.messaging.send_message.safaricom_rest;

import com.spa.smart_gate_springboot.messaging.send_message.MsgMessageQueueArc;
import com.spa.smart_gate_springboot.messaging.send_message.MsgMessageQueueArcRepository;
import com.spa.smart_gate_springboot.messaging.send_message.SendMetadataCache;
import com.spa.smart_gate_springboot.messaging.send_message.safaricom_rest.dto.DsdpBulkDataSet;
import com.spa.smart_gate_springboot.messaging.send_message.safaricom_rest.dto.SafaricomRestSendRequest;
import com.spa.smart_gate_springboot.messaging.send_message.safaricom_rest.dto.SafaricomRestSendResponse;
import com.spa.smart_gate_springboot.utils.AppUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import okhttp3.ResponseBody;
import org.apache.http.util.TextUtils;
import org.springframework.stereotype.Service;
import retrofit2.Call;
import retrofit2.Converter;
import retrofit2.Response;
import retrofit2.Retrofit;

import java.io.IOException;
import java.lang.annotation.Annotation;
import java.util.ArrayList;
import java.util.List;

@Service
@Slf4j
@RequiredArgsConstructor
public class SafaricomRestBulkService {

    private final SafaricomRestInterface safaricomRestInterface;
    private final SafaricomRestAuthService safaricomRestAuthService;
    private final MsgMessageQueueArcRepository msgMessageQueueArcRepository;
    /** Sender-ID setup was re-queried per message; every SMS in a campaign resolves the same row. */
    private final SendMetadataCache metadataCache;
    private final SafaricomRestProperties safaricomRestProperties;
    /** Field name matters: it selects the v2 Retrofit bean over the v1 {@code safComRetrofit} one. */
    private final Retrofit safComRestRetrofit;

    public void sendSms(MsgMessageQueueArc msg) throws Exception {
        sendBatch(List.of(msg));
    }

    /**
     * Send several arcs in ONE DSDP request: every arc is one entry of {@code dataSet}, carrying its own
     * sender ({@code oa}), package and {@code uniqueId} (its msgCode, which is how the DLR finds it). One
     * carrier round trip for the whole batch instead of one per SMS. The response is for the request as a
     * whole, so every arc in it ends SENT or ERROR together; ERROR arcs are re-driven by the retry cron.
     *
     * <p>An arc whose sender can't be resolved is marked ERROR on its own and left out, so it can't sink
     * the rest. Throws only on transport failure (no token, I/O), which the caller turns into ERROR for
     * the whole batch.
     */
    public void sendBatch(List<MsgMessageQueueArc> msgs) throws Exception {
        if (msgs.isEmpty()) return;
        String accessToken = safaricomRestAuthService.getAccessToken();
        if (TextUtils.isEmpty(accessToken)) {
            throw new RuntimeException("[DSDP] Failed to obtain access token");
        }

        List<DsdpBulkDataSet> dataSets = new ArrayList<>(msgs.size());
        List<String> msgCodes = new ArrayList<>(msgs.size());
        for (MsgMessageQueueArc msg : msgs) {
            // One malformed number makes DSDP reject the WHOLE request (HTTP 403 "partnerId is required"),
            // which sank all 41 messages of a CSV batch. Validate before batching: a bad number fails alone,
            // final (retried=true) so the retry cron never picks it up again.
            if (!isValidMsisdn(msg.getMsgSubMobileNo())) {
                log.error("[DSDP] invalid MSISDN, not sent: msgCode={} msisdn={}", msg.getMsgCode(), msg.getMsgSubMobileNo());
                msgMessageQueueArcRepository.markInvalidNumber(msg.getMsgCode(),
                        "INVALID_MSISDN: expected 254[71]XXXXXXXX (12 digits), got '" + msg.getMsgSubMobileNo() + "'");
                continue;
            }
            try {
                dataSets.add(toDataSet(msg));
                msgCodes.add(msg.getMsgCode());
            } catch (Exception e) {
                log.error("[DSDP] cannot build send for msgCode={} sender={}: {}",
                        msg.getMsgCode(), msg.getMsgSenderIdName(), e.getMessage());
                updateMessageStatus(false, List.of(msg.getMsgCode()), 0,
                        "SEND_EXCEPTION: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            }
        }
        if (dataSets.isEmpty()) return;
        submit(dataSets, msgCodes, accessToken);
    }

    /**
     * POST one request. DSDP rejects a WHOLE request when any entry fails its validation (HTTP 403
     * "partnerId is required", or SC0039), whatever the entry's problem is, so a single bad message used to
     * sink a batch of 50 and the retry cron then re-sent the same poisoned batch. On such a rejection the
     * batch is split in half and each half re-sent; the valid messages get through and the culprit ends up
     * alone, where it is marked ERROR with the carrier's reason. Only validation rejections are split: a
     * timeout or 5xx is ambiguous (the carrier may have accepted it), and re-sending could duplicate.
     */
    private void submit(List<DsdpBulkDataSet> dataSets, List<String> msgCodes, String accessToken) throws Exception {
        SafaricomRestSendRequest request = SafaricomRestSendRequest.builder()
                .timeStamp(System.currentTimeMillis())
                .dataSet(dataSets)
                .build();

        // Time the carrier round trip — with batching, carrierMs is per REQUEST (size= messages in it).
        long startNanos = System.nanoTime();
        Response<SafaricomRestSendResponse> res = executeSend(request, accessToken);

        // One-shot 401 recovery: the token may have been revoked/expired between scheduled refreshes.
        if (res.code() == 401) {
            log.warn("[DSDP] Send got HTTP 401 — refreshing token and retrying once for {} message(s), first msgCode={}",
                    msgCodes.size(), msgCodes.get(0));
            accessToken = safaricomRestAuthService.refreshOnUnauthorized(accessToken);
            res = executeSend(request, accessToken);
        }
        long carrierMillis = (System.nanoTime() - startNanos) / 1_000_000L;

        // These codes can come back on either side of isSuccessful(), so parse the error body too rather
        // than collapsing every non-2xx to "HTTP_<code>" — that hid the carrier's own status code.
        SafaricomRestSendResponse body = res.isSuccessful() ? res.body() : parseError(res.errorBody());
        String statusCode = (body != null && !TextUtils.isEmpty(body.getStatusCode()))
                ? body.getStatusCode()
                : "HTTP_" + res.code();

        if (AppUtils.requiresTokenEviction(statusCode)) {
            // SC0029 / SC0012 — the token being replayed is spent or dead on Safaricom's side. Both come
            // back 200-level, so the 401 recovery above never fired; drop the cache here instead. The
            // messages are left ERROR, so the retry cron re-sends them against a freshly minted token.
            log.warn("[DSDP] statusCode={} ({}) for {} message(s) — evicting cached token so the retry logs in fresh",
                    statusCode, body != null ? body.getStatus() : "?", msgCodes.size());
            safaricomRestAuthService.evictTokens();
        }

        boolean rejected = res.code() == 403 || "SC0039".equalsIgnoreCase(statusCode);
        if (rejected && dataSets.size() > 1) {
            int mid = dataSets.size() / 2;
            log.warn("[DSDP] request of {} rejected (HTTP {} {}) — splitting to isolate the offending message",
                    dataSets.size(), res.code(), statusCode);
            submit(new ArrayList<>(dataSets.subList(0, mid)), new ArrayList<>(msgCodes.subList(0, mid)), accessToken);
            submit(new ArrayList<>(dataSets.subList(mid, dataSets.size())), new ArrayList<>(msgCodes.subList(mid, msgCodes.size())), accessToken);
            return;
        }

        boolean success = res.isSuccessful()
                && AppUtils.BULK_SMS_SEND_SUCCESS_STATUS_CODE.equalsIgnoreCase(statusCode);
        if (success) {
            log.info("[DSDP] sent size={} msgCode={} carrierMs={} status={} statusCode={}",
                    msgCodes.size(), msgCodes.get(0), carrierMillis, body.getStatus(), statusCode);
        } else {
            log.error("[DSDP] Send failed — size={} HTTP {} statusCode={} carrierMs={} msgCode={}",
                    msgCodes.size(), res.code(), statusCode, carrierMillis, msgCodes.get(0));
        }
        // A message rejected on its own keeps the carrier's wording, which is what the Sent screen shows.
        String reason = (!success && rejected && body != null && !TextUtils.isEmpty(body.getMessage()))
                ? statusCode + ": " + body.getMessage() : statusCode;
        updateMessageStatus(success, msgCodes, res.code(), reason);
    }

    /**
     * DSDP wants a Kenyan MSISDN: 254 + 9 digits starting 7 or 1. Length alone is not enough: "245720770620"
     * (254 typed as 245) is 12 digits and still made Safaricom reject its whole batch with SC0039.
     */
    static boolean isValidMsisdn(String msisdn) {
        return msisdn != null && KE_MSISDN.matcher(msisdn).matches();
    }

    private static final java.util.regex.Pattern KE_MSISDN = java.util.regex.Pattern.compile("^254[71]\\d{8}$");

    private DsdpBulkDataSet toDataSet(MsgMessageQueueArc msg) {
        SendMetadataCache.SenderMeta shortcodeSetup = metadataCache.sender(
                msg.getMsgSenderIdName().trim(), msg.getMsgAccId()
        );
        if (TextUtils.isEmpty(shortcodeSetup.senderType())) {
            throw new RuntimeException("Sender ID type not mapped for sender: " + msg.getMsgSenderIdName());
        }
        String packageId = shortcodeSetup.senderType().equalsIgnoreCase("TRANSACTION")
                ? safaricomRestProperties.getTransactionalPackageId()
                : safaricomRestProperties.getPromotionalPackageId();

        return DsdpBulkDataSet.builder()
                .userName(safaricomRestProperties.getSenderUserName())
                .channel(AppUtils.CHANNEL_SMS)
                .oa(shortcodeSetup.code())
                .msisdn(msg.getMsgSubMobileNo())
                .message(msg.getMsgMessage())
                .uniqueId(msg.getMsgCode())
                .actionResponseURL(safaricomRestProperties.getResponseUrl())
                .hashed("no")
                .packageId(packageId)
                .build();
    }

    private Response<SafaricomRestSendResponse> executeSend(SafaricomRestSendRequest request, String accessToken) throws IOException {
        Call<SafaricomRestSendResponse> call = safaricomRestInterface.sendBulkSms("Bearer " + accessToken, request);
        return call.execute();
    }

    /** Decode a non-2xx body into the same response shape; null if it is absent or unparseable. */
    private SafaricomRestSendResponse parseError(ResponseBody errorBody) {
        if (errorBody == null) return null;
        try {
            Converter<ResponseBody, SafaricomRestSendResponse> converter = safComRestRetrofit
                    .responseBodyConverter(SafaricomRestSendResponse.class, new Annotation[0]);
            return converter.convert(errorBody);
        } catch (Exception e) {
            log.warn("[DSDP] Could not parse error body: {}", e.getMessage());
            return null;
        }
    }

    private void updateMessageStatus(boolean success, List<String> msgCodes, int httpCode, String safResponse) {
        msgMessageQueueArcRepository.updateInitialReceiveNote(
                success ? "SENT" : "ERROR",
                httpCode,
                msgCodes,
                safResponse
        );
    }
}
