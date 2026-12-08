package com.spa.smart_gate_springboot.account_setup.account;

import com.spa.smart_gate_springboot.utils.AppTime;


import com.spa.smart_gate_springboot.account_setup.account.dtos.AcDelete;
import com.spa.smart_gate_springboot.account_setup.account.dtos.AcFilterDto;
import com.spa.smart_gate_springboot.account_setup.account.dtos.BalanceDto;
import com.spa.smart_gate_springboot.account_setup.reseller.ResellerRepo;
import com.spa.smart_gate_springboot.dto.Layers;
import com.spa.smart_gate_springboot.errorhandling.ApplicationExceptionHandler;
import com.spa.smart_gate_springboot.messaging.send_message.api.ApiKeyService;
import com.spa.smart_gate_springboot.user.Role;
import com.spa.smart_gate_springboot.user.User;
import com.spa.smart_gate_springboot.user.UserService;
import com.spa.smart_gate_springboot.utils.GlobalUtils;
import com.spa.smart_gate_springboot.utils.StandardJsonResponse;
import jakarta.transaction.Transactional;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.http.util.TextUtils;
import org.springframework.beans.BeanUtils;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

@Service
@RequiredArgsConstructor
@Slf4j
public class AccountService {


    private final AccountRepository accountRepository;
    private final UserService userService;
    private final ResellerRepo resellerRepo;
    private final GlobalUtils gu;
    private final ApiKeyService apiKeyService;


    public Account findByAccId(UUID id) {
        if (id == null) throw new ApplicationExceptionHandler.resourceNotFoundException("No account was specified for this request. Please select an account and try again.");

        return this.accountRepository.findById(id).orElseThrow(() -> new ApplicationExceptionHandler.resourceNotFoundException("We couldn't find that account. It may have been removed."));
    }

    /**
     * Resolve the account a data query should be scoped to, honoring the optional
     * {@code account_id} drill-down param sent by the portal while enforcing tenant
     * isolation:
     * <ul>
     *   <li>ACCOUNT users are always pinned to their own account (param ignored).</li>
     *   <li>RESELLER users may only drill into accounts that belong to their own
     *       reseller; any other account is denied.</li>
     *   <li>TOP users may act as any account.</li>
     * </ul>
     *
     * @return the account UUID to filter by, or {@code null} when no account-level
     *         scope applies (e.g. a reseller viewing all their accounts).
     */
    public UUID resolveAccountScope(User user, String accountId) {
        // An account user can never escape their own account.
        if (user.getLayer().equals(Layers.ACCOUNT)) {
            return user.getUsrAccId();
        }
        if (TextUtils.isEmpty(accountId)) {
            return null;
        }
        UUID accId = UUID.fromString(accountId);
        if (user.getLayer().equals(Layers.RESELLER)) {
            Account account = findByAccId(accId);
            if (account.getAccResellerId() == null
                    || !account.getAccResellerId().equals(user.getUsrResellerId())) {
                throw new AccessDeniedException("Account does not belong to your reseller");
            }
        }
        return accId;
    }

    public Account save(Account acc) {
        return accountRepository.saveAndFlush(acc);
    }

    public StandardJsonResponse getBalanceDto(UUID accId) {
        StandardJsonResponse resp = new StandardJsonResponse();
        Account account = findByAccId(accId);
        String resellerName = "";
        if (account.getAccResellerId() != null) {
            resellerName = resellerRepo.findById(account.getAccResellerId())
                    .map(r -> r.getRsCompanyName())
                    .orElse("");
        }
        if (account.getAccStatus() == null) {
            account.setAccStatus(AcStatus.ACTIVE);
        }

        BigDecimal divide = gu.getDivide(account.getAccMsgBal(), account.getAccSmsPrice());
        BalanceDto dto = BalanceDto.builder().accBalance(account.getAccMsgBal()).accStatus(account.getAccStatus().name()).accName(account.getAccName()).accResellerName(resellerName).accRate(account.getAccSmsPrice()).accToDisableOnDate(account.getAccToDisableOnDate()).accUnits(divide.longValue()).build();

        resp.setData("result", dto, resp);
        return resp;
    }


    public StandardJsonResponse getAccountByResellerId(UUID resellerId) {
        StandardJsonResponse resp = new StandardJsonResponse();
        List<Account> accountList = findAccountByResellerId(resellerId);
        resp.setData("result", accountList, resp);
        resp.setTotal(accountList.size());
        return resp;
    }

