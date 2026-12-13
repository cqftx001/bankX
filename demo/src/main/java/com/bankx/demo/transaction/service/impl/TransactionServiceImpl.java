package com.bankx.demo.transaction.service.impl;

import com.bankx.demo.account.entity.Account;
import com.bankx.demo.account.repository.AccountRepository;
import com.bankx.demo.common.base.PageResult;
import com.bankx.demo.common.enums.*;
import com.bankx.demo.common.exception.BaseException;
import com.bankx.demo.common.utils.PageableUtils;
import com.bankx.demo.ledger.service.LedgerService;
import com.bankx.demo.transaction.dto.*;
import com.bankx.demo.transaction.entity.Transaction;
import com.bankx.demo.transaction.repository.TransactionRepository;
import com.bankx.demo.transaction.repository.TransactionSortFields;
import com.bankx.demo.transaction.repository.TransactionSpecifications;
import com.bankx.demo.transaction.service.TransactionService;
import com.bankx.demo.transaction.vo.TransactionVo;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.retry.annotation.Backoff;
import org.springframework.retry.annotation.Retryable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

@Slf4j
@Service
@RequiredArgsConstructor
public class TransactionServiceImpl implements TransactionService {

    private final TransactionRepository transactionRepository;
    private final AccountRepository accountRepository;
    private final LedgerService ledgerService;

    // ════════════════════════════════════════════════════════════
    // paginated search
    // ════════════════════════════════════════════════════════════

    @Override
    @Transactional(readOnly = true)
    public PageResult<TransactionVo> search(UUID userId,
                                            TransactionSearchRequest req,
                                            Pageable pageable) {
        // Step 1: validate sort fields against whitelist (rejects unsafe sorts with 400)
        Pageable safePageable = PageableUtils.sanitize(pageable, TransactionSortFields.ALLOWED);

        // Step 2: assemble the spec - belongsToUser + notDeleted are baked in
        Specification<Transaction> spec = TransactionSpecifications.buildSpecification(userId, req);

        // Step 3: execute paginated query
        Page<Transaction> page = transactionRepository.findAll(spec, safePageable);

        // Step 4: wrap into our API contract
        return PageResult.from(page).map(tx -> toCustomerVO(tx, userId));
    }

    /**
     * Get all transactions with pagination (for teller/admin use, no user filter)
     * @param pageable
     * @return
     */
    @Override
    public PageResult<TransactionVo> getAllTransactions(TransactionSearchRequest request, Pageable pageable) {
        Pageable safePageable = PageableUtils.sanitize(pageable, TransactionSortFields.ALLOWED);

        Specification<Transaction> spec = TransactionSpecifications.buildSpecification(request);

        Page<Transaction> page = transactionRepository.findAll(spec, safePageable);

        return PageResult.from(page).map(this::toVO);
    }

    // ════════════════════════════════════════════════════════════
    // Existing: deposit / withdraw / transfer (refactored)
    // ════════════════════════════════════════════════════════════

    @Override
    @Transactional
    @Retryable(retryFor = {ObjectOptimisticLockingFailureException.class, DataIntegrityViolationException.class},
            maxAttempts = 3, backoff = @Backoff(delay = 100))
    public TransactionVo deposit(UUID userId, DepositRequest request) {
        Optional<TransactionVo> existing = checkIdempotency(userId, request.getIdempotencyKey(),
                TransactionType.DEPOSIT, null, request.getToAccountId(), request.getAmount(), request.getCurrency());
        if (existing.isPresent()) return existing.get();

        Account toAccount = findActiveAccount(request.getToAccountId());
        validateAccountOwner(toAccount, userId);
        validateCurrency(request.getCurrency(), toAccount);

        toAccount.setBalance(toAccount.getBalance().add(request.getAmount()));
        accountRepository.save(toAccount);

        Transaction tx = buildTransaction(
                TransactionType.DEPOSIT,
                request.getAmount(),
                toAccount.getBalance(),
                request.getIdempotencyKey(),
                request.getDescription(),
                null,
                toAccount,
                request.getCurrency()
        );
        // Flush now so a duplicate idempotency key fails here (unique constraint) and the
        // whole transaction, including the balance changes, rolls back. @Retryable then
        // re-runs the method in a new transaction, where checkIdempotency returns the winner.
        transactionRepository.saveAndFlush(tx);
        ledgerService.record(tx);

        log.info("Deposit completed: txId={}, accountId={}, amount={}",
                tx.getId(), toAccount.getId(), request.getAmount());
        return toVO(tx);
    }

