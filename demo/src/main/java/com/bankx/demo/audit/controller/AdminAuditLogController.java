package com.bankx.demo.audit.controller;

import com.bankx.demo.audit.dto.AuditLogSearchRequest;
import com.bankx.demo.audit.entity.AuditLog;
import com.bankx.demo.audit.service.AuditLogService;
import com.bankx.demo.common.audit.Audited;
import com.bankx.demo.common.base.PageResult;
import com.bankx.demo.common.base.ResponseResult;
import com.bankx.demo.common.utils.RequestUtils;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springdoc.core.annotations.ParameterObject;
import org.springframework.data.domain.Pageable;
import org.springframework.data.web.PageableDefault;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 *      "AUDIT_LOG:READ", "AUDIT_LOG:EXPORT"
 */
@RestController
@RequiredArgsConstructor
@RequestMapping("/api/v1/admin/audit-logs")
@Tag(name = "Admin Audit Log", description = "Query and export the audit trail")
public class AdminAuditLogController {

    private final AuditLogService auditLogService;

    @GetMapping
    @Operation(summary = "Search audit logs (newest first)")
    @PreAuthorize("hasAuthority('AUDIT_LOG:READ')")
    public ResponseEntity<ResponseResult<PageResult<AuditLog>>> search(
            @ParameterObject AuditLogSearchRequest filter,
            @ParameterObject @PageableDefault(size = 50) Pageable pageable,
            HttpServletRequest request) {
        String requestId = RequestUtils.getOrCreateRequestId(request);
        return ResponseEntity.ok(ResponseResult.success(
                PageResult.from(auditLogService.search(filter, pageable)), requestId));
    }

    /** Exporting the audit trail is itself audited: "who looked at the logs" matters too. */
    @GetMapping(value = "/export", produces = "text/csv")
    @Operation(summary = "Export audit logs as CSV (max 10,000 rows)")
    @PreAuthorize("hasAuthority('AUDIT_LOG:EXPORT')")
    @Audited(action = "AUDIT_LOG_EXPORT", resourceType = "AUDIT_LOG",
            detail = "'action=' + #filter.action + ', from=' + #filter.from + ', to=' + #filter.to")
    public ResponseEntity<byte[]> export(@ParameterObject AuditLogSearchRequest filter) {
        List<AuditLog> rows = auditLogService.export(filter);
        StringBuilder csv = new StringBuilder(
                "occurred_at,operator_id,operator_email,action,resource_type,resource_id,success,error_code,detail,client_ip,request_id\n");
        for (AuditLog r : rows) {
            csv.append(cell(r.getOccurredAt())).append(',')
               .append(cell(r.getOperatorId())).append(',')
               .append(cell(r.getOperatorEmail())).append(',')
               .append(cell(r.getAction())).append(',')
               .append(cell(r.getResourceType())).append(',')
               .append(cell(r.getResourceId())).append(',')
               .append(cell(r.isSuccess())).append(',')
               .append(cell(r.getErrorCode())).append(',')
               .append(cell(r.getDetail())).append(',')
               .append(cell(r.getClientIp())).append(',')
               .append(cell(r.getRequestId())).append('\n');
        }
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"audit-logs.csv\"")
                .contentType(new MediaType("text", "csv", StandardCharsets.UTF_8))
                .body(csv.toString().getBytes(StandardCharsets.UTF_8));
    }

    /**
     * RFC 4180 quoting, plus CSV-injection defense: a cell starting with = + - @ would be run
     * as a formula when an auditor opens the file in Excel, so it is prefixed with a quote.
     * 中文：CSV 转义 + 防公式注入（= + - @ 开头的单元格在 Excel 里会被当成公式执行）。
     */
    static String cell(Object value) {
        if (value == null) return "";
        String s = value.toString();
        if (!s.isEmpty() && "=+-@\t\r".indexOf(s.charAt(0)) >= 0) {
            s = "'" + s;
        }
        if (s.contains(",") || s.contains("\"") || s.contains("\n") || s.contains("\r")) {
            s = "\"" + s.replace("\"", "\"\"") + "\"";
        }
        return s;
    }
}
