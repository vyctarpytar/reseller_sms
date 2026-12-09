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
import java.time.LocalDateTime;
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

    @Transactional(Transactional.TxType.NOT_SUPPORTED) // no transaction (or held connection) across the publishing
    public StandardJsonResponse sendSmsToGroup(UUID grpId, GroupMessageDto groupMessageDto, User user) {
        String grpMessage = groupMessageDto.getGrpMessage();
        List<ChMember> membersList = chMemberService.getChMembersByGroupId(grpId);
//        hello @firstname your balance is @accMsgBal
        //"firstName ", "otherNames ", "mobileNumber ","gender  "dateOfBirth ", "option1 ", "option2 ", "option3 ", "option4 "

        log.info("sending message to members : {}", membersList.size());

        List<MsgQueue> outgoing = new java.util.ArrayList<>(membersList.size());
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
            outgoing.add(msgQueue);
        }
        // Confirmed batches on one channel, not one round trip per member; the consumer does the billing.
        publishInChunks(outgoing, MQConfig.QUEUE);

        StandardJsonResponse resp = new StandardJsonResponse();
        // The count, not the whole member list: echoing a 50k-member group back serialised megabytes of
        // JSON on the request thread, and the frontend only reads the message.
        resp.setMessage("result", membersList.size(), resp);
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

    @Transactional(Transactional.TxType.NOT_SUPPORTED) // no transaction (or held connection) across the publishing
    public StandardJsonResponse sendSingleSmsMultipleNumbers(SingleMessageDto singleMessageDto, User user) {
        List<MsgQueue> outgoing = new java.util.ArrayList<>();
        for (String phoneNumber : singleMessageDto.getMobile().split(",")) {
            outgoing.add(MsgQueue.builder().msgAccId(user.getUsrAccId()).msgStatus("PENDING_PROCESSING").msgSenderId(singleMessageDto.getSenderId()).msgMessage(singleMessageDto.getMessage()).msgCreatedDate(AppTime.nowDate()).msgCreatedTime(String.valueOf(AppTime.now())).msgSubMobileNo(phoneNumber).msgCreatedBy(user.getUsrId()).build());
        }
        dispatchWebSends(outgoing, user);

        StandardJsonResponse resp = new StandardJsonResponse();
        resp.setMessage("message", "Messages Sent Successfully", resp);
        return resp;
    }

    /**
     * Throws if RabbitMQ does not confirm the message. Never swallow it: there is no DB row for the message
     * until the consumer runs, so a swallowed failure was a send the user was told succeeded and that
     * nothing could ever retry.
     */
    public void publishNewMessageSynq(MsgQueue msgQueue) {
        rmqPublisher.publishToOutQueue(msgQueue, MQConfig.SYNQ_QUEUE);
    }

    public void publishNewMessage(MsgQueue msgQueue) {
        rmqPublisher.publishToOutQueue(msgQueue, MQConfig.QUEUE);
    }

    /** Messages per confirmed publish batch for web fan-outs. */
    private static final int PUBLISH_CHUNK = 1000;

    private void publishInChunks(List<MsgQueue> msgs, String queue) {
        for (int i = 0; i < msgs.size(); i += PUBLISH_CHUNK) {
            rmqPublisher.publishAllToOutQueue(msgs.subList(i, Math.min(i + PUBLISH_CHUNK, msgs.size())), queue);
        }
    }

    /**
     * The web multi-number and CSV sends: read the account ONCE for the whole request (it used to be
     * re-read per number), then either park everything PENDING_CREDIT — same rule as a single send, the
     * balance is at or below 10 — or publish in confirmed batches. The consumer's guarded debit stays the
     * authority on billing; this pre-check only decides parking vs queuing, as before.
     */
    private void dispatchWebSends(List<MsgQueue> msgs, User user) {
        if (msgs.isEmpty()) return;
        Account acc = accountService.findByAccId(user.getUsrAccId());
        if (acc.getAccMsgBal().compareTo(BigDecimal.TEN) < 1) {
            List<MsgMessageQueueArc> parked = new java.util.ArrayList<>(msgs.size());
            for (MsgQueue msgQueue : msgs) {
                msgQueue.setMsgStatus("PENDING_CREDIT");
                msgQueue.setMsgClientDeliveryStatus("PENDING");
                MsgMessageQueueArc arcQueue = new MsgMessageQueueArc();
                BeanUtils.copyProperties(msgQueue, arcQueue);
                arcQueue.setMsgId(null);
                arcQueue.setMsgSentRetried(Boolean.FALSE);
                arcQueue.setMsgClientDeliveryStatus("PENDING");
                arcQueue.setMsgSenderIdName(msgQueue.getMsgSenderId());
                arcQueue.setMsgResellerId(acc.getAccResellerId());
                parked.add(arcQueue);
            }
            arcRepository.saveAll(parked);
            return;
        }
        String queue = UUID.fromString("c3a1822b-72f3-4176-9b64-093fbf0a8c0d").equals(user.getUsrResellerId())
                ? MQConfig.SYNQ_QUEUE : MQConfig.QUEUE;
        publishInChunks(msgs, queue);
    }

    /** Many messages on one channel with a single broker confirm. Throws if not confirmed. */
    public void publishNewMessages(java.util.List<MsgQueue> msgQueues) {
        rmqPublisher.publishAllToOutQueue(msgQueues, MQConfig.QUEUE);
    }

    @Transactional(Transactional.TxType.NOT_SUPPORTED) // no transaction (or held connection) across the publishing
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

            List<MsgQueue> outgoing = new java.util.ArrayList<>();
            for (Row row : sheet) {
                String input = globalUtils.getCellValueAsString(row.getCell(0));
                if (row.getRowNum() == 0) { // Skip header row is is not number

                    boolean isNumber = input.matches("\\d+");
                    if (!isNumber) {
                        continue;
                    }
                }
                outgoing.add(MsgQueue.builder().msgAccId(user.getUsrAccId()).msgStatus("PENDING_PROCESSING").msgMessage(globalUtils.getCellValue(row.getCell(1))).msgCreatedDate(AppTime.nowDate()).msgCreatedTime(String.valueOf(AppTime.now())).msgSubMobileNo(input).msgCreatedBy(user.getUsrId()).build());
            }
            // One account read and confirmed batched publishes, instead of sendSingleSms per row (an
            // account read + a broker round trip for every line of the file).
            dispatchWebSends(outgoing, user);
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

    /**
     * The [from, toExclusive) window for the list/excel query, as plain bounds. They used to be optional
     * {@code CASE WHEN :d IS NOT NULL ...} predicates, which Postgres cannot turn into an index range under
     * a cached generic plan: the page's {@code count(*)} scanned the whole 2 GB archive (18 s for TOP with
     * no filter, 2.3 s even for one day). Always-present bounds keep it on the created-date index.
     * <p>
     * With no date and nothing else narrowing the list (account, group, number, text), the window defaults
     * to the last 7 days, like the summary cards above it; any such filter keeps the old all-time default.
     */
    private static LocalDateTime[] messageDateRange(FilterDto f) {
        if (f.getMsgCreatedDate() != null) {
            LocalDateTime d = AppTime.toLocal(f.getMsgCreatedDate()).toLocalDate().atStartOfDay();
            return new LocalDateTime[]{d, d.plusDays(1)};
        }
        if (f.getMsgCreatedFrom() != null && f.getMsgCreatedTo() != null) {
            return new LocalDateTime[]{
                    AppTime.toLocal(f.getMsgCreatedFrom()).toLocalDate().atStartOfDay(),
                    AppTime.toLocal(f.getMsgCreatedTo()).toLocalDate().plusDays(1).atStartOfDay()};
        }
        boolean narrowed = f.getMsgAccId() != null || f.getMsgGrpId() != null
                || !TextUtils.isEmpty(f.getMsgSubmobileNo()) || !TextUtils.isEmpty(f.getMsgMessage());
        LocalDateTime start = narrowed ? LocalDateTime.of(2000, 1, 1, 0, 0)
                : AppTime.today().minusDays(6).atStartOfDay();
        return new LocalDateTime[]{start, LocalDateTime.of(2100, 1, 1, 0, 0)};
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

        LocalDateTime[] range = messageDateRange(filterDto);

        Page<MsgMessageQueueArc> list = arcRepository.findByMessagesArcFilters(filterDto.getMsgAccId(), filterDto.getMsgResellerId(), filterDto.getMsgGrpId(), range[0], range[1], filterDto.getMsgStatus(), msgStatusCsv(filterDto), filterDto.getMsgSubmobileNo(), filterDto.getMsgMessage(), filterDto.getMsgSenderId(), pageable);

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


    /** Most rows one Excel export may carry (sms.export.max-rows). Narrow the date range for more. */
    @org.springframework.beans.factory.annotation.Value("${sms.export.max-rows:200000}")
    private int maxExportRows;

    // No transaction: under the class-level one every exported entity stayed in a single persistence
    // context for the whole export (5M rows by default) on a ~2.5 GB heap. Each page is now its own read.
    @Transactional(Transactional.TxType.NOT_SUPPORTED)
    public byte[] downloadMsgExcell(FilterDto filterDto, User user) {
        // Use SXSSFWorkbook for better memory management with large datasets
        try (SXSSFWorkbook workbook = new SXSSFWorkbook(100)) { // keep 100 rows in memory, exceeding rows will be flushed to disk
            Sheet sheet = workbook.createSheet("Sms_list_Excell");

            // Set default values
            if (filterDto.getMsgCreatedDate() == null && filterDto.getMsgCreatedFrom() == null) {
                filterDto.setMsgCreatedDate(AppTime.nowDate());
            }
            if (filterDto.getLimit() <= 0 || filterDto.getLimit() > maxExportRows) filterDto.setLimit(maxExportRows);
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

            LocalDateTime[] range = messageDateRange(filterDto);
            // Process data in batches
            while (hasMore && totalProcessed < filterDto.getLimit()) {
                // Fixed page size so page N really starts at N*pageSize (shrinking the last page's size
                // shifted its offset); rows past the limit are dropped below.
                Pageable pageable = PageRequest.of(
                        totalProcessed / pageSize,
                        pageSize,
                        Sort.by(filterDto.getSortColumn()).descending()
                );

                Page<MsgMessageQueueArc> pagedData = arcRepository.findByMessagesArcFilters(
                        filterDto.getMsgAccId(),
                        filterDto.getMsgResellerId(),
                        filterDto.getMsgGrpId(),
                        range[0], range[1],
                        filterDto.getMsgStatus(),
                        msgStatusCsv(filterDto),
                        filterDto.getMsgSubmobileNo(),
                        filterDto.getMsgMessage(),
                        filterDto.getMsgSenderId(),
                        pageable
                );

//                List<MsgMessageQueueArc> batch = pagedData.getContent();
                List<MsgMessageQueueArc> batch = new ArrayList<>(pagedData.getContent());
                if (batch.isEmpty()) {
                    break;
                }

                // Process current batch
                if (batch.size() > filterDto.getLimit() - totalProcessed) {
                    batch = new ArrayList<>(batch.subList(0, filterDto.getLimit() - totalProcessed));
                }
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

