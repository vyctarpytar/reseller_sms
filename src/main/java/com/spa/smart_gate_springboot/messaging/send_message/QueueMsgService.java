package com.spa.smart_gate_springboot.messaging.send_message;

import com.spa.smart_gate_springboot.MQRes.MQConfig;
import org.springframework.beans.factory.annotation.Value;
import com.spa.smart_gate_springboot.MQRes.RMQPublisher;
import com.spa.smart_gate_springboot.account_setup.account.Account;
import com.spa.smart_gate_springboot.account_setup.account.AccountService;
import com.spa.smart_gate_springboot.account_setup.member.ChMember;
import com.spa.smart_gate_springboot.account_setup.member.MemberService;
import com.spa.smart_gate_springboot.dto.Layers;
import com.spa.smart_gate_springboot.messaging.delivery.MsgDeliveryRepository;
import com.spa.smart_gate_springboot.messaging.send_message.dtos.FilterDto;
import com.spa.smart_gate_springboot.messaging.send_message.dtos.GroupMessageDto;
import com.spa.smart_gate_springboot.messaging.send_message.dtos.SingleMessageDto;
import com.spa.smart_gate_springboot.user.User;
import com.spa.smart_gate_springboot.utils.AppTime;
import com.spa.smart_gate_springboot.utils.GlobalUtils;
import com.spa.smart_gate_springboot.utils.StandardJsonResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.transaction.Transactional;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.http.util.TextUtils;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.xssf.streaming.SXSSFWorkbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.beans.BeanUtils;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.scheduling.annotation.Async;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.math.BigDecimal;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

@Service
@RequiredArgsConstructor
@Transactional
@Slf4j
@EnableScheduling
public class QueueMsgService {
    private static final Pattern PHONE_NUMBER_PATTERN = Pattern.compile("^\\d{10,15}$");
    private final MemberService chMemberService;
    private final RMQPublisher rmqPublisher;
    private final MsgMessageQueueArcRepository arcRepository;
    private final GlobalUtils globalUtils;
    private final AccountService accountService;
    private final MsgDeliveryRepository msgDeliveryRepository;
    private final SmsDispatchService smsDispatchService;

    public static boolean isValidPhoneNumber(String phoneNumber) {
        if (phoneNumber == null || phoneNumber.isBlank()) {
            return false; // Reject null or empty numbers
        }
        return PHONE_NUMBER_PATTERN.matcher(phoneNumber).matches();
    }

    public StandardJsonResponse sendSmsToGroup(UUID grpId, GroupMessageDto groupMessageDto, User user) {
        String grpMessage = groupMessageDto.getGrpMessage();
        List<ChMember> membersList = chMemberService.getChMembersByGroupId(grpId);
//        hello @firstname your balance is @accMsgBal
        //"firstName ", "otherNames ", "mobileNumber ","gender  "dateOfBirth ", "option1 ", "option2 ", "option3 ", "option4 "

        log.info("sending message to members : {}", membersList.size());

        for (ChMember m : membersList) {
            String chTelephone = validateMobileNo(m.getChTelephone());

            String message = grpMessage;
            if (message.contains("@")) {
                message = message.replace("@firstName", m.getChFirstName() != null ? m.getChFirstName() : "");
                message = message.replace("@otherNames", m.getChOtherName() != null ? m.getChOtherName().split(" ")[0] : "");
                message = message.replace("@gender", m.getChGenderCode() != null ? m.getChGenderCode() : "");
                message = message.replace("@mobileNumber", m.getChTelephone() != null ? m.getChTelephone() : "");
                message = message.replace("@dateOfBirth", m.getChDob() != null ? String.valueOf(m.getChDob()) : "");
                message = message.replace("@option1", m.getChOption1() != null ? m.getChOption1() : "");
                message = message.replace("@option2", m.getChOption2() != null ? m.getChOption2() : "");
                message = message.replace("@option3", m.getChOption3() != null ? m.getChOption3() : "");
                message = message.replace("@option4", m.getChOption4() != null ? m.getChOption4() : "");
            }

            MsgQueue msgQueue = MsgQueue.builder().msgAccId(user.getUsrAccId()).msgStatus("PENDING_PROCESSING").msgSenderId(groupMessageDto.getSenderId()).msgMessage(message).msgCreatedDate(AppTime.nowDate()).msgCreatedTime(String.valueOf(AppTime.now())).msgSubMobileNo(chTelephone).msgCreatedBy(user.getUsrId()).msgGroupId(grpId).build();

            publishNewMessage(msgQueue);
        }

        StandardJsonResponse resp = new StandardJsonResponse();
        resp.setMessage("result", membersList, resp);
        resp.setMessage("message", "Messages Sent Successfully", resp);
        return resp;
    }

