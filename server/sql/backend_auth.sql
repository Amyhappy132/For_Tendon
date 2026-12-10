-- ============================================================================
-- TendonAI 后端认证扩展表（在 tendonai_schema.sql 之后执行）
-- MySQL 8.0+ / InnoDB / utf8mb4
--
-- 说明：
--   app_user 本身不存密码，管理平台账号与 App 登录凭据分表存放；
--   登录动作必须同时写入 consent_record，形成「登录即授权」的审计链。
-- ============================================================================

SET NAMES utf8mb4;

-- 管理平台账号：医生端 / 运营端
CREATE TABLE IF NOT EXISTS `admin_user` (
    `id`            BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    `username`      VARCHAR(64)  NOT NULL,
    `password_hash` VARCHAR(255) NOT NULL COMMENT 'PBKDF2: iter$saltB64$hashB64',
    `display_name`  VARCHAR(64)  DEFAULT NULL,
    `role`          VARCHAR(16)  NOT NULL DEFAULT 'DOCTOR' COMMENT 'DOCTOR=医生端 ADMIN=运营端',
    `status`        TINYINT      NOT NULL DEFAULT 1 COMMENT '1=正常 0=停用',
    `last_login_at` DATETIME(3)  DEFAULT NULL,
    `created_at`    DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    `updated_at`    DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_admin_username` (`username`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='医生端/运营端登录账号';

-- App 登录凭据：账号 -> app_user
CREATE TABLE IF NOT EXISTS `app_credential` (
    `id`            BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    `account`       VARCHAR(128) NOT NULL COMMENT 'App 登录账号（邮箱或手机号）',
    `password_hash` VARCHAR(255) NOT NULL,
    `user_id`       BIGINT UNSIGNED NOT NULL,
    `created_at`    DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    `updated_at`    DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_app_account` (`account`),
    KEY `idx_user` (`user_id`),
    CONSTRAINT `fk_credential_user` FOREIGN KEY (`user_id`) REFERENCES `app_user` (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='App 账号密码（只存哈希，不存明文）';

-- 登录审计
CREATE TABLE IF NOT EXISTS `login_audit` (
    `id`          BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    `principal`   VARCHAR(128) NOT NULL COMMENT '账号或 app account',
    `user_type`   VARCHAR(16)  NOT NULL COMMENT 'ADMIN / APP',
    `client_ip`   VARCHAR(45)  DEFAULT NULL,
    `success`     TINYINT(1)   NOT NULL,
    `reason`      VARCHAR(64)  DEFAULT NULL COMMENT '失败原因：BAD_PASSWORD / DISABLED / NO_CONSENT ...',
    `created_at`  DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (`id`),
    KEY `idx_principal_time` (`principal`, `created_at` DESC)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='登录审计（成功与失败都记录）';

-- App 用户健康档案：姓名仍存 app_user.display_name，这里只放评估需要的个人参数
CREATE TABLE IF NOT EXISTS `user_profile` (
    `user_id`       BIGINT UNSIGNED NOT NULL,
    `gender`        TINYINT UNSIGNED NOT NULL DEFAULT 0 COMMENT '0=未设置 1=男 2=女',
    `age`           TINYINT UNSIGNED NOT NULL DEFAULT 0 COMMENT '0=未填写',
    `height_cm`     SMALLINT UNSIGNED NOT NULL DEFAULT 0 COMMENT '0=未填写',
    `weight_kg`     SMALLINT UNSIGNED NOT NULL DEFAULT 0 COMMENT '0=未填写',
    `dominant_hand` TINYINT UNSIGNED NOT NULL DEFAULT 0 COMMENT '0=未设置 1=左 2=右',
    `created_at`    DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    `updated_at`    DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (`user_id`),
    CONSTRAINT `fk_profile_user` FOREIGN KEY (`user_id`) REFERENCES `app_user` (`id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='App 用户资料（年龄/身高体重/惯用手，供风险评估与医生端参考）';
