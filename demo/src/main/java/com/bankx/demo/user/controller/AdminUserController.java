package com.bankx.demo.user.controller;

import com.bankx.demo.common.audit.Audited;
import com.bankx.demo.common.base.PageResult;
import com.bankx.demo.common.base.ResponseResult;
import com.bankx.demo.common.utils.RequestUtils;
import com.bankx.demo.security.model.CustomUserDetails;
import com.bankx.demo.user.dto.AssignRoleRequest;
import com.bankx.demo.user.dto.FreezeUserRequest;
import com.bankx.demo.user.service.AdminUserService;
import com.bankx.demo.user.vo.AdminUserVo;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springdoc.core.annotations.ParameterObject;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.web.PageableDefault;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

/**
 *      "USER:READ_ALL", "USER:FREEZE", "USER:UNFREEZE", "USER:ASSIGN_ROLE"
 */
@RestController
@RequiredArgsConstructor
@RequestMapping("/api/v1/admin/users")
@Tag(name = "Admin User Controller", description = "Admin user management: freeze, unfreeze, assign role")
public class AdminUserController {

    private final AdminUserService adminUserService;

    @GetMapping
    @Operation(summary = "List users with pagination")
    @PreAuthorize("hasAuthority('USER:READ_ALL')")
    public ResponseEntity<ResponseResult<PageResult<AdminUserVo>>> listUsers(
            @ParameterObject @PageableDefault(size = 20, sort = "createdAt", direction = Sort.Direction.DESC)
            Pageable pageable,
            HttpServletRequest request) {
        String requestId = RequestUtils.getOrCreateRequestId(request);
        return ResponseEntity.ok(ResponseResult.success(adminUserService.listUsers(pageable), requestId));
    }

    @GetMapping("/{userId}")
    @Operation(summary = "Get a user")
    @PreAuthorize("hasAuthority('USER:READ_ALL')")
    public ResponseEntity<ResponseResult<AdminUserVo>> getUser(
            @PathVariable UUID userId,
            HttpServletRequest request) {
        String requestId = RequestUtils.getOrCreateRequestId(request);
        return ResponseEntity.ok(ResponseResult.success(adminUserService.getUser(userId), requestId));
    }

    @PatchMapping("/{userId}/freeze")
    @Audited(action = "USER_FREEZE", resourceType = "USER", resourceId = "#userId", detail = "#body.reason")
    @Operation(summary = "Freeze a user and revoke all of their sessions")
    @PreAuthorize("hasAuthority('USER:FREEZE')")
    public ResponseEntity<ResponseResult<AdminUserVo>> freezeUser(
            @PathVariable UUID userId,
            @Valid @RequestBody FreezeUserRequest body,
            @AuthenticationPrincipal CustomUserDetails operator,
            HttpServletRequest request) {
        String requestId = RequestUtils.getOrCreateRequestId(request);
        AdminUserVo vo = adminUserService.freezeUser(userId, operator.getUserId(), body.getReason());
        return ResponseEntity.ok(ResponseResult.success(vo, requestId));
    }

    @PatchMapping("/{userId}/unfreeze")
    @Audited(action = "USER_UNFREEZE", resourceType = "USER", resourceId = "#userId", detail = "#body.reason")
    @Operation(summary = "Unfreeze a user")
    @PreAuthorize("hasAuthority('USER:UNFREEZE')")
    public ResponseEntity<ResponseResult<AdminUserVo>> unfreezeUser(
            @PathVariable UUID userId,
            @Valid @RequestBody FreezeUserRequest body,
            @AuthenticationPrincipal CustomUserDetails operator,
            HttpServletRequest request) {
        String requestId = RequestUtils.getOrCreateRequestId(request);
        AdminUserVo vo = adminUserService.unfreezeUser(userId, operator.getUserId(), body.getReason());
        return ResponseEntity.ok(ResponseResult.success(vo, requestId));
    }

    @PatchMapping("/{userId}/role")
    @Audited(action = "USER_ASSIGN_ROLE", resourceType = "USER", resourceId = "#userId", detail = "'role=' + #body.role")
    @Operation(summary = "Replace a user's role and revoke their sessions")
    @PreAuthorize("hasAuthority('USER:ASSIGN_ROLE')")
    public ResponseEntity<ResponseResult<AdminUserVo>> assignRole(
            @PathVariable UUID userId,
            @Valid @RequestBody AssignRoleRequest body,
            @AuthenticationPrincipal CustomUserDetails operator,
            HttpServletRequest request) {
        String requestId = RequestUtils.getOrCreateRequestId(request);
        AdminUserVo vo = adminUserService.assignRole(userId, operator.getUserId(), body.getRole());
        return ResponseEntity.ok(ResponseResult.success(vo, requestId));
    }
}
