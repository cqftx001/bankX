package com.bankx.demo.user.service;

import com.bankx.demo.common.base.PageResult;
import com.bankx.demo.common.enums.RoleEnum;
import com.bankx.demo.user.vo.AdminUserVo;
import org.springframework.data.domain.Pageable;

import java.util.UUID;

public interface AdminUserService {

    PageResult<AdminUserVo> listUsers(Pageable pageable);

    AdminUserVo getUser(UUID userId);

    AdminUserVo freezeUser(UUID userId, UUID operatorId, String reason);

    AdminUserVo unfreezeUser(UUID userId, UUID operatorId, String reason);

    AdminUserVo assignRole(UUID userId, UUID operatorId, RoleEnum role);
}
