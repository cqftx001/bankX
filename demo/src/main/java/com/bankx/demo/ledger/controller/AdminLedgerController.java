package com.bankx.demo.ledger.controller;

import com.bankx.demo.common.audit.Audited;
import com.bankx.demo.common.base.PageResult;
import com.bankx.demo.common.base.ResponseResult;
import com.bankx.demo.common.utils.RequestUtils;
import com.bankx.demo.ledger.repository.LedgerEntryRepository;
import com.bankx.demo.ledger.service.LedgerReconciliationService;
import com.bankx.demo.ledger.vo.LedgerEntryVo;
import com.bankx.demo.ledger.vo.ReconciliationReport;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springdoc.core.annotations.ParameterObject;
import org.springframework.data.domain.Pageable;
import org.springframework.data.web.PageableDefault;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

/**
 *      "AUDIT_LOG:READ" (reconciliation), "ACCOUNT:READ_ALL" (ledger entries)
 */
@RestController
@RequiredArgsConstructor
@RequestMapping("/api/v1/admin/ledger")
@Tag(name = "Admin Ledger", description = "Double-entry ledger and reconciliation")
public class AdminLedgerController {

    private final LedgerReconciliationService reconciliationService;
    private final LedgerEntryRepository ledgerEntryRepository;

    @GetMapping("/reconciliation")
    @Operation(summary = "Run reconciliation now: stored balances vs ledger")
    @PreAuthorize("hasAuthority('AUDIT_LOG:READ')")
    @Audited(action = "LEDGER_RECONCILE", resourceType = "LEDGER")
    public ResponseEntity<ResponseResult<ReconciliationReport>> reconcile(HttpServletRequest request) {
        String requestId = RequestUtils.getOrCreateRequestId(request);
        return ResponseEntity.ok(ResponseResult.success(reconciliationService.reconcile(), requestId));
    }

    @GetMapping("/accounts/{accountId}/entries")
    @Operation(summary = "Ledger entries of an account, newest first")
    @PreAuthorize("hasAuthority('ACCOUNT:READ_ALL')")
    @Transactional(readOnly = true)
    public ResponseEntity<ResponseResult<PageResult<LedgerEntryVo>>> entries(
            @PathVariable UUID accountId,
            @ParameterObject @PageableDefault(size = 50) Pageable pageable,
            HttpServletRequest request) {
        String requestId = RequestUtils.getOrCreateRequestId(request);
        PageResult<LedgerEntryVo> page = PageResult.from(
                ledgerEntryRepository.findByAccountIdOrderByCreatedAtDesc(accountId, pageable)
        ).map(e -> new LedgerEntryVo(e.getId(), e.getTransaction().getId(),
                e.getAccount() == null ? null : e.getAccount().getId(),
                e.getLedgerAccount(), e.getDirection(), e.getAmount(), e.getCurrency(), e.getCreatedAt()));
        return ResponseEntity.ok(ResponseResult.success(page, requestId));
    }
}