    public StandardJsonResponse getAccountByResellerId(UUID resellerId, AcFilterDto filterDto) {
        StandardJsonResponse resp = new StandardJsonResponse();


        var accName = filterDto.getAccName();
        if (!TextUtils.isEmpty(accName)) accName = "%" + accName + "%";
        var accStatus = filterDto.getAccStatus();
        var accAccId = filterDto.getAccAccId();
        var accCreatedDate = filterDto.getAccCreatedDate();
        var accDateFrom = filterDto.getAccDateFrom();
        var accDateTo = filterDto.getAccDateTo();
        var accOfficeMobile = filterDto.getAccOfficeMobile();
        if (!TextUtils.isEmpty(accOfficeMobile)) accOfficeMobile = "%" + accOfficeMobile + "%";

        List<Account> accountList = accountRepository.filterAccounts(accName, accStatus, accAccId, accCreatedDate, accDateFrom, accDateTo, accOfficeMobile);
        resp.setData("result", accountList, resp);
        resp.setTotal(accountList.size());
        return resp;
    }

    public StandardJsonResponse getAccountByCreatedById(UUID usrId) {
        StandardJsonResponse resp = new StandardJsonResponse();
        List<Account> accountList = accountRepository.findByAccCreatedBy(usrId);
        resp.setData("result", accountList, resp);
        resp.setTotal(accountList.size());
        return resp;
    }

    public List<Account> findAccountByResellerId(UUID resellerId) {
        return accountRepository.findByAccResellerId(resellerId);
    }

    public StandardJsonResponse getAccountByAccountId(UUID usrAccId) {
        StandardJsonResponse resp = new StandardJsonResponse();
        List<Account> accountList = new ArrayList<>();
        Account account = findByAccId(usrAccId);
        accountList.add(account);
        resp.setData("result", accountList, resp);
        resp.setTotal(accountList.size());
        return resp;
    }

    public StandardJsonResponse getAccountsWithoutSenderId(UUID resellerId) {
        StandardJsonResponse resp = new StandardJsonResponse();
        List<Account> accountList = accountRepository.getAccountsWithoutSenderId(resellerId);
        resp.setData("result", accountList, resp);
        resp.setTotal(accountList.size());
        return resp;
    }


    @Transactional
    /**
     * Create or edit an account.
     * <ul>
     *   <li><b>Edit</b> — the account must be in the caller's scope ({@link #resolveAccountScope}: an ACCOUNT
     *   user only their own, a RESELLER only its own accounts, TOP any). The edit never moves the account
     *   to another reseller nor rewrites who created it and when — it used to stamp the caller's own
     *   reseller on every save, so a TOP user editing an account pulled it out of its reseller.</li>
     *   <li><b>Create</b> — the account belongs to the caller's reseller; a TOP user drilled into a reseller
     *   ({@code reseller_id}) creates it under that reseller.</li>
     * </ul>
     */
    public StandardJsonResponse saveAccount(Account accountdto, User user, String drilledResellerId) {
        if (accountdto.getAccReorderLevel() != null && accountdto.getAccReorderLevel() < 0) {
            StandardJsonResponse resp = new StandardJsonResponse();
            resp.setSuccess(false);
            resp.setMessage("message", "Reorder level cannot be negative", resp);
            return resp;
        }
        UUID acc = accountdto.getAccId();
        Account account = new Account();
        if (acc != null) {
            if (!acc.equals(resolveAccountScope(user, acc.toString()))) {
                throw new AccessDeniedException("You can only edit your own account");
            }
            account = findByAccId(acc);
        }
        UUID resellerId = acc != null ? account.getAccResellerId() : newAccountResellerId(user, drilledResellerId);
        UUID createdBy = acc != null ? account.getAccCreatedBy() : user.getUsrId();
        LocalDateTime createdDate = acc != null ? account.getAccCreatedDate() : AppTime.now();

        accountdto.setAccSmppEnabled(null); // owned by SmppConnectionService; the edit form echoes it back
        BeanUtils.copyProperties(accountdto, account, gu.getNullPropertyNames(accountdto));

        StandardJsonResponse resp = new StandardJsonResponse();
        // Set after the copy so nothing the form echoes back can move the account or rewrite its origin.
        account.setAccResellerId(resellerId);
        account.setAccCreatedBy(createdBy);
        account.setAccCreatedDate(createdDate);
        account.setAccUsername(accountdto.getAccName());

        if (account.getAccMsgBal() == null) {
            account.setAccMsgBal(BigDecimal.valueOf(50));
        }
        Account acco = save(account);
        resp.setData("result", acco, resp);
        if (acc == null) {
            createDefaultAdmin(acco);
        }
        apiKeyService.createApiKey(acco);

        resp.setMessage("message", "Account Created Successfully", resp);
        return resp;
    }

