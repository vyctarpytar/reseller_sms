package com.spa.smart_gate_springboot.messaging.send_message.safaricom_sdp;


import com.spa.smart_gate_springboot.account_setup.shortsetup.MsgShortcodeSetup;
import com.spa.smart_gate_springboot.account_setup.shortsetup.MsgShortcodeSetupService;
import com.spa.smart_gate_springboot.messaging.send_message.MsgMessageQueueArc;
import com.spa.smart_gate_springboot.messaging.send_message.MsgMessageQueueArcRepository;
import com.spa.smart_gate_springboot.messaging.send_message.airtel.AiretelService;
import com.spa.smart_gate_springboot.messaging.send_message.safaricom_rest.SafaricomRestBulkService;
import com.spa.smart_gate_springboot.messaging.send_message.smpp.SmppRouteService;
import com.spa.smart_gate_springboot.messaging.send_message.safaricom_sdp.safaricom.SafAuthService;
import com.spa.smart_gate_springboot.messaging.send_message.safaricom_sdp.safaricom.SafaricomInterface;
import com.spa.smart_gate_springboot.messaging.send_message.safaricom_sdp.safaricom.SafaricomProperties;
import com.spa.smart_gate_springboot.messaging.send_message.safaricom_sdp.safaricom.dto.BulkResponse;
import com.spa.smart_gate_springboot.messaging.send_message.safaricom_sdp.safaricom.models.SafBulkDataSet;
import com.spa.smart_gate_springboot.messaging.send_message.safaricom_sdp.safaricom.models.SendBulkSafReq;
import com.spa.smart_gate_springboot.utils.AppUtils;
import jakarta.validation.constraints.NotNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import okhttp3.ResponseBody;
import org.apache.http.util.TextUtils;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import retrofit2.Call;
import retrofit2.Converter;
import retrofit2.Response;
import retrofit2.Retrofit;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.springframework.http.MediaType.APPLICATION_JSON_VALUE;

@Service
@Slf4j
@RequiredArgsConstructor
public class SafBulkService {

    private final SafaricomInterface safaricomInterface;
    private final SafAuthService safAuthService;
    private final SafaricomProperties safaricomProperties;
    private final MsgMessageQueueArcRepository msgMessageQueueArcRepository;

    private final Retrofit safComRetrofit;
    private final MsgShortcodeSetupService msgShortcodeSetupService;
    private final AiretelService airetelService;
    private final SafaricomRestBulkService safaricomRestBulkService;
    private final SmppRouteService smppRouteService;

    @Value("${sms.airtel.allowForAll}")
    private String allowForAll;

    /** Switch between legacy SDP (v1) and Daraja REST (v2). Set in application.properties: safaricom.api.version */
    @Value("${safaricom.api.version:v1}")
    private String safApiVersion;

    public void sendArcSms(MsgMessageQueueArc msg) throws Exception {

        // Units were already reserved (debited) up-front by the gate (MQReceiverSynq.receiver via
        // AccountService.tryDebitAccountMsgBal) before this method is called, so the send paths here
        // must NOT debit again. Pass bill=false to Airtel; the SDP/REST branches simply send.

        // Tanzanian recipient: neither Safaricom nor Airtel Kenya can deliver it — hand it to the SMPP
        // gateway's upstream route. Checked first, so sms.airtel.allowForAll can't capture it either.
        if (SmppRouteService.isTanzanian(msg.getMsgSubMobileNo())) {
            smppRouteService.sendArc(msg);
            return;
        }

        if (Boolean.parseBoolean(allowForAll) || isApiSendToAirtelNumber(msg)) {
            airetelService.sendMessageViaAirTel(msg, false);
            return;
        }

        if ("v2".equalsIgnoreCase(safApiVersion)) {
            log.debug("[SAF] Using Daraja REST API (v2) for msgCode={}", msg.getMsgCode()); // hot path: once per SMS
            safaricomRestBulkService.sendSms(msg);
            return;
        }

        log.info("[SAF] Using legacy SDP (v1) for msgCode={}", msg.getMsgCode());
        SendBulkSafReq sendBulkSafReq = new SendBulkSafReq();

        List<SafBulkDataSet> safBulkDataSetList = new ArrayList<>();
        SafBulkDataSet safBulkDataSet = getSafBulkDataSet(msg.getMsgMessage(), msg.getMsgSubMobileNo(), msg.getMsgCode(), msg.getMsgSenderIdName().trim(), msg.getMsgAccId());
        safBulkDataSetList.add(safBulkDataSet);
        sendBulkSafReq.setDataSet(safBulkDataSetList);

        sendBulkToSaf(sendBulkSafReq);
    }


