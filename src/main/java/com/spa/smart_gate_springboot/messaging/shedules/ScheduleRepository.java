package com.spa.smart_gate_springboot.messaging.shedules;

import lombok.RequiredArgsConstructor;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Repository;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.UUID;
@Repository
public interface ScheduleRepository extends JpaRepository<Schedule, UUID> {
    List<Schedule> findAllBySchReleaseTimeEqualsAndSchStatus(String schReleaseTime,String schStatus);

    /**
     * PENDING schedules whose release minute is at or before {@code :nowMinute} ("yyyy-MM-dd HH:mm").
     * Release times are stored as text, some with seconds ("yyyy-MM-dd HH:mm:ss"), so only the first 16
     * characters are compared — a fixed-width ISO prefix, so string order is time order.
     */
    @org.springframework.data.jpa.repository.Query(nativeQuery = true, value = """
            SELECT * FROM msg.msg_schedule
            WHERE sch_status = 'PENDING' AND substring(sch_release_time, 1, 16) <= :nowMinute
            ORDER BY sch_release_time
            """)
    List<Schedule> findDue(@org.springframework.data.repository.query.Param("nowMinute") String nowMinute);
    List<Schedule> findAllBySchAccIdOrderBySchCreatedOnDesc(UUID id);
}

