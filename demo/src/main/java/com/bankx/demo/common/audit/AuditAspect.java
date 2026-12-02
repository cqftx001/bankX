package com.bankx.demo.common.audit;

import com.bankx.demo.audit.entity.AuditLog;
import com.bankx.demo.audit.service.AuditLogService;
import com.bankx.demo.common.exception.BaseException;
import com.bankx.demo.common.utils.RequestUtils;
import com.bankx.demo.security.model.CustomUserDetails;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.reflect.MethodSignature;
import org.springframework.context.expression.MethodBasedEvaluationContext;
import org.springframework.core.DefaultParameterNameDiscoverer;
import org.springframework.expression.ExpressionParser;
import org.springframework.expression.spel.standard.SpelExpressionParser;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.time.LocalDateTime;

/**
 * Writes one audit row per {@link Audited} call, after the business method has finished.
 *
 * Placed on controllers, so it runs OUTSIDE the business transaction: a success is recorded
 * only after the commit, and a failure (exception) is recorded even though the business
 * transaction rolled back (AuditLogService.save uses REQUIRES_NEW).
 *
 * If writing the audit row itself fails we log an error and do not fail the request: the
 * money has already moved, and an error response would make the client retry. A stricter
 * bank might choose fail-closed instead (write the audit row inside the business transaction).
 *
 * 中文：审计切面放在 Controller 层，位于业务事务之外：成功在提交后记录，失败即使业务回滚也会记录。
 * 审计写入失败只告警、不影响业务响应（fail-open）；更严格的做法是与业务同事务写入（fail-closed）。
 */
@Slf4j
@Aspect
@Component
@RequiredArgsConstructor
public class AuditAspect {

    private static final ExpressionParser PARSER = new SpelExpressionParser();
    private static final DefaultParameterNameDiscoverer NAMES = new DefaultParameterNameDiscoverer();

    private final AuditLogService auditLogService;

    @Around("@annotation(audited)")
    public Object audit(ProceedingJoinPoint pjp, Audited audited) throws Throwable {
        Object result = null;
        Throwable failure = null;
        try {
            result = pjp.proceed();
            return result;
        } catch (Throwable t) {
            failure = t;
            throw t;
        } finally {
            write(pjp, audited, result, failure);
        }
    }

    private void write(ProceedingJoinPoint pjp, Audited audited, Object result, Throwable failure) {
        try {
            AuditLog row = new AuditLog();
            row.setOccurredAt(LocalDateTime.now());
            row.setAction(audited.action());
            row.setResourceType(audited.resourceType());
            row.setSuccess(failure == null);
            if (failure != null) {
                row.setErrorCode(failure instanceof BaseException be
                        ? be.getErrorCode().getCode()
                        : failure.getClass().getSimpleName());
            }

            Authentication auth = SecurityContextHolder.getContext().getAuthentication();
            if (auth != null && auth.getPrincipal() instanceof CustomUserDetails user) {
                row.setOperatorId(user.getUserId());
                row.setOperatorEmail(user.getEmail());
            }

            MethodBasedEvaluationContext ctx = new MethodBasedEvaluationContext(
                    null, ((MethodSignature) pjp.getSignature()).getMethod(), pjp.getArgs(), NAMES);
            ctx.setVariable("result", result);
            row.setResourceId(truncate(eval(audited.resourceId(), ctx), 100));
            row.setDetail(truncate(eval(audited.detail(), ctx), 500));

            if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attrs) {
                HttpServletRequest request = attrs.getRequest();
                row.setClientIp(request.getRemoteAddr());
                row.setRequestId(RequestUtils.getOrCreateRequestId(request));
            }

            auditLogService.save(row);
        } catch (Exception e) {
            log.error("Failed to write audit log: action={}, cause={}", audited.action(), e.getMessage(), e);
        }
    }

    private static String eval(String expression, MethodBasedEvaluationContext ctx) {
        if (expression == null || expression.isBlank()) return null;
        try {
            Object value = PARSER.parseExpression(expression).getValue(ctx);
            return value == null ? null : value.toString();
        } catch (Exception e) {
            // e.g. #result?... on a failed call; never let auditing break on a bad expression
            return null;
        }
    }

    private static String truncate(String s, int max) {
        return s == null || s.length() <= max ? s : s.substring(0, max);
    }
}
