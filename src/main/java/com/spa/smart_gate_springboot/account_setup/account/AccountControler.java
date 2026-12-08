package com.spa.smart_gate_springboot.account_setup.account;


import com.spa.smart_gate_springboot.account_setup.account.dtos.AcDelete;
import com.spa.smart_gate_springboot.account_setup.account.dtos.AcDto;
import com.spa.smart_gate_springboot.account_setup.account.dtos.AcFilterDto;
import com.spa.smart_gate_springboot.dto.Layers;
import com.spa.smart_gate_springboot.user.Role;
import com.spa.smart_gate_springboot.user.UserService;
import com.spa.smart_gate_springboot.utils.StandardJsonResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.constraints.NotNull;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

@RequiredArgsConstructor
@RestController
@RequestMapping("/api/v2/account")
public class AccountControler {
    private final UserService userService;
    private final AccountService accountService;
//    private final ApiKeyService apiKeyService;

    @GetMapping("/reseller/{resellerId}")
    public StandardJsonResponse getAccountByResellerId(@PathVariable @NotNull UUID resellerId) {
        return accountService.getAccountByResellerId(resellerId);
    }

    @GetMapping("/{accId}")
    public StandardJsonResponse getAccountByResellerId2(@PathVariable UUID accId) {
        return accountService.getAccountByAccountId(accId);

    }

    @GetMapping
    public StandardJsonResponse getAccountByResellerId2(HttpServletRequest request, @RequestParam(required = false) String reseller_id) {


        var user = userService.getCurrentUser(request);
        if (user.getLayer().equals(Layers.ACCOUNT)) {
            return accountService.getAccountByAccountId(user.getUsrAccId());
        } else if (user.getRole().equals(Role.SALE)) {
            return accountService.getAccountByCreatedById(user.getUsrId());
        }
        if (reseller_id != null) {
            user.setUsrResellerId(UUID.fromString(reseller_id));
        }
        return accountService.getAccountByResellerId(user.getUsrResellerId());
    }

    @PostMapping("filter")
    public StandardJsonResponse getAccountByResellerFilter(HttpServletRequest request, @RequestBody AcFilterDto acFilterDto) {
        var user = userService.getCurrentUser(request);
        if (user.getRole().equals(Role.SALE)) {
            return accountService.getAccountByCreatedById(user.getUsrId());
        }
        return accountService.getAccountByResellerId(user.getUsrResellerId(), acFilterDto);
    }

    @GetMapping("/balance")
    public StandardJsonResponse getBalanceDto(HttpServletRequest request, @RequestParam(required = false) String account_id) {
        var user = userService.getCurrentUser(request);
        // Drill-down: a reseller/TOP acting "as" an account sees that account's balance.
        UUID accScope = accountService.resolveAccountScope(user, account_id);
        UUID accId = accScope != null ? accScope : user.getUsrAccId();
        return accountService.getBalanceDto(accId);
    }

    @GetMapping("without-sender-id")
    public StandardJsonResponse getAccountsWithoutSenderId(HttpServletRequest request) {
        var user = userService.getCurrentUser(request);
        return accountService.getAccountsWithoutSenderId(user.getUsrResellerId());
    }

    // super_admin:* too: TOP SUPER_ADMIN users hold only those, and TOP manages every account.
    @PreAuthorize("hasAnyAuthority('sale:create_customer', 'management:create','admin:create', 'super_admin:create', 'super_admin:update')")
    @PostMapping
    public StandardJsonResponse saveAccount(@RequestBody Account account, HttpServletRequest request,
                                            @RequestParam(required = false) String reseller_id) {
        var user = userService.getCurrentUser(request);
        return accountService.saveAccount(account, user, reseller_id);
    }


    @GetMapping("distionct-status")
    public StandardJsonResponse getDistinctStatus() {
        StandardJsonResponse resp = new StandardJsonResponse();
        List<AcDto> acDtos = Arrays.stream(AcStatus.values()).map(a -> AcDto.builder().acName(a.name()).build()).collect(Collectors.toList());
        resp.setTotal(acDtos.size());
        resp.setData("result", acDtos, resp);
        return resp;
    }


    @PreAuthorize("hasAnyAuthority('sale:create_customer', 'management:create','admin:create', 'super_admin:delete')")
    @DeleteMapping("/{accId}")
    public StandardJsonResponse deleteAccount( HttpServletRequest request, @PathVariable UUID accId, @RequestBody AcDelete acDelete) {
        var user = userService.getCurrentUser(request);
        return accountService.deleteAccount(accId, user, acDelete);
    }
}

