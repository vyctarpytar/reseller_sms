package com.spa.smart_gate_springboot.messaging.shedules;

import com.spa.smart_gate_springboot.utils.AppTime;

import com.spa.smart_gate_springboot.account_setup.group.ChGroup;
import com.spa.smart_gate_springboot.account_setup.group.ChGroupService;
import com.spa.smart_gate_springboot.account_setup.member.ChMember;
import com.spa.smart_gate_springboot.account_setup.member.MemberService;
import com.spa.smart_gate_springboot.dto.Layers;
import com.spa.smart_gate_springboot.messaging.send_message.MsgQueue;
import com.spa.smart_gate_springboot.messaging.send_message.QueueMsgService;
import com.spa.smart_gate_springboot.messaging.send_message.dtos.GroupMessageDto;
import com.spa.smart_gate_springboot.messaging.send_message.dtos.SingleMessageDto;
import com.spa.smart_gate_springboot.user.User;
import com.spa.smart_gate_springboot.utils.StandardJsonResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jetbrains.annotations.NotNull;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;

@Component
@RequiredArgsConstructor
@EnableScheduling
@Slf4j
public class ScheduleService {
    private final ScheduleRepository scheduleRepository;
    private final QueueMsgService queueMsgService;
    private final MemberService memberService;
    private final ChGroupService chGroupService;

    @NotNull
    private static String reformatMessage(String message, ChMember m) {
        if (message.contains("@")) {
            // Use a mutable map to handle null values safely
            Map<String, String> placeholders = new HashMap<>();
            placeholders.put("@firstName", m.getChFirstName() != null ? m.getChFirstName() : "");
            placeholders.put("@otherNames", m.getChOtherName() != null ? m.getChOtherName().split(" ")[0] : "");
            placeholders.put("@gender", m.getChGenderCode() != null ? m.getChGenderCode() : "");
            placeholders.put("@mobileNumber", m.getChTelephone() != null ? m.getChTelephone() : "");
            placeholders.put("@dateOfBirth", m.getChDob() != null ? String.valueOf(m.getChDob()) : "");
            placeholders.put("@option1", m.getChOption1() != null ? m.getChOption1() : "");
            placeholders.put("@option2", m.getChOption2() != null ? m.getChOption2() : "");
            placeholders.put("@option3", m.getChOption3() != null ? m.getChOption3() : "");
            placeholders.put("@option4", m.getChOption4() != null ? m.getChOption4() : "");

            // Replace placeholders in the message
            for (Map.Entry<String, String> entry : placeholders.entrySet()) {
                message = message.replace(entry.getKey(), entry.getValue());
            }
        }
        return message;
    }

    public StandardJsonResponse scheduleGroupMessage(UUID grpId, GroupMessageDto grpMessageDto, User user) {
        ChGroup chGroup = chGroupService.getChGroup(grpId);
        Schedule sche = Schedule.builder().schCreatedById(user.getUsrId()).schCreatedByName(user.getEmail()).schAccId(user.getUsrAccId()).schGrpId(grpId).schCreatedOn(AppTime.now()).schMessage(grpMessageDto.getGrpMessage()).schReleaseTime(grpMessageDto.getGrpSendAt()).schSenderid(grpMessageDto.getSenderId()).schGroupName(chGroup.getGroupName()).build();
        scheduleRepository.saveAndFlush(sche);

        SingleMessageDto sendSingleSmsDto = SingleMessageDto.builder().mobile(user.getPhoneNumber()).message(grpMessageDto.getGrpMessage()).senderId(grpMessageDto.getSenderId()).build();
        queueMsgService.sendSingleSms(sendSingleSmsDto, user);
        StandardJsonResponse resp = new StandardJsonResponse();
        resp.setMessage("result", sche, resp);
        resp.setMessage("message", "Messages Scheduled For release at (" + grpMessageDto.getGrpSendAt() + "}. Sample Sent to you.", resp);
        return resp;
    }

