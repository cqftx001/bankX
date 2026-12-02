package com.bankx.demo.audit.entity;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.Setter;
import org.hibernate.annotations.Immutable;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * Append-only audit record: who did what, to which resource, when, from where, and whether it worked.
 * @Immutable stops Hibernate from ever issuing UPDATE; there is no delete API. In production the
 * application DB user should additionally be denied UPDATE/DELETE on this table.
 *
 * 中文：只追加的审计记录。Hibernate 层禁止 UPDATE，接口层不提供删除；生产环境还应在数据库层面收回该表的 UPDATE/DELETE 权限。
 */
@Getter
@Setter
@Entity
@Immutable
@Table(name = "audit_logs", indexes = {
        @Index(name = "idx_audit_occurred_at", columnList = "occurred_at"),
        @Index(name = "idx_audit_operator", columnList = "operator_id"),
        @Index(name = "idx_audit_resource", columnList = "resource_type, resource_id")
})
public class AuditLog {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Column(name = "occurred_at", nullable = false, updatable = false)
    private LocalDateTime occurredAt;

    /** Null for anonymous calls such as a failed login. */
    @Column(name = "operator_id", updatable = false)
    private UUID operatorId;

    @Column(name = "operator_email", length = 100, updatable = false)
    private String operatorEmail;

    @Column(name = "action", nullable = false, length = 50, updatable = false)
    private String action;

    @Column(name = "resource_type", nullable = false, length = 30, updatable = false)
    private String resourceType;

    @Column(name = "resource_id", length = 100, updatable = false)
    private String resourceId;

    @Column(name = "success", nullable = false, updatable = false)
    private boolean success;

    /** Business error code (e.g. 2003) or exception class name on failure. */
    @Column(name = "error_code", length = 100, updatable = false)
    private String errorCode;

    @Column(name = "detail", length = 500, updatable = false)
    private String detail;

    @Column(name = "client_ip", length = 64, updatable = false)
    private String clientIp;

    @Column(name = "request_id", length = 64, updatable = false)
    private String requestId;
}
