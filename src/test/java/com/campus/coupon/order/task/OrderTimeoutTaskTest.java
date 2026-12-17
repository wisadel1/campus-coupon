package com.campus.coupon.order.task;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.campus.coupon.order.entity.Order;
import com.campus.coupon.order.mapper.OrderMapper;
import com.campus.coupon.order.service.OrderService;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Collections;
import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class OrderTimeoutTaskTest {

    @Mock
    private OrderMapper orderMapper;

    @Mock
    private OrderService orderService;

    @InjectMocks
    private OrderTimeoutTask orderTimeoutTask;

    @BeforeAll
    static void initMybatisPlusTableInfo() {
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfoHelper.initTableInfo(assistant, Order.class);
    }

    @Test
    void scanTimeoutOrders_advancesCursorWhenOrderCancelFails() {
        Order badOrder = new Order();
        badOrder.setId(5L);
        badOrder.setOrderNo("O_BAD");

        Order goodOrder = new Order();
        goodOrder.setId(8L);
        goodOrder.setOrderNo("O_GOOD");

        when(orderMapper.selectList(any()))
                .thenReturn(List.of(badOrder, goodOrder))
                .thenReturn(Collections.emptyList());
        when(orderService.cancelOrder("O_BAD", "TIMEOUT"))
                .thenThrow(new RuntimeException("rollback failed"));
        when(orderService.cancelOrder("O_GOOD", "TIMEOUT"))
                .thenReturn(true);

        orderTimeoutTask.scanTimeoutOrders();

        verify(orderMapper, times(2)).selectList(any());
        verify(orderService).cancelOrder("O_BAD", "TIMEOUT");
        verify(orderService).cancelOrder("O_GOOD", "TIMEOUT");
    }
}
