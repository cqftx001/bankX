package com.bankx.demo.audit.service;

import com.bankx.demo.audit.dto.AuditLogSearchRequest;
import com.bankx.demo.audit.entity.AuditLog;
import com.bankx.demo.audit.repository.AuditLogRepository;
import jakarta.persistence.criteria.Predicate;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;

@Service
@RequiredArgsConstructor
public class AuditLogService {

    public static final int EXPORT_MAX_ROWS = 10_000;

    private final AuditLogRepository auditLogRepository;

    /**
     * REQUIRES_NEW: the audit row commits on its own, so a FAILED business operation
     * (whose transaction rolls back) is still recorded.
     * 中文：独立事务写入，业务回滚也不影响失败记录落库。
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void save(AuditLog log) {
        auditLogRepository.save(log);
    }

    @Transactional(readOnly = true)
    public Page<AuditLog> search(AuditLogSearchRequest req, Pageable pageable) {
        Pageable sorted = PageRequest.of(pageable.getPageNumber(), pageable.getPageSize(),
                Sort.by(Sort.Direction.DESC, "occurredAt"));
        return auditLogRepository.findAll(spec(req), sorted);
    }

    @Transactional(readOnly = true)
    public List<AuditLog> export(AuditLogSearchRequest req) {
        return auditLogRepository.findAll(spec(req),
                PageRequest.of(0, EXPORT_MAX_ROWS, Sort.by(Sort.Direction.DESC, "occurredAt"))).getContent();
    }

    private Specification<AuditLog> spec(AuditLogSearchRequest r) {
        return (root, query, cb) -> {
            List<Predicate> p = new ArrayList<>();
            if (r.getOperatorId() != null) p.add(cb.equal(root.get("operatorId"), r.getOperatorId()));
            if (r.getAction() != null) p.add(cb.equal(root.get("action"), r.getAction()));
            if (r.getResourceType() != null) p.add(cb.equal(root.get("resourceType"), r.getResourceType()));
            if (r.getResourceId() != null) p.add(cb.equal(root.get("resourceId"), r.getResourceId()));
            if (r.getSuccess() != null) p.add(cb.equal(root.get("success"), r.getSuccess()));
            if (r.getFrom() != null) p.add(cb.greaterThanOrEqualTo(root.get("occurredAt"), r.getFrom()));
            if (r.getTo() != null) p.add(cb.lessThan(root.get("occurredAt"), r.getTo()));
            return cb.and(p.toArray(new Predicate[0]));
        };
    }
}
