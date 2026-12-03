package com.yaob.telegram.exception;

/** 跟单模块统一错误码；与技术方案第五节对齐。 */
public enum TgErrorCode {
    PARAM_INVALID(4001, "参数校验失败"),
    NOT_SUBSCRIBED(4003, "未订阅或非 VIP"),
    SNAPSHOT_INVALID(4004, "快照解析不完整或已过期"),
    RULE_REJECTED(4009, "风控闸口拒绝"),
    TG_API_ERROR(5001, "Telegram 接口异常"),
    ORDER_ERROR(5002, "下单异常");

    private final int code;
    private final String message;

    TgErrorCode(int code, String message) {
        this.code = code;
        this.message = message;
    }

    public int getCode() {
        return code;
    }

    public String getMessage() {
        return message;
    }
}
