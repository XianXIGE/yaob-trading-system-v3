package com.yaob.common;

import lombok.extern.slf4j.Slf4j;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.UUID;

@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler {

    /** 业务异常：保留业务文案，按业务码返回 */
    @ExceptionHandler(BusinessException.class)
    public Result<Void> handleBusiness(BusinessException e) {
        log.warn("业务异常: {}", e.getMessage());
        return Result.error(e.getCode(), e.getMessage());
    }

    /** 参数校验失败（@Valid）：返回 400 + 字段提示，不暴露内部信息 */
    @ExceptionHandler(MethodArgumentNotValidException.class)
    public Result<Void> handleValidation(MethodArgumentNotValidException e) {
        String msg = ResultCode.PARAM_ERROR.getMsg();
        if (e.getBindingResult().getFieldError() != null) {
            String defaultMsg = e.getBindingResult().getFieldError().getDefaultMessage();
            if (defaultMsg != null && !defaultMsg.isBlank()) {
                msg = defaultMsg;
            }
        }
        return Result.error(ResultCode.PARAM_ERROR.getCode(), msg);
    }

    /** 请求体缺失/JSON 格式错误：返回 400 固定提示 */
    @ExceptionHandler(HttpMessageNotReadableException.class)
    public Result<Void> handleNotReadable(HttpMessageNotReadableException e) {
        return Result.error(ResultCode.PARAM_ERROR.getCode(), "请求参数格式错误");
    }

    /** 兜底异常：对外仅返回固定文案，内部记录带关联 ID 的完整堆栈 */
    @ExceptionHandler(Exception.class)
    public Result<Void> handleException(Exception e) {
        String ref = UUID.randomUUID().toString();
        log.error("系统异常 [ref={}]: ", ref, e);
        return Result.error(ResultCode.SERVER_ERROR.getCode(), "系统繁忙，请稍后再试");
    }
}