    /*
        * Withdraw with optimistic locking retry
     */
    @Override
    @Transactional
    @Retryable(retryFor = {ObjectOptimisticLockingFailureException.class, DataIntegrityViolationException.class},
            maxAttempts = 3, backoff = @Backoff(delay = 100))
    public TransactionVo withdraw(UUID userId, WithDrawRequest request) {
        Optional<TransactionVo> existing = checkIdempotency(userId, request.getIdempotencyKey(),
                TransactionType.WITHDRAW, request.getFromAccountId(), null, request.getAmount(), request.getCurrency());
        if (existing.isPresent()) return existing.get();

        Account fromAccount = findActiveAccount(request.getFromAccountId());
        validateAccountOwner(fromAccount, userId);
        validateCurrency(request.getCurrency(), fromAccount);

        if (fromAccount.getBalance().compareTo(request.getAmount()) < 0) {
            throw new BaseException(ErrorCode.INSUFFICIENT_FUNDS,
                    "Insufficient funds: available " + fromAccount.getBalance());
        }

        fromAccount.setBalance(fromAccount.getBalance().subtract(request.getAmount()));
        accountRepository.save(fromAccount);

        Transaction tx = buildTransaction(
                TransactionType.WITHDRAW,
                request.getAmount(),
                fromAccount.getBalance(),
                request.getIdempotencyKey(),
                request.getDescription(),
                fromAccount,
                null,
                request.getCurrency()
        );
        // Flush now so a duplicate idempotency key fails here (unique constraint) and the
        // whole transaction, including the balance changes, rolls back. @Retryable then
        // re-runs the method in a new transaction, where checkIdempotency returns the winner.
        transactionRepository.saveAndFlush(tx);
        ledgerService.record(tx);

        log.info("Withdrawal completed: txId={}, accountId={}, amount={}",
                tx.getId(), fromAccount.getId(), request.getAmount());
        return toVO(tx);
    }
    /*
        * Transfer with optimistic locking retry and deadlock prevention
     */
    @Override
    @Transactional
    @Retryable(retryFor = {ObjectOptimisticLockingFailureException.class, DataIntegrityViolationException.class},
            maxAttempts = 3, backoff = @Backoff(delay = 100))
    public TransactionVo transfer(UUID userId, TransferRequest request) {
        Optional<TransactionVo> existing = checkIdempotency(userId, request.getIdempotencyKey(),
                TransactionType.TRANSFER, request.getFromAccountId(), request.getToAccountId(), request.getAmount(), request.getCurrency());
        if (existing.isPresent()) return existing.get();

        if (request.getFromAccountId().equals(request.getToAccountId())) {
            throw new BaseException(ErrorCode.INVALID_REQUEST, "Cannot transfer to the same account");
        }

        // Avoid deadlock by always locking accounts in deterministic order
        UUID firstId  = request.getFromAccountId().compareTo(request.getToAccountId()) < 0
                ? request.getFromAccountId() : request.getToAccountId();
        UUID secondId = request.getFromAccountId().compareTo(request.getToAccountId()) < 0
                ? request.getToAccountId() : request.getFromAccountId();

        Account firstAccount  = findActiveAccount(firstId);
        Account secondAccount = findActiveAccount(secondId);

        Account fromAccount = firstId.equals(request.getFromAccountId()) ? firstAccount : secondAccount;
        Account toAccount   = firstId.equals(request.getToAccountId())   ? firstAccount : secondAccount;

        validateAccountOwner(fromAccount, userId);
        validateCurrency(request.getCurrency(), fromAccount, toAccount);

        if (fromAccount.getBalance().compareTo(request.getAmount()) < 0) {
            throw new BaseException(ErrorCode.INSUFFICIENT_FUNDS,
                    "Insufficient funds: available " + fromAccount.getBalance());
        }

        fromAccount.setBalance(fromAccount.getBalance().subtract(request.getAmount()));
        toAccount.setBalance(toAccount.getBalance().add(request.getAmount()));
        accountRepository.save(fromAccount);
        accountRepository.save(toAccount);

        Transaction tx = buildTransaction(
                TransactionType.TRANSFER,
                request.getAmount(),
                fromAccount.getBalance(),
                request.getIdempotencyKey(),
                request.getDescription(),
                fromAccount,
                toAccount,
                request.getCurrency()
        );
        // Flush now so a duplicate idempotency key fails here (unique constraint) and the
        // whole transaction, including the balance changes, rolls back. @Retryable then
        // re-runs the method in a new transaction, where checkIdempotency returns the winner.
        transactionRepository.saveAndFlush(tx);
        ledgerService.record(tx);

        log.info("Transfer completed: txId={}, from={}, to={}, amount={}",
                tx.getId(), fromAccount.getId(), toAccount.getId(), request.getAmount());
        return toVO(tx);
    }

