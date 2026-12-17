CREATE DATABASE IF NOT EXISTS `campus_coupon`
  DEFAULT CHARACTER SET utf8mb4
  COLLATE utf8mb4_0900_ai_ci;

USE `campus_coupon`;

CREATE TABLE IF NOT EXISTS `coupon_template` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `template_no` varchar(64) NOT NULL COMMENT '券模板唯一编号',
  `name` varchar(128) NOT NULL COMMENT '券模板名称',
  `total_quantity` int NOT NULL COMMENT '总发行量',
  `issued_quantity` int NOT NULL DEFAULT 0 COMMENT '已发放数量',
  `valid_start` datetime NOT NULL COMMENT '领取/使用开始时间',
  `valid_end` datetime NOT NULL COMMENT '领取/使用结束时间',
  `status` tinyint NOT NULL DEFAULT 1 COMMENT '1-启用 0-停用',
  `created_at` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_template_no` (`template_no`),
  KEY `idx_status_valid` (`status`, `valid_start`, `valid_end`),
  CONSTRAINT `chk_template_quantity`
    CHECK (`total_quantity` >= 0 AND `issued_quantity` >= 0 AND `issued_quantity` <= `total_quantity`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `user_coupon` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `coupon_no` varchar(64) NOT NULL COMMENT '券号（唯一标识）',
  `template_id` bigint NOT NULL COMMENT '所属券模板ID',
  `user_id` bigint NOT NULL COMMENT '领取用户ID',
  `status` tinyint NOT NULL DEFAULT 0 COMMENT '0-未使用 1-下单/支付占用（2-已核销、3-已过期预留；过期校验以 expire_time 为准）',
  `order_no` varchar(64) DEFAULT NULL COMMENT '锁定/占用时关联的订单号',
  `received_time` datetime NOT NULL COMMENT '领取时间',
  `expire_time` datetime NOT NULL COMMENT '过期时间',
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_coupon_no` (`coupon_no`),
  UNIQUE KEY `uk_user_template` (`user_id`, `template_id`),
  KEY `idx_user_status` (`user_id`, `status`),
  KEY `idx_template_status` (`template_id`, `status`),
  KEY `idx_order_no` (`order_no`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `orders` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `order_no` varchar(64) NOT NULL COMMENT '业务订单号',
  `user_id` bigint NOT NULL,
  `template_id` bigint NOT NULL,
  `coupon_no` varchar(64) NOT NULL COMMENT '使用的券号',
  `amount` decimal(10,2) NOT NULL DEFAULT 0.00 COMMENT '订单金额',
  `status` varchar(20) NOT NULL COMMENT 'CREATED / PAID / CANCELLED',
  `created_at` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `expire_time` datetime NOT NULL COMMENT '订单超时时间，下单时计算',
  `paid_at` datetime DEFAULT NULL,
  `cancelled_at` datetime DEFAULT NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_order_no` (`order_no`),
  KEY `idx_user_created` (`user_id`, `created_at`),
  KEY `idx_status_expire` (`status`, `expire_time`),
  KEY `idx_template_status_expire` (`template_id`, `status`, `expire_time`),
  KEY `idx_coupon_no` (`coupon_no`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
