package com.yaob.telegram.exception;

/**
 * Telegram 接入层异常。
 *
 * <p>message 只允许固定文案或经脱敏的参数，禁止携带 Bot Token、请求 URL、
 * Telegram 原始响应体；全局异常处理器不得把 e.getMessage() 原文回传前端。
 */
public class TgSourceException extends RuntimeException {

    private final TgErrorCode errorCode;

    public TgSourceException(TgErrorCode errorCode) {
        super(errorCode.getMessage());
        this.errorCode = errorCode;
    }

    public TgSourceException(TgErrorCode errorCode, String detail) {
        super(errorCode.getMessage() + (detail == null ? "" : ": " + detail));
        this.errorCode = errorCode;
    }

    public TgSourceException(TgErrorCode errorCode, String detail, Throwable cause) {
        super(errorCode.getMessage() + (detail == null ? "" : ": " + detail), cause);
        this.errorCode = errorCode;
    }

    public TgErrorCode getErrorCode() {
        return errorCode;
    }
}