    /**
     * Get transactions for an account with ownership check
     * @param userId
     * @param accountId
     * @return
     */
    @Override
    @Transactional(readOnly = true)
    public List<TransactionVo> getTransactions(UUID userId, UUID accountId) {
        Account account = accountRepository.findById(accountId)
                .orElseThrow(() -> new BaseException(ErrorCode.ACCOUNT_NOT_FOUND));
        validateAccountOwner(account, userId);

        return transactionRepository.findAllByAccountId(accountId)
                .stream()
                .map(tx -> toCustomerVO(tx, userId))
                .toList();
    }

    /**
     * Reverse a transaction.
     *
     * Naming convention in this method:
     *   - "original..." refers to accounts/directions in the ORIGINAL transaction
     *   - The reversal moves money in the OPPOSITE direction
     */
    @Override
    @Transactional
    @Retryable(
            retryFor = ObjectOptimisticLockingFailureException.class,
            maxAttempts = 3,
            backoff = @Backoff(delay = 100)
    )
    public TransactionVo reverseTransaction(UUID transactionId, UUID operatorUserId, String reason) {
        // 1. Find original transaction
        Transaction originalTx = transactionRepository.findById(transactionId)
                .orElseThrow(() -> new BaseException(
                        ErrorCode.RESOURCE_NOT_FOUND, "Original transaction not found"));

        // 2. Idempotency: cannot reverse an already-reversed transaction
        if (Boolean.TRUE.equals(originalTx.getReversed())) {
            throw new BaseException(ErrorCode.INVALID_REQUEST,
                    "Transaction has already been reversed");
        }

        // 3. Only completed transactions can be reversed
        if (originalTx.getTransactionStatus() != TransactionStatus.COMPLETED) {
            throw new BaseException(ErrorCode.INVALID_REQUEST,
                    "Only completed transactions can be reversed");
        }

        // 4. Do not reverse a reversal transaction (no double reversal)
        if (originalTx.getTransactionType() == TransactionType.REVERSAL) {
            throw new BaseException(ErrorCode.INVALID_REQUEST,
                    "Cannot reverse a reversal transaction");
        }

        BigDecimal amount = originalTx.getAmount();
        CurrencyEnum currency = originalTx.getCurrency();

        // Use clear naming: originalFrom/originalTo match the ORIGINAL transaction's direction
        Account originalFromAccount = originalTx.getFromAccount();
        Account originalToAccount = originalTx.getToAccount();

        Transaction reversalTx;

        switch (originalTx.getTransactionType()) {
            case DEPOSIT -> {
                // Original: money went INTO originalToAccount
                // Reversal: subtract money FROM that account
                Account targetAccount = findActiveAccount(originalToAccount.getId());

                requireFundsForReversal(targetAccount, amount);
                targetAccount.setBalance(targetAccount.getBalance().subtract(amount));
                accountRepository.save(targetAccount);

                reversalTx = buildTransaction(
                        TransactionType.REVERSAL,
                        amount,
                        targetAccount.getBalance(),
                        null,
                        buildReversalDescription(originalTx, reason),
                        targetAccount,   // reversal from = original to
                        null,
                        currency
                );
            }
            case WITHDRAW -> {
                // Original: money went OUT of originalFromAccount
                // Reversal: add money BACK to that account
                Account targetAccount = findActiveAccount(originalFromAccount.getId());

                targetAccount.setBalance(targetAccount.getBalance().add(amount));
                accountRepository.save(targetAccount);

                reversalTx = buildTransaction(
                        TransactionType.REVERSAL,
                        amount,
                        targetAccount.getBalance(),
                        null,
                        buildReversalDescription(originalTx, reason),
                        null,
                        targetAccount,   // reversal to = original from
                        currency
                );
            }
            case TRANSFER -> {
                // Original: originalFromAccount -> originalToAccount
                // Reversal: originalToAccount -> originalFromAccount
                if (originalFromAccount.getId().equals(originalToAccount.getId())) {
                    throw new BaseException(ErrorCode.INVALID_REQUEST,
                            "Cannot reverse transfer between same account");
                }

                // Deterministic loading order to prevent deadlocks
                UUID firstId = originalFromAccount.getId().compareTo(originalToAccount.getId()) < 0
                        ? originalFromAccount.getId() : originalToAccount.getId();
                UUID secondId = originalFromAccount.getId().compareTo(originalToAccount.getId()) < 0
                        ? originalToAccount.getId() : originalFromAccount.getId();

                Account firstAccount = findActiveAccount(firstId);
                Account secondAccount = findActiveAccount(secondId);

                Account origFrom = firstId.equals(originalFromAccount.getId()) ? firstAccount : secondAccount;
                Account origTo = firstId.equals(originalToAccount.getId()) ? firstAccount : secondAccount;

                // Reversal: subtract from origTo, add to origFrom
                requireFundsForReversal(origTo, amount);
                origTo.setBalance(origTo.getBalance().subtract(amount));
                origFrom.setBalance(origFrom.getBalance().add(amount));
                accountRepository.save(origFrom);
                accountRepository.save(origTo);

                reversalTx = buildTransaction(
                        TransactionType.REVERSAL,
                        amount,
                        origTo.getBalance(),
                        null,
                        buildReversalDescription(originalTx, reason),
                        origTo,     // reversal from = original to
                        origFrom,   // reversal to = original from
                        currency
                );
            }

            default -> throw new BaseException(
                    ErrorCode.INVALID_REQUEST,
                    "Unsupported transaction type for reversal: " + originalTx.getTransactionType()
            );
        }

        // Set reversal metadata on the NEW reversal transaction
        reversalTx.setOriginalTransaction(originalTx);
        reversalTx.setReversalReason(normalizeReason(reason));
        reversalTx.setReversed(false);
        reversalTx.setReversedAt(null);
        reversalTx.setReversedBy(null);

        transactionRepository.save(reversalTx);
        // Reversal has swapped from/to, so the ledger posts the mirror of the original entries
        ledgerService.record(reversalTx);

        // Mark the ORIGINAL transaction as reversed (audit trail)
        originalTx.setReversed(true);
        originalTx.setReversedAt(LocalDateTime.now());
        originalTx.setReversedBy(operatorUserId);
        originalTx.setReversalTransaction(reversalTx);
        transactionRepository.save(originalTx);

        log.info(
                "Transaction reversed: originalTxId={}, reversalTxId={}, operatorId={}, amount={}",
                originalTx.getId(),
                reversalTx.getId(),
                operatorUserId,
                amount
        );

        return toVO(reversalTx);
    }