    /** Reseller a new account is created under: TOP drilled into a reseller → that one; else the caller's. */
    private UUID newAccountResellerId(User user, String drilledResellerId) {
        if (user.getLayer() == Layers.TOP && !TextUtils.isEmpty(drilledResellerId)) {
            return UUID.fromString(drilledResellerId);
        }
        return user.getUsrResellerId();
    }

    private void createDefaultAdmin(Account account) {
        var admin = User.builder().layer(Layers.ACCOUNT).role(Role.ADMIN).email(account.getAccAdminEmail()).firstname(account.getAccName()).phoneNumber(account.getAccAdminMobile()).createdBy(account.getAccCreatedBy()).usrResellerId(account.getAccResellerId()).usrAccId(account.getAccId()).build();
        userService.createDefaultAdminUser(admin);
    }


    public BigDecimal getAccountBalancesForReseller(UUID rsId) {
        return accountRepository.getAccountBalancesForReseller(rsId);
    }

    public void refundCostCharged(UUID msgAccId, BigDecimal msgCostId) {
        accountRepository.refundCostCharged(msgAccId, msgCostId);
    }

    /**
     * Reserve-then-send: atomically debit {@code cost} units from the account, but only if the
     * balance can cover it. Returns {@code true} when the units were debited (caller may send the
     * SMS), {@code false} when there were not enough units (caller must NOT send). This replaces the
     * old "check the balance, then publish a fire-and-forget debit later" flow, which let many
     * in-flight messages all pass the check before any of them debited — draining the balance below
     * zero. The guard + row lock live in {@link AccountRepository#updateAccountMsgBal}.
     */
    @Transactional
    public boolean tryDebitAccountMsgBal(UUID accId, BigDecimal cost) {
        return accountRepository.updateAccountMsgBal(accId, cost) > 0;
    }

    public StandardJsonResponse deleteAccount(UUID accId, User user, AcDelete acDelete) {
        Account account = findByAccId(accId);
        account.setAccStatus(AcStatus.DELETED);
        account.setAccDeletedBy(user.getEmail());
        account.setAccDeletedDate(AppTime.now());
        account.setAccDeletedReason(acDelete.getAcDeleteReason());
        save(account);

        // delete users
        user.setUsrDeletedReason(acDelete.getAcDeleteReason());
        userService.deleteUserByAccId(accId, user);

        // revoke the API key — it authenticates on its own, so it would keep sending (and spending
        // the account's units) after the delete. createApiKey refuses DELETED accounts, so it stays gone.
        apiKeyService.deleteApiKeyForAccount(accId);


        StandardJsonResponse resp = new StandardJsonResponse();
        resp.setMessage("message", "Account Data will be deleted after 30 days", resp);
        return resp;
    }

    /** Active-account count per reseller id, in one query; resellers with none are absent from the map. */
    public java.util.Map<UUID, Long> activeAccountCountsByReseller(java.util.Collection<UUID> resellerIds) {
        java.util.Map<UUID, Long> counts = new java.util.HashMap<>();
        if (resellerIds == null || resellerIds.isEmpty()) return counts;
        for (Object[] row : accountRepository.countActiveByResellerIds(resellerIds, AcStatus.ACTIVE)) {
            counts.put((UUID) row[0], ((Number) row[1]).longValue());
        }
        return counts;
    }

    public List<Account> findByAccResellerId(UUID rsId) {
        return accountRepository.findAllByAccResellerId(rsId);
    }

    @Scheduled(initialDelayString = "${sms.scheduling.startup-delay-ms:60000}", fixedRate = 10000)
    public void UpdateApiKeys() {
        List<Account> withoutKeys = accountRepository.fetchAccountsWithoutApiKeys(AcStatus.ACTIVE);
        if(!withoutKeys.isEmpty())log.info("Without keys: {}", withoutKeys.size());
        for (Account acco : withoutKeys) {
            apiKeyService.createApiKey(acco);
        }
    }
}
