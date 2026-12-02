package com.bankx.demo.common.audit;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a controller method whose every call (success AND failure) is written to the audit log.
 *
 * resourceId and detail are SpEL expressions evaluated against the method parameters
 * (by name, e.g. "#userId", "#body.reason") and, on success, "#result" (the return value).
 * Arguments are never serialized wholesale, so passwords and tokens cannot leak into the log:
 * only what the expression explicitly picks is stored.
 *
 * 中文：声明式审计。只记录 SpEL 显式选取的字段，绝不整体序列化入参，避免密码等敏感信息落库。
 */
@Documented
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface Audited {

    /** e.g. USER_FREEZE, TRANSFER, LOGIN */
    String action();

    /** e.g. USER, ACCOUNT, TRANSACTION */
    String resourceType();

    /** SpEL; may be empty. */
    String resourceId() default "";

    /** SpEL; may be empty. Keep it free of secrets. */
    String detail() default "";
}
