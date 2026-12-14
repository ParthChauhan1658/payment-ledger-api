package com.paymentledger.api;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.paymentledger.ledger.AccountBalance;
import com.paymentledger.ledger.LedgerService;

@RestController
@RequestMapping("/v1/accounts")
public class AccountController {

    private final LedgerService ledger;

    public AccountController(LedgerService ledger) {
        this.ledger = ledger;
    }

    @GetMapping("/{id}/balance")
    public BalanceResponse balance(@PathVariable String id) {
        AccountBalance balance = ledger.getBalance(PublicId.ACCOUNT.parse(id));
        return new BalanceResponse(
                PublicId.ACCOUNT.format(balance.accountId()), balance.balance(), balance.currency());
    }
}
