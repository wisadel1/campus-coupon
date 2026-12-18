package com.campus.coupon.coupon.mq;

import com.campus.coupon.common.BusinessException;
import com.campus.coupon.common.ErrorCode;
import com.campus.coupon.coupon.config.CouponRabbitConfig;
import com.campus.coupon.coupon.constant.ClaimStatus;
import com.campus.coupon.coupon.service.impl.CouponClaimStateHelper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.amqp.AmqpConnectException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.core.ReturnedMessage;
import org.springframework.amqp.rabbit.core.RabbitTemplate;

import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
class CouponClaimProducerTest {

    @Mock
    private RabbitTemplate rabbitTemplate;

    @Spy
    private ObjectMapper objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());

    @Mock
    private CouponClaimStateHelper claimStateHelper;

    @InjectMocks
    private CouponClaimProducer producer;

    private CouponClaimMessage sampleMessage;

    @BeforeEach
    void setUp() {
        sampleMessage = new CouponClaimMessage(
                "C202612170001",
                10L,
                "T202601",
                1001L,
                LocalDateTime.now().plusDays(1),
                LocalDateTime.now()
        );
    }

    @Test
    void sendClaimMessage_success_attachesCorrelationContext() {
        producer.sendClaimMessage(sampleMessage);

        ArgumentCaptor<CouponClaimCorrelationData> corrCaptor =
                ArgumentCaptor.forClass(CouponClaimCorrelationData.class);
        verify(rabbitTemplate).convertAndSend(
                eq(CouponRabbitConfig.CLAIM_EXCHANGE),
                eq(CouponRabbitConfig.CLAIM_ROUTING_KEY),
                eq(sampleMessage),
                corrCaptor.capture()
        );
        assertEquals("C202612170001", corrCaptor.getValue().getCouponNo());
        assertEquals(10L, corrCaptor.getValue().getTemplateId());
        assertEquals(1001L, corrCaptor.getValue().getUserId());
        verify(claimStateHelper, never()).rollbackRedisClaim(any(), any(), any());
    }

    @Test
    void sendClaimMessage_brokerException_rollsBackRedisAndThrowsMqFailed() {
        doThrow(new AmqpConnectException(new RuntimeException("broker down")))
                .when(rabbitTemplate)
                .convertAndSend(any(String.class), any(String.class), any(Object.class), any(CouponClaimCorrelationData.class));

        BusinessException ex = assertThrows(
                BusinessException.class,
                () -> producer.sendClaimMessage(sampleMessage)
        );

        assertEquals(ErrorCode.MQ_SEND_FAILED.getCode(), ex.getCode());
        verify(claimStateHelper).rollbackRedisClaim(eq(10L), eq(1001L), any());
        verify(claimStateHelper).markClaimStatus("C202612170001", ClaimStatus.FAILED);
    }

    @Test
    void handleConfirm_nack_rollsBackRedisAndMarksFailed() {
        CouponClaimCorrelationData correlationData =
                new CouponClaimCorrelationData("C202612170001", 10L, 1001L);

        producer.handleConfirm(correlationData, false, "exchange error");

        verify(claimStateHelper).rollbackRedisClaim(eq(10L), eq(1001L), any());
        verify(claimStateHelper).markClaimStatus("C202612170001", ClaimStatus.FAILED);
    }

    @Test
    void handleConfirm_ack_doesNothing() {
        CouponClaimCorrelationData correlationData =
                new CouponClaimCorrelationData("C202612170001", 10L, 1001L);

        producer.handleConfirm(correlationData, true, null);

        verify(claimStateHelper, never()).rollbackRedisClaim(any(), any(), any());
        verify(claimStateHelper, never()).markClaimStatus(any(), any());
    }

    @Test
    void handleReturn_unroutableMessage_rollsBackRedisAndMarksFailed() throws Exception {
        byte[] body = objectMapper.writeValueAsBytes(sampleMessage);
        ReturnedMessage returned = new ReturnedMessage(
                new Message(body, new MessageProperties()),
                312,
                "NO_ROUTE",
                CouponRabbitConfig.CLAIM_EXCHANGE,
                "bad.key"
        );

        producer.handleReturn(returned);

        verify(claimStateHelper).rollbackRedisClaim(eq(10L), eq(1001L), any());
        verify(claimStateHelper).markClaimStatus("C202612170001", ClaimStatus.FAILED);
    }
}
