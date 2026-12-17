package com.campus.coupon.agent.dto.request;

import jakarta.validation.constraints.NotBlank;
import lombok.Data;

@Data
public class AgentStockRequest {
    @NotBlank
    private String token;

    @NotBlank
    private String templateNo;
}