    public StandardJsonResponse scheduleSingleSmsMultipleNumbers(SingleMessageDto singleMessageDto, User user) {
        String[] phoneNumbers = singleMessageDto.getMobile().split(",");

        for (String phoneNumber : phoneNumbers) {
            Schedule sche = Schedule.builder().schCreatedById(user.getUsrId()).schCreatedByName(user.getEmail()).schPhoneNumber(phoneNumber).schAccId(user.getUsrAccId()).schCreatedOn(AppTime.now()).schMessage(singleMessageDto.getMessage()).schReleaseTime(singleMessageDto.getSendAt()).schSenderid(singleMessageDto.getSenderId()).build();
            scheduleRepository.saveAndFlush(sche);

            SingleMessageDto sendSingleSmsDto = SingleMessageDto.builder().mobile(user.getPhoneNumber()).message(singleMessageDto.getMessage()).senderId(singleMessageDto.getSenderId()).build();
            queueMsgService.sendSingleSms(sendSingleSmsDto, user);
        }

        StandardJsonResponse resp = new StandardJsonResponse();

        resp.setMessage("message", "Messages Scheduled For release at (" + singleMessageDto.getSendAt() + "}. Sample Sent to you.", resp);
        return resp;
    }

    private static final DateTimeFormatter MINUTE = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    /** Members published per confirmed RabbitMQ batch. */
    private static final int PUBLISH_CHUNK = 1000;

    /**
     * A schedule this late is marked MISSED instead of being sent: a campaign meant for 09:00 arriving
     * hours later (after an outage, or because it was saved with a time already in the past) does more
     * harm than good, and the status makes it visible instead of leaving it PENDING forever.
     */
    @org.springframework.beans.factory.annotation.Value("${sms.schedule.grace-minutes:60}")
    private long graceMinutes;

    /**
     * Release every PENDING schedule that is due. The old version matched {@code release_time = <this
     * minute>} exactly, so any minute the job didn't run in (a deploy or restart, the 60s boot delay, a
     * busy scheduler, a long group publish) and any time stored with seconds was skipped forever and stayed
     * PENDING. Now: everything due within {@code sms.schedule.grace-minutes} is sent, anything older is
     * marked MISSED.
     *
     * <p>A schedule is marked SENT only after RabbitMQ has confirmed every message. If publishing fails it
     * stays PENDING and is retried on the next tick; each message carries a stable dedup key
     * ({@code sched:<schId>:<memberId>}), so members already published are skipped by the consumer, not
     * sent twice. Each schedule is handled on its own, so one bad row can't hold back the rest.
     */
    @Scheduled(initialDelayString = "${sms.scheduling.startup-delay-ms:60000}", fixedDelay = 15000)
    public void runScheduledMessages() {
        LocalDateTime now = AppTime.now();
        List<Schedule> due = scheduleRepository.findDue(now.format(MINUTE));
        for (Schedule schedule : due) {
            try {
                releaseOrMiss(schedule, now);
            } catch (Exception e) {
                log.error("Schedule {} (release {}) failed to publish — left PENDING to retry: {}",
                        schedule.getSchId(), schedule.getSchReleaseTime(), e.getMessage(), e);
            }
        }
    }

    private void releaseOrMiss(Schedule schedule, LocalDateTime now) {
        LocalDateTime releaseAt = parseReleaseTime(schedule.getSchReleaseTime());
        if (releaseAt == null || releaseAt.isBefore(now.minusMinutes(graceMinutes))) {
            log.warn("Schedule {} release time {} is more than {} min past (or unreadable) — marking MISSED, not sending",
                    schedule.getSchId(), schedule.getSchReleaseTime(), graceMinutes);
            schedule.setSchStatus("MISSED");
            schedule.setSchUpdatedOn(now);
            scheduleRepository.save(schedule);
            return;
        }

        log.info("Releasing schedule {} (release {})", schedule.getSchId(), schedule.getSchReleaseTime());
        if (schedule.getSchGrpId() != null) {
            List<ChMember> members = memberService.getChMembersByGroupId(schedule.getSchGrpId());
            List<MsgQueue> chunk = new ArrayList<>(Math.min(PUBLISH_CHUNK, members.size()));
            for (ChMember m : members) {
                MsgQueue msg = buildMessage(schedule, reformatMessage(schedule.getSchMessage(), m), m.getChTelephone());
                msg.setMsgDedupKey("sched:" + schedule.getSchId() + ":" + m.getChId());
                chunk.add(msg);
                if (chunk.size() == PUBLISH_CHUNK) {
                    queueMsgService.publishNewMessages(chunk);
                    chunk = new ArrayList<>(PUBLISH_CHUNK);
                }
            }
            queueMsgService.publishNewMessages(chunk);
        } else {
            MsgQueue msg = buildMessage(schedule, schedule.getSchMessage(), schedule.getSchPhoneNumber());
            msg.setMsgDedupKey("sched:" + schedule.getSchId());
            queueMsgService.publishNewMessage(msg);
        }
        schedule.setSchStatus("SENT");
        schedule.setSchUpdatedOn(now);
        scheduleRepository.save(schedule);
    }