    /**
     * True when {@link #sendArcSms} would send this arc to Safaricom, so it may share one carrier
     * request with others ({@link #sendSafaricomBatch}). Tanzanian numbers (SMPP) and the Airtel-for-all
     * switch go one by one through {@link #sendArcSms}. Keep in step with its branch order.
     */
    /**
     * Most recipients per Safaricom request. 1 (one SMS per request) until Safaricom confirms in writing
     * that a multi-item dataSet is accepted, its maximum size, and how a partial failure is reported —
     * see PERFORMANCE_TUNING.md. Raise it then; nothing else changes.
     */
    @Value("${safaricom.max-dataset-size:1}")
    private int maxDataSetSize;

    /** {@link #maxDataSetSize}, at least 1: the most arcs one {@link #sendSafaricomBatch} call should carry. */
    public int maxDataSetSize() {
        return Math.max(1, maxDataSetSize);
    }

    public boolean isSafaricomBatchable(MsgMessageQueueArc msg) {
        return !SmppRouteService.isTanzanian(msg.getMsgSubMobileNo()) && !Boolean.parseBoolean(allowForAll)
                && !isApiSendToAirtelNumber(msg);
    }

    /** Marker ApiKeyService stamps on every API-key send (msgCreatedByEmail). */
    public static final String API_SENDER_MARKER = "API_USER";

    /**
     * Only API-key sends consult msg.airtel_numbers (see CLAUDE.md): most channels still send to
     * Safaricom regardless, and Safaricom's own DeliveryImpossible DLR drives the Airtel fallback. The
     * lookup is one indexed EXISTS and is skipped entirely for non-API sends.
     */
    private boolean isApiSendToAirtelNumber(MsgMessageQueueArc msg) {
        return API_SENDER_MARKER.equals(msg.getMsgCreatedByEmail())
                && airetelService.checkIsAirtel(msg.getMsgSubMobileNo());
    }

    /**
     * Send already-billed arcs to Safaricom in ONE request (each arc is one {@code dataSet} entry), over
     * whichever API {@code safaricom.api.version} selects. Only for arcs {@link #isSafaricomBatchable}.
     */
    public void sendSafaricomBatch(List<MsgMessageQueueArc> msgs) throws Exception {
        if (msgs.isEmpty()) return;
        int max = Math.max(1, maxDataSetSize);
        if (msgs.size() > max) {
            // Split to what the carrier is confirmed to accept. A chunk that throws marks only itself
            // ERROR, so one bad request can't fail the chunks after it.
            for (int i = 0; i < msgs.size(); i += max) {
                List<MsgMessageQueueArc> chunk = msgs.subList(i, Math.min(i + max, msgs.size()));
                try {
                    sendSafaricomBatch(chunk);
                } catch (Exception e) {
                    log.error("[SAF] chunk of {} threw (first msgCode={})", chunk.size(), chunk.get(0).getMsgCode(), e);
                    msgMessageQueueArcRepository.updateInitialReceiveNote("ERROR", 0,
                            chunk.stream().map(MsgMessageQueueArc::getMsgCode).toList(),
                            "SEND_EXCEPTION: " + e.getClass().getSimpleName() + ": " + e.getMessage());
                }
            }
            return;
        }
        if ("v2".equalsIgnoreCase(safApiVersion)) {
            safaricomRestBulkService.sendBatch(msgs);
            return;
        }
        SendBulkSafReq req = new SendBulkSafReq();
        List<SafBulkDataSet> dataSets = new ArrayList<>(msgs.size());
        for (MsgMessageQueueArc msg : msgs) {
            dataSets.add(getSafBulkDataSet(msg.getMsgMessage(), msg.getMsgSubMobileNo(), msg.getMsgCode(),
                    msg.getMsgSenderIdName().trim(), msg.getMsgAccId()));
        }
        req.setDataSet(dataSets);
        log.info("[SAF] Using legacy SDP (v1) for a batch of {} (first msgCode={})", msgs.size(), msgs.get(0).getMsgCode());
        sendBulkToSaf(req);
    }

