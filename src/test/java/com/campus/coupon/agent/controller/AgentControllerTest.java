package com.campus.coupon.agent.controller;

import com.campus.coupon.agent.service.AgentService;
import com.campus.coupon.common.ErrorCode;
import com.campus.coupon.common.GlobalExceptionHandler;
import com.campus.coupon.template.dto.StockResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ExtendWith(MockitoExtension.class)
class AgentControllerTest {

    @Mock
    private AgentService agentService;

    @InjectMocks
    private AgentController agentController;

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(agentController, "configuredApiKey", "secret-agent-key");
        mockMvc = MockMvcBuilders.standaloneSetup(agentController)
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @Test
    void stock_missingApiKey_returnsUnauthorizedBusinessCode() throws Exception {
        mockMvc.perform(get("/api/agent/stock/T202601"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(ErrorCode.UNAUTHORIZED.getCode()));

        verify(agentService, never()).getStock("T202601");
    }

    @Test
    void stock_wrongApiKey_returnsUnauthorizedBusinessCode() throws Exception {
        mockMvc.perform(get("/api/agent/stock/T202601")
                        .header("X-Agent-Api-Key", "wrong-key"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(ErrorCode.UNAUTHORIZED.getCode()));

        verify(agentService, never()).getStock("T202601");
    }

    @Test
    void stock_blankConfiguredKey_failsClosed() throws Exception {
        ReflectionTestUtils.setField(agentController, "configuredApiKey", "");

        mockMvc.perform(get("/api/agent/stock/T202601")
                        .header("X-Agent-Api-Key", ""))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(ErrorCode.UNAUTHORIZED.getCode()));

        verify(agentService, never()).getStock("T202601");
    }

    @Test
    void stock_validApiKey_returnsStockSnapshot() throws Exception {
        StockResponse stock = new StockResponse();
        stock.setTemplateNo("T202601");
        stock.setTotalQuantity(100);
        stock.setIssuedQuantity(30);
        stock.setDbRemaining(70);
        stock.setRedisRemaining(70);
        when(agentService.getStock("T202601")).thenReturn(stock);

        mockMvc.perform(get("/api/agent/stock/T202601")
                        .header("X-Agent-Api-Key", "secret-agent-key"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.templateNo").value("T202601"))
                .andExpect(jsonPath("$.data.dbRemaining").value(70));
    }
}
