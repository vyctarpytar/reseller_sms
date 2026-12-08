package com.spa.smart_gate_springboot.messaging.send_message.airtel;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.transaction.annotation.Transactional;

public interface AirtelNumberRepository extends JpaRepository<AirtelNumber, Long> {

    boolean existsByAnNumber(String msgSubMobileNo);

    /**
     * Delete every row learned under the old rule (recorded on any Airtel send, which swept in
     * Safaricom numbers). Those are exactly the rows with no {@code an_reason}; rows recorded from a
     * {@code DeliveryImpossible} DLR always carry one, so this is safe to run on every boot.
     */
    @Modifying
    @Transactional
    @Query(nativeQuery = true, value = "delete from msg.airtel_numbers where an_reason is null")
    int deleteLegacyRows();

    /**
     * Delete every recorded number that Safaricom has delivered to at some point: those are Safaricom
     * subscribers whose {@code DeliveryImpossible} meant phone off / inactive SIM / DND, not "on Airtel".
     * Deliveries through the Airtel gateway ({@code msg_sender_level = 'SWITCHPORT'}) don't count, so a
     * genuine Airtel number that Airtel has delivered to stays. Idempotent; run on every boot.
     */
    @Modifying
    @Transactional
    @Query(nativeQuery = true, value = """
            delete from msg.airtel_numbers an
            where exists (
                select 1 from msg.message_queue_arc a
                where a.msg_status = 'DeliveredToTerminal'
                  and a.msg_sender_level is distinct from 'SWITCHPORT'
                  and a.msg_sub_mobile_no in (an.an_number,
                                              '0' || substr(an.an_number, 4),
                                              '+' || an.an_number,
                                              substr(an.an_number, 4))
            )
            """)
    int deleteSafaricomDelivered();
}
