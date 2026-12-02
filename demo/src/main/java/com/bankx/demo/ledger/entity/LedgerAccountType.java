package com.bankx.demo.ledger.entity;

/**
 * Which book an entry is posted to.
 *
 * From the bank's point of view a customer deposit account is a LIABILITY (money the bank
 * owes the customer), so it has a normal CREDIT balance: balance = credits - debits.
 * CASH_CLEARING is the bank's own asset/settlement book: the other side of every deposit
 * and withdrawal, i.e. money entering or leaving the bank.
 *
 * 中文：客户存款账户在银行眼里是负债（贷方余额）；CASH_CLEARING 是银行现金/清算科目，
 * 存取款的另一条腿记在这里。
 */
public enum LedgerAccountType {
    CUSTOMER,
    CASH_CLEARING
}
