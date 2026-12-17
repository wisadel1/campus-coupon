package com.campus.coupon.agent.controller;

import com.campus.coupon.agent.service.AgentService;
import com.campus.coupon.common.BusinessException;
import com.campus.coupon.common.ErrorCode;
import com.campus.coupon.common.Result;
import com.campus.coupon.template.dto.StockResponse;
import jakarta.annotation.Resource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

@RestController
@RequestMapping("/api/agent")
public class AgentController {

    @Resource
    private AgentService agentService;

    @Value("${app.agent.api-key:}")
    private String configuredApiKey;

    @GetMapping("/stock/{templateNo}")
    public Result<StockResponse> stock(
            @PathVariable String templateNo,
            @RequestHeader(value = "X-Agent-Api-Key", required = false) String apiKey) {
        if (!isAuthorized(apiKey)) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }
        return Result.success(agentService.getStock(templateNo));
    }

    private boolean isAuthorized(String apiKey) {
        if (configuredApiKey == null || configuredApiKey.isBlank() || apiKey == null) {
            return false;
        }
        return MessageDigest.isEqual(
                configuredApiKey.getBytes(StandardCharsets.UTF_8),
                apiKey.getBytes(StandardCharsets.UTF_8)
        );
    }
}
