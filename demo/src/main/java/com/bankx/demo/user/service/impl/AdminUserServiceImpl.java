package com.bankx.demo.user.service.impl;

import com.bankx.demo.common.base.PageResult;
import com.bankx.demo.common.enums.ErrorCode;
import com.bankx.demo.common.enums.RoleEnum;
import com.bankx.demo.common.enums.UserStatus;
import com.bankx.demo.common.exception.BaseException;
import com.bankx.demo.common.utils.PageableUtils;
import com.bankx.demo.security.entity.Role;
import com.bankx.demo.security.entity.UserRole;
import com.bankx.demo.security.repository.RoleRepository;
import com.bankx.demo.security.service.TokenRevocationService;
import com.bankx.demo.user.entity.User;
import com.bankx.demo.user.repository.UserRepository;
import com.bankx.demo.user.repository.UserSortFields;
import com.bankx.demo.user.service.AdminUserService;
import com.bankx.demo.user.vo.AdminUserVo;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * Admin user management: freeze, unfreeze, assign role.
 *
 * Freezing a user or changing their role revokes all of their existing JWTs right away
 * (see {@link TokenRevocationService}); otherwise a frozen user could keep using a token
 * for up to its full TTL, and a demoted user would keep their old permissions.
 * The revocation runs after the DB commit, so a rolled-back change never logs anyone out.
 *
 * Admins cannot freeze themselves or change their own role, which also guarantees the
 * system always keeps at least one admin.
 *
 * 中文：管理员用户管理。冻结 / 改角色后立即吊销该用户全部 token（事务提交后执行）；
 * 禁止对自己操作，防止把最后一个管理员锁在门外。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AdminUserServiceImpl implements AdminUserService {

    private final UserRepository userRepository;
    private final RoleRepository roleRepository;
    private final TokenRevocationService tokenRevocationService;

    @Override
    @Transactional(readOnly = true)
    public PageResult<AdminUserVo> listUsers(Pageable pageable) {
        Pageable safePageable = PageableUtils.sanitize(pageable, UserSortFields.ALLOWED);
        return PageResult.from(userRepository.findAll(safePageable)).map(this::toVo);
    }

    @Override
    @Transactional(readOnly = true)
    public AdminUserVo getUser(UUID userId) {
        return toVo(findUser(userId));
    }

    @Override
    @Transactional
    public AdminUserVo freezeUser(UUID userId, UUID operatorId, String reason) {
        rejectSelf(userId, operatorId, "freeze");
        User user = findUser(userId);
        if (user.getStatus() != UserStatus.ACTIVE) {
            throw new BaseException(ErrorCode.INVALID_REQUEST,
                    "Only ACTIVE users can be frozen, current status: " + user.getStatus());
        }

        user.setStatus(UserStatus.FROZEN);
        userRepository.save(user);
        revokeTokensAfterCommit(userId);

        log.info("AUDIT user frozen: userId={}, operatorId={}, reason={}", userId, operatorId, reason);
        return toVo(user);
    }

    @Override
    @Transactional
    public AdminUserVo unfreezeUser(UUID userId, UUID operatorId, String reason) {
        User user = findUser(userId);
        if (user.getStatus() != UserStatus.FROZEN) {
            throw new BaseException(ErrorCode.INVALID_REQUEST,
                    "Only FROZEN users can be unfrozen, current status: " + user.getStatus());
        }

        user.setStatus(UserStatus.ACTIVE);
        userRepository.save(user);
        // Old tokens stay revoked; the user simply logs in again.

        log.info("AUDIT user unfrozen: userId={}, operatorId={}, reason={}", userId, operatorId, reason);
        return toVo(user);
    }

    @Override
    @Transactional
    public AdminUserVo assignRole(UUID userId, UUID operatorId, RoleEnum roleName) {
        rejectSelf(userId, operatorId, "change the role of");
        User user = findUser(userId);

        boolean alreadyOnlyThisRole = user.getUserRoles().size() == 1
                && user.getUserRoles().iterator().next().getRole().getName() == roleName;
        if (alreadyOnlyThisRole) {
            throw new BaseException(ErrorCode.DUPLICATE_REQUEST, "User already has role: " + roleName);
        }

        Role role = roleRepository.findByName(roleName)
                .orElseThrow(() -> new BaseException(ErrorCode.RESOURCE_NOT_FOUND, "Role not found: " + roleName));

        // One role per user: replace whatever the user had before.
        // Flush the removals first so the new row cannot collide with a pending delete.
        user.getUserRoles().clear();
        userRepository.saveAndFlush(user);

        UserRole userRole = new UserRole();
        userRole.setUser(user);
        userRole.setRole(role);
        userRole.setAssignedAt(LocalDateTime.now());
        userRole.setAssignedBy(operatorId);
        user.getUserRoles().add(userRole);
        userRepository.save(user);

        // The old role is baked into existing JWT claims; force a fresh login.
        revokeTokensAfterCommit(userId);

        log.info("AUDIT user role assigned: userId={}, operatorId={}, role={}", userId, operatorId, roleName);
        return toVo(user);
    }

    // —— helpers ————————————————————————————————————————————————

    private void rejectSelf(UUID userId, UUID operatorId, String action) {
        if (userId.equals(operatorId)) {
            throw new BaseException(ErrorCode.INVALID_REQUEST, "Admins cannot " + action + " themselves");
        }
    }

    private void revokeTokensAfterCommit(UUID userId) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    tokenRevocationService.revokeAllTokens(userId);
                }
            });
        } else {
            tokenRevocationService.revokeAllTokens(userId);
        }
    }

    private User findUser(UUID userId) {
        return userRepository.findById(userId)
                .orElseThrow(() -> new BaseException(ErrorCode.USER_NOT_FOUND));
    }

    private AdminUserVo toVo(User user) {
        return AdminUserVo.builder()
                .id(user.getId())
                .username(user.getUsername())
                .email(user.getEmail())
                .status(user.getStatus())
                .roles(user.getUserRoles().stream().map(ur -> ur.getRole().getName().name()).toList())
                .lastLoginAt(user.getLastLoginAt())
                .createdAt(user.getCreatedAt())
                .build();
    }
}