    private static MsgQueue buildMessage(Schedule schedule, String message, String mobile) {
        return MsgQueue.builder().msgAccId(schedule.getSchAccId()).msgStatus("PENDING_PROCESSING")
                .msgSenderId(schedule.getSchSenderid()).msgMessage(message).msgCreatedDate(AppTime.nowDate())
                .msgCreatedTime(String.valueOf(AppTime.now())).msgSubMobileNo(mobile)
                .msgCreatedBy(schedule.getSchCreatedById()).msgGroupId(schedule.getSchGrpId())
                .msgSourceIpAddress(schedule.getSchSourceIp()).build();
    }

    /** "yyyy-MM-dd HH:mm" or "yyyy-MM-dd HH:mm:ss" (both exist in prod); null when unreadable. */
    static LocalDateTime parseReleaseTime(String value) {
        if (value == null || value.length() < 16) return null;
        try {
            return LocalDateTime.parse(value.substring(0, 16).replace('T', ' '), MINUTE);
        } catch (Exception e) {
            return null;
        }
    }

    public StandardJsonResponse getFilteredSchedules(ScheduleFilterDto filterDto, User user) {

        StandardJsonResponse resp = new StandardJsonResponse();


        if (user.getLayer().equals(Layers.ACCOUNT)) {
            List<Schedule> all = scheduleRepository.findAllBySchAccIdOrderBySchCreatedOnDesc(filterDto.getSchAccId());
            resp.setData("result", all, resp);
            resp.setTotal(all.size());
        }


        return resp;
    }

    public StandardJsonResponse updateSchedule(ScheduleDto scheduleDto, User user) {

        Schedule schedule = scheduleRepository.findById(scheduleDto.getSchId()).orElseThrow(() -> new RuntimeException("Schedule Not Found"));

        if (!schedule.getSchStatus().equalsIgnoreCase("PENDING")) throw new RuntimeException("Schedule Cannot Updated");

        schedule.setSchMessage(scheduleDto.getSchMessage());
        schedule.setSchReleaseTime(scheduleDto.getSchReleaseTime());
        schedule.setSchUpdatedOn(AppTime.now());
        schedule.setSchUpdatedById(user.getUsrId());
        schedule.setSchUpdatedByName(user.getEmail());
        StandardJsonResponse resp = new StandardJsonResponse();
        resp.setMessage("result", scheduleRepository.save(schedule), resp);
        resp.setMessage("message", "Messages Schedule Updated Successfully", resp);
        return resp;
    }

    public StandardJsonResponse disaleSchedule(UUID scheduleId, User user) {
        Schedule schedule = scheduleRepository.findById(scheduleId).orElse(null);
        if (schedule == null) throw new RuntimeException("Schedule Not Found");

        if (!schedule.getSchStatus().equalsIgnoreCase("PENDING"))
            throw new RuntimeException("Schedule Cannot Be Deleted");

        schedule.setSchStatus("DISABLED");
        schedule.setSchUpdatedOn(AppTime.now());
        schedule.setSchUpdatedById(user.getUsrId());
        schedule.setSchUpdatedByName(user.getEmail());
        StandardJsonResponse resp = new StandardJsonResponse();
        resp.setMessage("result", scheduleRepository.save(schedule), resp);
        resp.setMessage("message", "Messages Schedule Disabled Successfully", resp);
        return resp;
    }
}