    // ─── Helpers ────────────────────────────────────────────
    private String normalizeReason(String reason) {
        if (reason == null || reason.isBlank()) {
            return "No reason provided";
        }

        String trimmed = reason.trim();

        if (trimmed.length() > 255) {
            return trimmed.substring(0, 255);
        }

        return trimmed;
    }

    private String buildReversalDescription(Transaction originalTx, String reason) {
        return "REVERSAL of transaction "
                + originalTx.getTransactionNumber()
                + ". Reason: "
                + normalizeReason(reason);
    }
    /**
     * Returns the earlier result when this idempotency key was already used by the same user.
     * A key used by another user is rejected instead of leaking that user's transaction.
     *
     * One key stands for one transaction: the same key with another amount, account, type or
     * currency is rejected. Returning the old result would tell the client that a transfer
     * which never happened had succeeded.
     */
    private Optional<TransactionVo> checkIdempotency(UUID userId, String idempotencyKey, TransactionType type,
                                                     UUID fromAccountId, UUID toAccountId,
                                                     BigDecimal amount, CurrencyEnum currency) {
        if (idempotencyKey == null) return Optional.empty();
        Optional<Transaction> existing = transactionRepository.findByIdempotencyKey(idempotencyKey);
        if (existing.isEmpty()) return Optional.empty();

        Transaction tx = existing.get();
        boolean ownedByCaller = isOwnedBy(tx.getFromAccount(), userId) || isOwnedBy(tx.getToAccount(), userId);
        if (!ownedByCaller) {
            throw new BaseException(ErrorCode.DUPLICATE_REQUEST, "Idempotency key has already been used");
        }
        boolean sameRequest = tx.getTransactionType() == type
                && Objects.equals(accountId(tx.getFromAccount()), fromAccountId)
                && Objects.equals(accountId(tx.getToAccount()), toAccountId)
                // The column keeps 4 decimals, so round the request the same way before comparing
                && tx.getAmount().compareTo(amount.setScale(4, RoundingMode.HALF_UP)) == 0
                && tx.getCurrency() == currency;
        if (!sameRequest) {
            throw new BaseException(ErrorCode.DUPLICATE_REQUEST,
                    "Idempotency key has already been used for a different request");
        }
        return Optional.of(toCustomerVO(tx, userId));
    }

