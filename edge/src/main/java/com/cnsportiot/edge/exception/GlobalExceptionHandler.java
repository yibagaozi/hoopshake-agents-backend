package com.cnsportiot.edge.exception;

import com.cnsportiot.contracts.common.ApiResponse;
import com.cnsportiot.contracts.common.ErrorInfo;
import com.cnsportiot.contracts.error.BusinessException;
import com.cnsportiot.contracts.error.ErrorCode;
import com.cnsportiot.contracts.error.ErrorCodeSpec;
import com.cnsportiot.contracts.error.FieldError;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.MethodParameter;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.BindException;
import org.springframework.validation.BindingResult;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.servlet.NoHandlerFoundException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.util.ArrayList;
import java.util.List;

@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    /** 业务异常:按携带的 ErrorCodeSpec 输出 */
    @ExceptionHandler(BusinessException.class)
    public ResponseEntity<ApiResponse<ErrorInfo>> handleBusiness(BusinessException ex) {
        ErrorCodeSpec ec = ex.errorCode();
        if (ec.httpStatus().is5xxServerError()) {
            log.error("业务异常({}): {}", ec.error(), ex.getMessage(), ex);
        } else {
            log.debug("业务异常({}): {}", ec.error(), ex.getMessage());
        }
        return build(ec, ex.getMessage(), ex.fieldErrors());
    }

    /** @Valid 请求体校验失败 */
    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ApiResponse<ErrorInfo>> handleMethodArgNotValid(MethodArgumentNotValidException ex) {
        return paramInvalid(ex.getBindingResult());
    }

    /** 表单/查询参数绑定失败 */
    @ExceptionHandler(BindException.class)
    public ResponseEntity<ApiResponse<ErrorInfo>> handleBind(BindException ex) {
        return paramInvalid(ex.getBindingResult());
    }

    /** 处理方法参数级校验失败 */
    @ExceptionHandler(HandlerMethodValidationException.class)
    public ResponseEntity<ApiResponse<ErrorInfo>> handleMethodValidation(HandlerMethodValidationException ex) {
        List<FieldError> fieldErrors = ex.getParameterValidationResults().stream()
                .flatMap(result -> result.getResolvableErrors().stream()
                        .map(err -> new FieldError(
                                paramName(result.getMethodParameter()),
                                err.getDefaultMessage())))
                .toList();
        return build(ErrorCode.PARAM_INVALID, null, fieldErrors);
    }

    /**
     * 未匹配到接口。原先落到兜底处理,返回 500 并记一条"未捕获异常"的 ERROR 日志,
     * 场边程序版本比前端旧、接口还不存在时,看起来像程序出错。与云端一致返回 404,并在消息里带上路径。
     */
    @ExceptionHandler({NoHandlerFoundException.class, NoResourceFoundException.class})
    public ResponseEntity<ApiResponse<ErrorInfo>> handleNotFound(Exception ex) {
        String path = ex instanceof NoResourceFoundException nr ? "/" + nr.getResourcePath()
                : ex instanceof NoHandlerFoundException nh ? nh.getRequestURL() : null;
        log.warn("请求的接口不存在: {}", path);
        return build(ErrorCode.NOT_FOUND, path == null ? "接口不存在" : "接口不存在: " + path, null);
    }

    /** 请求方法不对,与云端一致复用 NOT_FOUND */
    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<ApiResponse<ErrorInfo>> handleMethodNotSupported(HttpRequestMethodNotSupportedException ex) {
        log.warn("请求方法不支持: {}", ex.getMessage());
        return build(ErrorCode.NOT_FOUND, "请求方法不支持: " + ex.getMethod(), null);
    }

    /** 兜底 */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiResponse<ErrorInfo>> handleOthers(Exception ex) {
        log.error("未捕获异常", ex);
        return build(ErrorCode.INTERNAL_ERROR, null, null);
    }

    private ResponseEntity<ApiResponse<ErrorInfo>> paramInvalid(BindingResult br) {
        List<FieldError> fieldErrors = br.getFieldErrors().stream()
                .map(fe -> new FieldError(fe.getField(), fe.getDefaultMessage()))
                .toList();
        return build(ErrorCode.PARAM_INVALID, null, fieldErrors);
    }

    private ResponseEntity<ApiResponse<ErrorInfo>> build(
            ErrorCodeSpec ec, String message, List<FieldError> fieldErrors) {
        ErrorInfo info = new ErrorInfo(ec.error(), fieldErrors);
        ApiResponse<ErrorInfo> body = ApiResponse.error(
                ec.code(), message != null ? message : ec.defaultMessage(), info);
        return ResponseEntity.status(ec.httpStatus()).body(body);
    }

    private static String paramName(MethodParameter p) {
        String name = p.getParameterName();
        return name != null ? name : "arg" + p.getParameterIndex();
    }
}

