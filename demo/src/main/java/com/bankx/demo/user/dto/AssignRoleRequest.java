package com.bankx.demo.user.dto;

import com.bankx.demo.common.enums.RoleEnum;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import lombok.Data;

@Data
@Schema(description = "Assign role request (replaces the user's current role)")
public class AssignRoleRequest {

    @NotNull(message = "Role is required")
    @Schema(description = "Role name", example = "ROLE_TELLER")
    private RoleEnum role;
}