    private String validateMobileNo(String chTelephone) {
        return chTelephone.replace("+", "").replace("-", "");
    }

    public StandardJsonResponse sendSingleSms(SingleMessageDto singleMessageDto, User user) {
        MsgQueue msgQueue = MsgQueue.builder().msgAccId(user.getUsrAccId()).msgStatus("PENDING_PROCESSING").msgSenderId(singleMessageDto.getSenderId()).msgMessage(singleMessageDto.getMessage()).msgCreatedDate(AppTime.nowDate()).msgCreatedTime(String.valueOf(AppTime.now())).msgSubMobileNo(singleMessageDto.getMobile()).msgCreatedBy(user.getUsrId()).build();


        Account acc = accountService.findByAccId(msgQueue.getMsgAccId());
        if (acc.getAccMsgBal().compareTo(BigDecimal.TEN) < 1) {
            msgQueue.setMsgStatus("PENDING_CREDIT");
            msgQueue.setMsgClientDeliveryStatus("PENDING");

            MsgMessageQueueArc arcQueue = new MsgMessageQueueArc();
            BeanUtils.copyProperties(msgQueue, arcQueue);
            arcQueue.setMsgExternalId(msgQueue.getMsgExternalId());
            if (arcQueue.getMsgId() != null) {
                log.warn(" msg id should be null here ---{}", arcQueue.getMsgId());
                arcQueue.setMsgId(null);
            }
            arcQueue.setMsgClientDeliveryStatus("PENDING");
            arcRepository.save(arcQueue);
        } else {
            if (user.getUsrResellerId().equals(UUID.fromString("c3a1822b-72f3-4176-9b64-093fbf0a8c0d"))) {
                log.error(" synq sending sms --> ");
                publishNewMessageSynq(msgQueue);
            } else {
                publishNewMessage(msgQueue);
            }
        }
        StandardJsonResponse resp = new StandardJsonResponse();
        resp.setData("result", msgQueue, resp);
        resp.setMessage("message", "Messages Sent Successfully", resp);
        return resp;
    }

    public StandardJsonResponse sendSingleSmsMultipleNumbers(SingleMessageDto singleMessageDto, User user) {

        String[] phoneNumbers = singleMessageDto.getMobile().split(",");
        for (String phoneNumber : phoneNumbers) {
            MsgQueue msgQueue = MsgQueue.builder().msgAccId(user.getUsrAccId()).msgStatus("PENDING_PROCESSING").msgSenderId(singleMessageDto.getSenderId()).msgMessage(singleMessageDto.getMessage()).msgCreatedDate(AppTime.nowDate()).msgCreatedTime(String.valueOf(AppTime.now())).msgSubMobileNo(phoneNumber).msgCreatedBy(user.getUsrId()).build();

            Account acc = accountService.findByAccId(msgQueue.getMsgAccId());
            if (acc.getAccMsgBal().compareTo(BigDecimal.TEN) < 1) {
                msgQueue.setMsgStatus("PENDING_CREDIT");
                msgQueue.setMsgClientDeliveryStatus("PENDING");

                MsgMessageQueueArc arcQueue = new MsgMessageQueueArc();
                BeanUtils.copyProperties(msgQueue, arcQueue);
                arcQueue.setMsgExternalId(msgQueue.getMsgExternalId());
                if (arcQueue.getMsgId() != null) {
                    log.warn(" msg id should be null here ---{}", arcQueue.getMsgId());
                    arcQueue.setMsgId(null);
                }
                arcQueue.setMsgClientDeliveryStatus("PENDING");
                arcRepository.save(arcQueue);
            } else {
                if (user.getUsrResellerId().equals(UUID.fromString("c3a1822b-72f3-4176-9b64-093fbf0a8c0d"))) {
                    log.error(" synq sending sms --> ");
                    publishNewMessageSynq(msgQueue);
                } else {
                    publishNewMessage(msgQueue);
                }
            }
        }


        StandardJsonResponse resp = new StandardJsonResponse();
        resp.setMessage("message", "Messages Sent Successfully", resp);
        return resp;
    }