    private UUID accountId(Account account) {
        return account == null ? null : account.getId();
    }

    private boolean isOwnedBy(Account account, UUID userId) {
        return account != null && account.getUser().getId().equals(userId);
    }

    private Account findActiveAccount(UUID accountId) {
        Account account = accountRepository.findById(accountId)
                .orElseThrow(() -> new BaseException(ErrorCode.ACCOUNT_NOT_FOUND, "Account not found"));
        if (account.getStatus() != AccountStatus.ACTIVE) {
            throw new BaseException(ErrorCode.INVALID_REQUEST,
                    "Account is not active: " + account.getStatus());
        }
        return account;
    }

    /** There is no exchange: 50 JPY must never be booked as 50 USD. */
    private void validateCurrency(CurrencyEnum currency, Account... accounts) {
        for (Account account : accounts) {
            if (account.getCurrency() != currency) {
                throw new BaseException(ErrorCode.INVALID_REQUEST, "Currency does not match the account");
            }
        }
    }

    /** The receiver may have spent the money already. Then staff settle it with them; no overdraft. */
    private void requireFundsForReversal(Account payer, BigDecimal amount) {
        if (payer.getBalance().compareTo(amount) < 0) {
            throw new BaseException(ErrorCode.INSUFFICIENT_FUNDS,
                    "The account no longer holds the amount to be returned");
        }
    }

    private void validateAccountOwner(Account account, UUID userId) {
        if (!account.getUser().getId().equals(userId)) {
            throw new BaseException(ErrorCode.FORBIDDEN, "You do not have access to this account");
        }
    }

    private String generateTransactionNumber() {
        return "BKX" + UUID.randomUUID().toString().replace("-", "")
                .substring(0, 12).toUpperCase();
    }

    private Transaction buildTransaction(TransactionType type,
                                         BigDecimal amount,
                                         BigDecimal balanceAfter,
                                         String idempotencyKey,
                                         String description,
                                         Account fromAccount,
                                         Account toAccount,
                                         CurrencyEnum currency) {
        Transaction tx = new Transaction();
        tx.setTransactionType(type);
        tx.setAmount(amount);
        tx.setBalanceAfter(balanceAfter);
        tx.setCurrency(currency);
        tx.setTransactionStatus(TransactionStatus.COMPLETED);
        tx.setIdempotencyKey(idempotencyKey);
        tx.setDescription(description);
        tx.setFromAccount(fromAccount);
        tx.setToAccount(toAccount);
        tx.setTransactionNumber(generateTransactionNumber());
        return tx;
    }

    /** balanceAfter belongs to the paying account (the receiving one for a deposit): hide it from the other side. */
    private TransactionVo toCustomerVO(Transaction tx, UUID userId) {
        TransactionVo vo = toVO(tx);
        Account balanceOf = tx.getFromAccount() != null ? tx.getFromAccount() : tx.getToAccount();
        if (!isOwnedBy(balanceOf, userId)) {
            vo.setBalanceAfter(null);
        }
        return vo;
    }

    private TransactionVo toVO(Transaction tx) {
        return TransactionVo.builder()
                .id(tx.getId())
                .transactionNumber(tx.getTransactionNumber())
                .type(tx.getTransactionType())
                .status(tx.getTransactionStatus())
                .amount(tx.getAmount())
                .currency(tx.getCurrency())
                .balanceAfter(tx.getBalanceAfter())
                .fromAccountId(tx.getFromAccount() != null ? tx.getFromAccount().getId() : null)
                .fromAccountNumber(tx.getFromAccount() != null ? tx.getFromAccount().getAccountNumber() : null)
                .toAccountId(tx.getToAccount() != null ? tx.getToAccount().getId() : null)
                .toAccountNumber(tx.getToAccount() != null ? tx.getToAccount().getAccountNumber() : null)
                .description(tx.getDescription())
                .createdAt(tx.getCreatedAt())

                // Reversal fields
                .reversed(tx.getReversed())
                .originalTransactionId(tx.getOriginalTransaction() != null
                        ? tx.getOriginalTransaction().getId()
                        : null)
                .reversalTransactionId(tx.getReversalTransaction() != null
                        ? tx.getReversalTransaction().getId()
                        : null)
                .reversalReason(tx.getReversalReason())
                .reversedAt(tx.getReversedAt())
                .reversedBy(tx.getReversedBy())

                .build();
    }
}