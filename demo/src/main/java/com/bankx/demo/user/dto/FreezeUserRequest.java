package com.bankx.demo.user.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Data;

@Data
@Schema(description = "Freeze / unfreeze request")
public class FreezeUserRequest {

    @NotBlank(message = "Reason is required")
    @Size(max = 255, message = "Reason must be at most 255 characters")
    @Schema(description = "Why the action is taken (kept in the audit log)", example = "Suspected account takeover")
    private String reason;
}