    public void sendBulkToSaf(SendBulkSafReq sendBulkSafReq) throws Exception {

        sendBulkSafReq.setTimeStamp(String.valueOf(System.currentTimeMillis()));

        String accessToken = safAuthService.getAccessToken();
        if (TextUtils.isEmpty(accessToken)) {
            // get new Token
            safAuthService.getTokenFromSafaricom();

            // requeue message to RMQ
            throw new RuntimeException("XXXX --- > Failed to get access token");
        }


        Call<BulkResponse> call = safaricomInterface.sendBulkSms(APPLICATION_JSON_VALUE, "XMLHttpRequest", "Bearer " + accessToken, sendBulkSafReq);

        Response<BulkResponse> res = call.execute();


        if (res.isSuccessful()) {

            assert res.body() != null;

            if (res.body().getStatusCode().equalsIgnoreCase(AppUtils.BULK_SMS_SEND_SUCCESS_STATUS_CODE)) {

                updateMessageStatus(true, sendBulkSafReq.getDataSet(), res.code(), res.body().getStatusCode());
            } else {
                log.info("[SEND BULK RESPONSE MEANS WAS SENT FAILED WITH STATUS CODE {} ]", res.body().getStatusCode());

                evictTokenIfSystemError(res.body().getStatusCode());
                updateMessageStatus(false, sendBulkSafReq.getDataSet(), res.code(), res.body().getStatusCode());
            }


        } else {

            BulkResponse ob = parseError(res.errorBody());
            log.error("[SAF SEND BULK ERROR RES {} ]", ob);
            if (ob != null) evictTokenIfSystemError(ob.getStatusCode());
            updateMessageStatus(false, sendBulkSafReq.getDataSet(), res.code(), ob.getMessage());
        }

//        return body;
    }

    /**
     * Drop the cached SDP token when the carrier answers {@code SC0029 / "SYSTEM ERROR"} or
     * {@code SC0012 / "QUOTA_EXPIRED"} — both mean the token we are replaying is dead or spent on
     * Safaricom's side. The message is left ERROR, so the retry cron re-sends it (~5s) against a
     * freshly minted token.
     */
    private void evictTokenIfSystemError(String statusCode) {
        if (AppUtils.requiresTokenEviction(statusCode)) {
            log.warn("[SAF] statusCode={} — evicting cached token so the retry logs in fresh", statusCode);
            safAuthService.evictToken();
        }
    }

    private void updateMessageStatus(boolean success, List<SafBulkDataSet> dataSet, int code, String safResponse) {
        List<String> msgCodesList = dataSet.stream().map(SafBulkDataSet::getUniqueId).toList();
        msgMessageQueueArcRepository.updateInitialReceiveNote(success ? "SENT" : "ERROR", code, msgCodesList, safResponse);
    }


    private BulkResponse parseError(ResponseBody errorBody) {
        Converter<ResponseBody, BulkResponse> converter = safComRetrofit.responseBodyConverter(BulkResponse.class, new java.lang.annotation.Annotation[0]);

        BulkResponse errorResponse = null;
        try {
            if (errorBody != null) {
                errorResponse = converter.convert(errorBody);
            }
        } catch (IOException e) {
            log.error(e.getMessage());
        }
        return errorResponse;
    }

    public SafBulkDataSet getSafBulkDataSet(String message, String msisdn, String messageId, String senderId, @NotNull(message = "field cannot be null") UUID msgAccId) {

        String packageId = safaricomProperties.getSafPromotionalPackageId();
        MsgShortcodeSetup shortcodeSetup = msgShortcodeSetupService.findByShCodeAndShAccId(senderId,msgAccId);

        if (TextUtils.isEmpty(shortcodeSetup.getShSenderType())) throw new RuntimeException("Sender Id Type not mapped!!");
        if(shortcodeSetup.getShSenderType().equalsIgnoreCase("TRANSACTION")) packageId = safaricomProperties.getSafTransactionalPackageId();

        SafBulkDataSet safBulkDataSet = new SafBulkDataSet();
        safBulkDataSet.setMessage(message);
        safBulkDataSet.setMsisdn(msisdn);
        safBulkDataSet.setChannel(AppUtils.CHANNEL_SMS);
        safBulkDataSet.setOa(senderId);
        safBulkDataSet.setPackageId(packageId);
        safBulkDataSet.setUniqueId(messageId);
        safBulkDataSet.setUserName(safaricomProperties.getSafUserName());
        safBulkDataSet.setActionResponseURL(safaricomProperties.getSafResponseUrl());
        return safBulkDataSet;
    }

}