    public void publishNewMessageSynq(MsgQueue msgQueue) {
        try {
            rmqPublisher.publishToOutQueue(msgQueue, MQConfig.SYNQ_QUEUE);
        } catch (Exception e) {
            e.printStackTrace();

        }
    }

    public void publishNewMessage(MsgQueue msgQueue) {
        try {
            rmqPublisher.publishToOutQueue(msgQueue, MQConfig.QUEUE);
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    public StandardJsonResponse uploadSmsCsvFile(MultipartFile file, User user) {
        StandardJsonResponse response = new StandardJsonResponse();
        try (InputStream inputStream = file.getInputStream(); Workbook workbook = new XSSFWorkbook(inputStream)) {
            Sheet sheet = workbook.getSheetAt(0);
            for (Row row : sheet) {
                String input = globalUtils.getCellValueAsString(row.getCell(0));
                if (row.getRowNum() == 0) { // Skip header row is is not number

                    boolean isNumber = input.matches("\\d+");
                    if (!isNumber) {
                        log.error("Ignore First Line is Header 1 : {}", input);
                        continue;
                    }
                }

                if (input != null && !TextUtils.isEmpty(input)) {
                    boolean isvalid = isValidPhoneNumber(input);
                    log.error("Mobile : {} Is Valid  : {}", input, isvalid);
                    if (!isvalid) {
                        response.setMessage("message", "Invalid Phone Number: " + input, response);
                        response.setSuccess(false);
                        return response;
                    }
                }


            }

            for (Row row : sheet) {
                String input = globalUtils.getCellValueAsString(row.getCell(0));
                if (row.getRowNum() == 0) { // Skip header row is is not number

                    boolean isNumber = input.matches("\\d+");
                    if (!isNumber) {
                        log.error("Ignore First Line is Header : {}", input);
                        continue;
                    }
                }


                SingleMessageDto sendSingleSmsDto = SingleMessageDto.builder().mobile(input).message(globalUtils.getCellValue(row.getCell(1))).build();
                sendSingleSms(sendSingleSmsDto, user);
            }
            response.setMessage("message", "Sent Successfully", response);
            return response;
        } catch (Exception e) {
            log.error(e.getMessage());
            response.setMessage("message", e.getMessage(), response);
            response.setSuccess(false);
            response.setStatus(500);
            return response;
        }

    }

    // Comma-joins the bucket status list for the native `msg_status = ANY(string_to_array(...))` clause,
    // or null when no bucket filter is set (so the query falls through to "match all statuses").
    private String msgStatusCsv(FilterDto filterDto) {
        List<String> statuses = filterDto.getMsgStatusList();
        if (statuses == null || statuses.isEmpty()) return null;
        return String.join(",", statuses);
    }

    public StandardJsonResponse findByMessagesArcFilters(FilterDto filterDto) {
        if (filterDto.getLimit() == 0) filterDto.setLimit(10);
        filterDto.setSortColumn("msg_created_date");
        Pageable pageable = PageRequest.of(filterDto.getStart(), filterDto.getLimit(), Sort.by(filterDto.getSortColumn()).descending());

        if (!TextUtils.isEmpty(filterDto.getMsgSubmobileNo())) {
            filterDto.setMsgSubmobileNo("%" + filterDto.getMsgSubmobileNo() + "%");
        }
        if (!TextUtils.isEmpty(filterDto.getMsgMessage())) {
            filterDto.setMsgMessage("%" + filterDto.getMsgMessage() + "%");
        }

        log.info("msg date from: {} to: {} ", filterDto.getMsgCreatedFrom(), filterDto.getMsgCreatedTo());

        Page<MsgMessageQueueArc> list = arcRepository.findByMessagesArcFilters(filterDto.getMsgAccId(), filterDto.getMsgResellerId(), filterDto.getMsgGrpId(), filterDto.getMsgCreatedDate(), filterDto.getMsgStatus(), msgStatusCsv(filterDto), filterDto.getMsgSubmobileNo(), filterDto.getMsgMessage(), filterDto.getMsgSenderId(), filterDto.getMsgCreatedFrom(), filterDto.getMsgCreatedTo(), pageable);

        StandardJsonResponse resp = new StandardJsonResponse();
        resp.setData("result", list.getContent(), resp);
        resp.setTotal((int) list.getTotalElements());
        return resp;
    }

    public StandardJsonResponse getDistinctMsgStatuses(User user) {
        StandardJsonResponse response = new StandardJsonResponse();
        List<String> msgQueues = new ArrayList<>();
        if (user.getLayer().equals(Layers.ACCOUNT)) {
            msgQueues = arcRepository.findDistinctMsgStatus(user.getUsrAccId(), null);
        } else if (user.getLayer().equals(Layers.RESELLER)) {
            msgQueues = arcRepository.findDistinctMsgStatus(null, user.getUsrResellerId());
        } else if (user.getLayer().equals(Layers.TOP)) {
            msgQueues = arcRepository.findDistinctMsgStatus(null, null);
        }
        response.setData("result", msgQueues, response);
        response.setTotal(msgQueues.size());
        return response;
    }


    /**
     * Accounts with a top-up resend running right now. The method is {@code @Async} and the credit cron
     * calls it every minute; a backlog of thousands takes far longer than that to send, so without this
     * guard overlapping runs read the same PENDING_CREDIT rows and could debit and send one twice.
     */
    private final Set<UUID> creditResendInFlight = ConcurrentHashMap.newKeySet();

    /**
     * {@code NOT_SUPPORTED} overrides the class-level {@code @Transactional} on purpose. Inherited, it
     * wrapped the WHOLE loop — thousands of debits plus a carrier HTTP call each — in one transaction, so
     * the first debit's row lock on {@code jsc_accounts} was held until the loop ended. Every consumer
     * sending for that account then blocked in {@code SmsDispatchService.reserveAndDebit} holding a pooled
     * connection (Hikari "Apparent connection leak detected"), starving the pool. Each
     * {@code debitAndResend} now commits its own short debit+stamp transaction instead.
     */
    @Async
    @Transactional(Transactional.TxType.NOT_SUPPORTED)
    public void resendPendingSMSAccountCredit(UUID accId) {
        if (!creditResendInFlight.add(accId)) {
            log.info("Pending-credit resend already running for account {} — skipping this trigger", accId);
            return;
        }
        try {
            resendPendingCredit(accId);
        } finally {
            creditResendInFlight.remove(accId);
        }
    }

    /** Arcs per carrier request on the top-up resend (one RabbitMQ message = one Safaricom request). */
    @Value("${sms.credit-resend.batch-size:100}")
    private int creditResendBatchSize;

    /**
     * In-place top-up resend, batched: read the oldest PENDING_CREDIT arcs a batch at a time, debit each
     * (short per-arc transaction; the arc becomes PENDING_PROCESSING with a fresh msgCode), then publish
     * the funded ids as ONE message to {@link MQConfig#CREDIT_RESEND_BATCH}. {@link CreditResendBatchListener}
     * consumers send each batch in a single carrier request, several batches at once. This loop does only
     * DB work and a publish, so it no longer waits on the carrier per SMS.
     *
     * <p>Always reads from the head — a debited arc leaves PENDING_CREDIT, so the next read returns the
     * next rows. Stops when the account runs out ({@code NO_CREDIT}: the rest stays pending for the next
     * top-up or cron tick) or when a whole batch funds nothing, so it can never spin on the same rows.
     */
    private void resendPendingCredit(UUID accId) {
        final int batchSize = Math.max(1, creditResendBatchSize);
        LocalDate createdAfter = AppTime.today().minusDays(3);
        int queued = 0;
        int batches = 0;
        while (true) {
            List<MsgMessageQueueArc> pending = arcRepository.findOldestPendingCredit(
                    accId, "PENDING_CREDIT", createdAfter, batchSize);
            if (pending.isEmpty()) {
                break;
            }
            List<MsgMessageQueueArc> funded = new ArrayList<>(pending.size());
            boolean outOfCredit = false;
            for (MsgMessageQueueArc arc : pending) {
                SmsDispatchService.CreditResend outcome = smsDispatchService.debitForResend(arc);
                if (outcome == SmsDispatchService.CreditResend.SENT) {
                    funded.add(arc);
                } else if (outcome == SmsDispatchService.CreditResend.NO_CREDIT) {
                    outOfCredit = true;
                    break;
                }
            }
            if (!funded.isEmpty()) {
                publishCreditResendBatch(accId, funded);
                queued += funded.size();
                batches++;
            }
            if (outOfCredit || funded.isEmpty() || pending.size() < batchSize) {
                if (outOfCredit) {
                    log.info("Pending-credit resend for account {}: credit exhausted after {} message(s)", accId, queued);
                }
                break;
            }
        }
        if (queued > 0) {
            log.info("Pending-credit resend for account {}: {} message(s) debited and queued in {} batch(es)",
                    accId, queued, batches);
        }
    }

    /**
     * The units for these arcs are already spent, so if the publish fails they are marked ERROR: the retry
     * cron re-sends ERROR arcs without debiting again. Left PENDING_PROCESSING they would never go out.
     */
    private void publishCreditResendBatch(UUID accId, List<MsgMessageQueueArc> funded) {
        List<UUID> ids = funded.stream().map(MsgMessageQueueArc::getMsgId).toList();
        try {
            rmqPublisher.publishToOutQueue(new CreditResendBatch(accId, ids), MQConfig.CREDIT_RESEND_BATCH);
        } catch (Exception e) {
            log.error("Pending-credit resend for account {}: publishing a batch of {} failed — marking ERROR for the retry cron",
                    accId, ids.size(), e);
            arcRepository.updateInitialReceiveNote("ERROR", 0,
                    funded.stream().map(MsgMessageQueueArc::getMsgCode).toList(),
                    "BATCH_PUBLISH_FAILED: " + e.getClass().getSimpleName());
        }
    }

    public byte[] downloadMsgExcell(FilterDto filterDto, User user) {
        // Use SXSSFWorkbook for better memory management with large datasets
        try (SXSSFWorkbook workbook = new SXSSFWorkbook(100)) { // keep 100 rows in memory, exceeding rows will be flushed to disk
            Sheet sheet = workbook.createSheet("Sms_list_Excell");

            // Set default values
            if (filterDto.getMsgCreatedDate() == null && filterDto.getMsgCreatedFrom() == null) {
                filterDto.setMsgCreatedDate(AppTime.nowDate());
            }
            if (filterDto.getLimit() == 0) filterDto.setLimit(5_000_000); // Use underscore for better readability
            filterDto.setSortColumn("msg_created_date");

            // Optimize query by setting appropriate pagination
            int pageSize = 10_000; // Process in batches of 10,000
            int totalProcessed = 0;
            boolean hasMore = true;
            int currentRow = 1; // Start from row 1 (0 is header)

            // Create header row
            String[] headers = {"Date", "Mobile", "Msg Status", "Client", "Sender Id", "Cost", "Message"};
            int[] columnWidths = {30, 20, 20, 20, 20, 10, 200};
            createHeaderRow(sheet, headers, columnWidths, workbook);

            // Reusable cell styles
            CellStyle dateCellStyle = workbook.createCellStyle();
            dateCellStyle.setDataFormat(workbook.createDataFormat().getFormat("yyyy-MM-dd HH:mm:ss"));

            // Process data in batches
            while (hasMore && totalProcessed < filterDto.getLimit()) {
                Pageable pageable = PageRequest.of(
                        totalProcessed / pageSize,
                        Math.min(pageSize, filterDto.getLimit() - totalProcessed),
                        Sort.by(filterDto.getSortColumn()).descending()
                );

                Page<MsgMessageQueueArc> pagedData = arcRepository.findByMessagesArcFilters(
                        filterDto.getMsgAccId(),
                        filterDto.getMsgResellerId(),
                        filterDto.getMsgGrpId(),
                        filterDto.getMsgCreatedDate(),
                        filterDto.getMsgStatus(),
                        msgStatusCsv(filterDto),
                        filterDto.getMsgSubmobileNo(),
                        filterDto.getMsgMessage(),
                        filterDto.getMsgSenderId(),
                        filterDto.getMsgCreatedFrom(),
                        filterDto.getMsgCreatedTo(),
                        pageable
                );

//                List<MsgMessageQueueArc> batch = pagedData.getContent();
                List<MsgMessageQueueArc> batch = new ArrayList<>(pagedData.getContent());
                if (batch.isEmpty()) {
                    break;
                }

                // Process current batch
                for (MsgMessageQueueArc m : batch) {
                    Row row = sheet.createRow(currentRow++);
                    addDataRow(row, m, dateCellStyle);
                }


                totalProcessed += batch.size();
                hasMore = pagedData.hasNext();

                // Clear the batch to free memory
                batch.clear();
            }

            if (totalProcessed == 0) {
                createEmptyDataRow(sheet, headers.length);
            }

            ByteArrayOutputStream outputStream = new ByteArrayOutputStream();
            workbook.write(outputStream);
            return outputStream.toByteArray();
        } catch (Exception e) {
            log.error("Error generating Excel file", e);
            throw new RuntimeException("Failed to generate Excel file", e);
        }
    }

    private void createHeaderRow(Sheet sheet, String[] headers, int[] columnWidths, Workbook workbook) {
        Row headerRow = sheet.createRow(0);
        CellStyle headerStyle = workbook.createCellStyle();
        Font font = workbook.createFont();
        font.setBold(true);
        headerStyle.setFont(font);

        for (int i = 0; i < headers.length; i++) {
            Cell cell = headerRow.createCell(i);
            cell.setCellValue(headers[i]);
            cell.setCellStyle(headerStyle);
            sheet.setColumnWidth(i, columnWidths[i] * 256);
        }
    }

    private void addDataRow(Row row, MsgMessageQueueArc message, CellStyle dateCellStyle) {
        int col = 0;
        Cell dateCell = row.createCell(col++);
        dateCell.setCellValue(message.getMsgCreatedDate());
        dateCell.setCellStyle(dateCellStyle);

        row.createCell(col++).setCellValue(message.getMsgSubMobileNo());
        row.createCell(col++).setCellValue(message.getMsgStatus());
        row.createCell(col++).setCellValue(message.getMsgAccName());
        row.createCell(col++).setCellValue(message.getMsgSenderIdName());
        row.createCell(col++).setCellValue(message.getMsgCostId().doubleValue());
        row.createCell(col).setCellValue(message.getMsgMessage());
    }

    private void createEmptyDataRow(Sheet sheet, int columns) {
        Row row = sheet.createRow(1);
        for (int i = 0; i < columns; i++) {
            row.createCell(i).setCellValue("N/A");
        }
    }

    public String getDomainOrIp(HttpServletRequest request) {
        // First, try to get the domain (server name)
        String domain = request.getServerName();

        // If the domain is an IP address (IPv4 or IPv6), check if it's a valid domain or fallback to client IP
        if (domain.equals("localhost") || isIpAddress(domain)) {
            // If no valid domain is found, fallback to client IP
            return getClientIp(request);
        }

        return domain;
    }

    public String getClientIp(HttpServletRequest request) {
        String ipAddress = request.getHeader("X-Forwarded-For");
        if (ipAddress != null && !ipAddress.isEmpty() && !"unknown".equalsIgnoreCase(ipAddress)) {
            // X-Forwarded-For can contain a comma-separated list of IPs, with the first one being the client's original IP
            ipAddress = ipAddress.split(",")[0].trim();
        } else {
            ipAddress = request.getRemoteAddr();
        }
        return ipAddress;
    }

    // Helper method to check if the server name is an IP address
    public boolean isIpAddress(String domain) {
        try {
            // Check if the domain is a valid IP (IPv4 or IPv6)
            InetAddress.getByName(domain);
            return true;
        } catch (UnknownHostException e) {
            return false; // Not an IP, so it's a domain name
        }
    }


//    @Scheduled(fixedRate = 10000)
//    public void updateSenderId() {
//        PageRequest pagesble = PageRequest.of(0, 2000);
//        Page<MsgMessageQueueArc> pagedData = arcRepository.findByMsgSenderIdNameIsNull(pagesble);
//        List<MsgMessageQueueArc> list = pagedData.getContent();
//        log.info(pagedData.getTotalElements()+"------------updating ---");
//        for (int i = 0; i < list.size() ; i++) {
//            MsgMessageQueueArc m = list.get(i);
//            try {
//                if(TextUtils.isEmpty(m.getMsgAccName())) {
//                    Account acc = accountService.findByAccId(m.getMsgAccId());
//                    m.setMsgAccName(acc.getAccName());
//                    MsgShortcodeSetup set = msgShortcodeSetupService.findByShAccId(m.getMsgAccId());
//                    m.setMsgSenderIdName(set.getShCode());
//                    arcRepository.saveAndFlush(m);
//                }
//            } catch (Exception e) {
//            }
//        }
//    }
}

