package com.spa.smart_gate_springboot.account_setup.account;

import com.spa.smart_gate_springboot.account_setup.shortsetup.MsgShortcodeSetup;
import jakarta.persistence.*;
import jakarta.validation.constraints.NotNull;
import lombok.*;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Date;
import java.util.List;
import java.util.UUID;

@AllArgsConstructor
@RequiredArgsConstructor
@Getter
@Setter
@Builder
@Table(schema = "js_core")
@Entity(name = "jsc_accounts")
public class Account {
    @Id
    @GeneratedValue
    @Column(name = "acc_id")
    private UUID accId;
    private UUID accResellerId;
    @Column(nullable = false)
    @NotNull(message = "accName cannot be null")
    private String accName;
    private String accWebsite;
    private String accOfficeMobile;
    private String accOfficeTel;
    private String accStreet;
    private String accPostalAddress;
    private String accPostalCode;
    private String accCity;
    @Builder.Default
    private String accCountry = "KENYA";
    private String accIndustry;
    private String accComment;
    private UUID accAssignedTo;
    @Column(nullable = false, updatable = false)
    private UUID accCreatedBy;
    private LocalDateTime accCreatedDate;
    private String accCode;

    @Column(nullable = false)
    @NotNull(message = "accMsgBal cannot be null")
    @Builder.Default
    private BigDecimal accMsgBal = BigDecimal.ZERO;
    private String accUsername;
    private String accPhysicalAddress;
    @Column(nullable = false)
    private BigDecimal accSmsPrice;

    @Column(nullable = false)
    private Long accLicenceValidity;

    private String accDeliveryUrl;
    private String accActivateNonSaf;
    private String accUseAlternativeSender;

    //    @Enumerated(EnumType.STRING)
    private AcStatus accStatus;
    @Column(nullable = false)
    @NotNull(message = "accAdminMobile cannot be null")
    private String accAdminMobile;
    @Column(nullable = false)
    @NotNull(message = "accAdminEmail cannot be null")
    private String accAdminEmail;

    /**
     * Unit balance at or below which the account admin gets a low-balance alert (email + SMS).
     * Null falls back to the platform default {@code sms.low-balance.threshold}; 0 turns alerts off.
     * See {@code LowBalanceAlertCron}.
     */
    private Long accReorderLevel;
    private String accKraFileName;
    private String accIncorporationCertFileName;
    private String accAuthorizationFileName;
    private Date accToDisableOnDate;
    private Integer accToDiableTimer;


    /**
     * Serialised to the portal (the sender-ID screens read it off every account). Loaded with the account,
     * in batches, because spring.jpa.open-in-view is off: a lazy collection would fail to serialise once
     * the repository call's session has closed. @BatchSize keeps a page of N accounts to ONE extra query,
     * where the old open-in-view lazy load ran one per account.
     */
    @OneToMany(fetch = FetchType.EAGER)
    @org.hibernate.annotations.BatchSize(size = 100)
    @JoinColumn(name = "sh_acc_id", referencedColumnName = "acc_id", insertable = false, updatable = false)
    private List<MsgShortcodeSetup> senderId;


    private LocalDateTime accDeletedDate;
    private String accDeletedBy;
    private String accDeletedReason;

    /**
     * Timestamp of the last low-balance alert sent to the account admin.
     * Used to throttle alerts to at most one per hour.
     */
    private LocalDateTime accLastLowBalAlert;

    /**
     * True while the account holds at least one active SMPP connection ({@code smpp.smpp_connections}).
     * It is a channel flag, not an account type: the API key keeps working alongside it. Maintained by
     * {@code SmppConnectionService} — never set it from a request body.
     */
    private Boolean accSmppEnabled;
}
