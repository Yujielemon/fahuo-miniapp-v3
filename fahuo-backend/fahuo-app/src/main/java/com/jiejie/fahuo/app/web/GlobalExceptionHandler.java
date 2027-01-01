package com.jiejie.fahuo.app.web;

import com.jiejie.fahuo.common.api.ApiResponse;
import com.jiejie.fahuo.common.exception.BusinessException;
import jakarta.validation.ConstraintViolationException;
import jakarta.validation.ElementKind;
import jakarta.validation.Path;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.validation.BindException;
import org.springframework.web.HttpMediaTypeNotAcceptableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.ServletRequestBindingException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartException;
import org.springframework.web.multipart.support.MissingServletRequestPartException;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * 统一异常响应：预期状态保留原 HTTP 状态与必要响应头，响应体始终是
 * {@link ApiResponse}（code/message/data/timestamp）。
 *
 * <p>业务层用 {@link ResponseStatusException} 表达的预期状态
 * （400/401/403/404/409/503 等）以及 Spring MVC 的标准客户端错误
 * （方法不支持、媒体类型不支持、参数缺失/类型不符、请求体不可读等）
 * 不能被宽泛的 {@code Exception} 兜底转成 500。未知内部错误仍为
 * 500，只返回通用文案，完整堆栈保留在服务端日志中，不向客户端
 * 泄漏内部异常、SQL、堆栈或敏感信息。</p>
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log =
            LoggerFactory.getLogger(GlobalExceptionHandler.class);

    /**
     * 已知的面向用户业务文案白名单：只有这些
     * {@link ResponseStatusException#getReason()} 可以透传给客户端。
     * reason 的来源无法从字符串本身判断，来源不明（可能是内部错误
     * 详情、SQL、上游响应等）一律回落到按状态的安全默认文案，
     * 状态码与错误码不变。新增面向用户的业务文案时须同步加入
     * 本白名单，否则客户端只会看到默认文案。
     */
    private static final Set<String> CLIENT_FACING_REASONS = Set.of(
            "分享单不存在",
            "已成功支付单的微信交易号不一致",
            "当前客户账户不可用",
            "当前微信客户身份未绑定 OpenID，请重新微信登录",
            "当前订单状态不能取消，请联系商家处理",
            "微信关单失败，暂不能取消，请稍后再试",
            "微信支付交易状态不是 SUCCESS",
            "微信支付交易类型不是小程序 JSAPI",
            "微信支付付款人身份与分享单客户不匹配",
            "微信支付付款人身份与订单客户不匹配",
            "微信支付单号不匹配",
            "微信支付单号不存在",
            "微信支付商户号或小程序 AppID 不匹配",
            "微信支付实付金额与分享单金额不一致",
            "微信支付实付金额与订单金额不一致",
            "微信支付尚未配置，请先完成商户号、证书和 APIv3 密钥配置",
            "微信支付尚未配置，请联系商家",
            "微信支付成功通知缺少交易号或成功时间",
            "微信支付通知缺少付款人 OpenID",
            "微信支付金额或币种信息无效",
            "微信查单身份或状态不一致",
            "支付处理中，暂不能取消，请稍后再试",
            "支付服务不可用，无法查单结算",
            "支付状态待核实，暂不能取消，请稍后再试",
            "新支付已暂停，请稍后再试",
            "本地支付单不存在",
            "模拟支付未开启",
            "订单不存在",
            "订单已发货，不能直接取消，请申请售后退货退款",
            "订单已支付，请刷新后重试",
            "订单支付状态异常，请联系商家处理",
            "订单状态已变化，请刷新后重试",
            "订单金额必须大于0元才能发起微信支付",
            "订单金额超出微信支付支持范围",
            "请先微信登录");

    @ExceptionHandler(BusinessException.class)
    public ResponseEntity<ApiResponse<Void>> handleBusiness(
            BusinessException ex) {

        return ResponseEntity.status(
                HttpStatusCode.valueOf(ex.getHttpStatus()))
                .body(ApiResponse.failure(
                        ex.getCode(), ex.getMessage()));
    }

    // 方法级权限检查失败，统一返回403
    @ExceptionHandler(AccessDeniedException.class)
    public ResponseEntity<ApiResponse<Void>> handleAccessDenied(
            AccessDeniedException ex) {

        log.warn("Access denied: {}", ex.getMessage());

        return ResponseEntity.status(HttpStatus.FORBIDDEN)
                .body(ApiResponse.failure(
                        "FORBIDDEN", "没有执行此操作的权限"));
    }

    // 控制器内抛出的认证失败与安全过滤链入口保持同一契约：401/UNAUTHORIZED。
    // 不回显异常细节，避免泄漏账号/凭据相关信息。
    @ExceptionHandler(AuthenticationException.class)
    public ResponseEntity<ApiResponse<Void>> handleAuthentication(
            AuthenticationException ex) {

        log.warn("Authentication failed: {}", ex.getClass().getSimpleName());

        return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                .body(ApiResponse.failure(
                        "UNAUTHORIZED", "请先登录或登录状态已过期"));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ApiResponse<Void>> handleValidation(
            MethodArgumentNotValidException ex) {

        return validationFailure(ex);
    }

    // 表单/查询参数绑定校验失败与 @RequestBody 校验保持同一契约。
    @ExceptionHandler(BindException.class)
    public ResponseEntity<ApiResponse<Void>> handleBind(
            BindException ex) {

        return validationFailure(ex);
    }

    private ResponseEntity<ApiResponse<Void>> validationFailure(
            BindException ex) {

        String message = ex.getBindingResult().getFieldErrors()
                .stream()
                .findFirst()
                .map(error -> validationMessage(error.getField(),
                        error.getDefaultMessage()))
                .orElse("请求参数不正确");

        return ResponseEntity.badRequest()
                .body(ApiResponse.failure(
                        "VALIDATION_ERROR", message));
    }

    // 控制器方法约束在 Spring MVC 中以 HandlerMethodValidationException
    // 抛出（其父类是 ResponseStatusException，这里细分处理以保留
    // VALIDATION_ERROR 契约）。必须先区分校验对象：入参校验失败是
    // 客户端输入错误（400），返回值校验失败是服务端返回值错误，
    // 客户端无从修正，走通用 500 且不回显校验详情。入参错误只回
    // 参数名与约束文案，不回显被拒绝的原始值。
    @ExceptionHandler(HandlerMethodValidationException.class)
    public ResponseEntity<ApiResponse<Void>> handleMethodValidation(
            HandlerMethodValidationException ex) {

        if (ex.isForReturnValue()) {
            return internalError("Return value validation failed", ex);
        }

        String message = ex.getParameterValidationResults().stream()
                .flatMap(result -> result.getResolvableErrors().stream()
                        .map(error -> validationMessage(
                                result.getMethodParameter().getParameterName(),
                                error.getDefaultMessage())))
                .findFirst()
                .orElse("请求参数不正确");

        return ResponseEntity.badRequest()
                .body(ApiResponse.failure(
                        "VALIDATION_ERROR", message));
    }

    // @Validated 控制器/服务走 AOP 方法校验时，入参与返回值违规都以
    // ConstraintViolationException 抛出：属性路径含 RETURN_VALUE 节点
    // 的是服务端返回值错误，走通用 500 不回显详情；其余（入参/字段）
    // 是输入错误，保留 400/VALIDATION_ERROR。
    @ExceptionHandler(ConstraintViolationException.class)
    public ResponseEntity<ApiResponse<Void>> handleConstraintViolation(
            ConstraintViolationException ex) {

        boolean returnValueViolation = ex.getConstraintViolations().stream()
                .flatMap(violation -> {
                    List<Path.Node> nodes = new ArrayList<>();
                    violation.getPropertyPath().forEach(nodes::add);
                    return nodes.stream();
                })
                .anyMatch(node -> node.getKind() == ElementKind.RETURN_VALUE);
        if (returnValueViolation) {
            return internalError("Return value validation failed", ex);
        }

        String message = ex.getConstraintViolations().stream()
                .findFirst()
                .map(violation -> validationMessage(
                        lastPathNode(violation.getPropertyPath()),
                        violation.getMessage()))
                .orElse("请求参数不正确");

        return ResponseEntity.badRequest()
                .body(ApiResponse.failure(
                        "VALIDATION_ERROR", message));
    }

    /**
     * 业务层预期的 HTTP 状态：保留原状态码与异常携带的响应头
     * （如 503 的 Retry-After、405 的 Allow），错误码按状态统一映射。
     * 4xx 与 503 只有命中 {@link #CLIENT_FACING_REASONS} 白名单的
     * 已知业务文案才透传；来源不明的 reason（内部错误详情等）与
     * 其他 5xx 一律回落安全默认文案，不向客户端回显。
     */
    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<ApiResponse<Void>> handleResponseStatus(
            ResponseStatusException ex) {

        HttpStatusCode status = ex.getStatusCode();
        boolean clientFacing = status.is4xxClientError()
                || status.value() == HttpStatus.SERVICE_UNAVAILABLE.value();
        String reason = ex.getReason();
        boolean knownReason = reason != null
                && CLIENT_FACING_REASONS.contains(reason);
        String message = clientFacing && knownReason
                ? reason
                : defaultMessage(status);

        if (clientFacing) {
            // 未知 reason 不进日志原文，避免内部详情扩散。
            log.warn("Expected response status {}: {}", status.value(),
                    knownReason ? message : "(reason suppressed)");
        } else {
            log.error("Response status exception {}", status.value(), ex);
        }

        return ResponseEntity.status(status)
                .headers(ex.getHeaders())
                .body(ApiResponse.failure(
                        codeForStatus(status), message));
    }

    // 请求方法不支持：405，并按 HTTP 规范返回 Allow 头。
    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<ApiResponse<Void>> handleMethodNotSupported(
            HttpRequestMethodNotSupportedException ex) {

        log.warn("Method not supported: {}", ex.getMethod());

        return ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED)
                .headers(ex.getHeaders())
                .allow(ex.getSupportedHttpMethods().toArray(
                        new org.springframework.http.HttpMethod[0]))
                .body(ApiResponse.failure(
                        "METHOD_NOT_ALLOWED", "请求方法不支持"));
    }

    // 请求内容类型不支持：415，并返回 Accept 头告知可接受的类型。
    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    public ResponseEntity<ApiResponse<Void>> handleMediaTypeNotSupported(
            HttpMediaTypeNotSupportedException ex) {

        log.warn("Media type not supported: {}", ex.getContentType());

        ResponseEntity.BodyBuilder builder = ResponseEntity
                .status(HttpStatus.UNSUPPORTED_MEDIA_TYPE)
                .headers(ex.getHeaders());
        if (!ex.getSupportedMediaTypes().isEmpty()) {
            builder.header("Accept",
                    org.springframework.http.MediaType.toString(
                            ex.getSupportedMediaTypes()));
        }
        return builder.body(ApiResponse.failure(
                "UNSUPPORTED_MEDIA_TYPE", "请求内容类型不支持"));
    }

    @ExceptionHandler(HttpMediaTypeNotAcceptableException.class)
    public ResponseEntity<ApiResponse<Void>> handleMediaTypeNotAcceptable(
            HttpMediaTypeNotAcceptableException ex) {

        return ResponseEntity.status(HttpStatus.NOT_ACCEPTABLE)
                .headers(ex.getHeaders())
                .body(ApiResponse.failure(
                        "NOT_ACCEPTABLE", "请求的响应类型不支持"));
    }

    @ExceptionHandler(MissingServletRequestParameterException.class)
    public ResponseEntity<ApiResponse<Void>> handleMissingParameter(
            MissingServletRequestParameterException ex) {

        return ResponseEntity.badRequest()
                .body(ApiResponse.failure(
                        "VALIDATION_ERROR",
                        "缺少必填参数：" + ex.getParameterName()));
    }

    @ExceptionHandler(MissingServletRequestPartException.class)
    public ResponseEntity<ApiResponse<Void>> handleMissingPart(
            MissingServletRequestPartException ex) {

        return ResponseEntity.badRequest()
                .body(ApiResponse.failure(
                        "VALIDATION_ERROR",
                        "缺少必填参数：" + ex.getRequestPartName()));
    }

    // 参数类型不符（如路径 id 传了非数字）：只回参数名，不回显原始值。
    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<ApiResponse<Void>> handleTypeMismatch(
            MethodArgumentTypeMismatchException ex) {

        return ResponseEntity.badRequest()
                .body(ApiResponse.failure(
                        "VALIDATION_ERROR",
                        "参数格式不正确：" + ex.getName()));
    }

    // 缺少必填请求头等绑定失败：400，不回显绑定细节。
    @ExceptionHandler(ServletRequestBindingException.class)
    public ResponseEntity<ApiResponse<Void>> handleBinding(
            ServletRequestBindingException ex) {

        log.warn("Request binding failed: {}",
                ex.getClass().getSimpleName());

        return ResponseEntity.badRequest()
                .body(ApiResponse.failure(
                        "BAD_REQUEST", "请求参数不正确"));
    }

    // 请求体不可读（JSON 格式错误等）：400，不回显解析细节或原文。
    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ApiResponse<Void>> handleNotReadable(
            HttpMessageNotReadableException ex) {

        log.warn("Request body not readable: {}",
                ex.getClass().getSimpleName());

        return ResponseEntity.badRequest()
                .body(ApiResponse.failure(
                        "BAD_REQUEST", "请求内容格式不正确"));
    }

    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<ApiResponse<Void>> handleNoResource(
            NoResourceFoundException ex) {

        return ResponseEntity.status(HttpStatus.NOT_FOUND)
                .body(ApiResponse.failure(
                        "NOT_FOUND", "请求的资源不存在"));
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<ApiResponse<Void>> handleUploadTooLarge(
            MaxUploadSizeExceededException ex) {
        return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE)
                .body(ApiResponse.failure(
                        "IMAGE_FILE_TOO_LARGE", "单张图片不能超过10MB"));
    }

    // 其他 multipart 解析失败（非超限）：400，不回显解析细节。
    @ExceptionHandler(MultipartException.class)
    public ResponseEntity<ApiResponse<Void>> handleMultipart(
            MultipartException ex) {

        log.warn("Multipart request failed: {}",
                ex.getClass().getSimpleName());

        return ResponseEntity.badRequest()
                .body(ApiResponse.failure(
                        "BAD_REQUEST", "文件上传请求不正确"));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiResponse<Void>> handleUnexpected(
            Exception ex) {

        return internalError("Unhandled application exception", ex);
    }

    // 通用 500：保留统一响应体（含 timestamp 追踪字段），只返回通用
    // 文案，完整异常只进服务端日志。
    private ResponseEntity<ApiResponse<Void>> internalError(
            String logMessage, Exception ex) {

        log.error(logMessage, ex);

        return ResponseEntity.internalServerError()
                .body(ApiResponse.failure(
                        "INTERNAL_ERROR", "系统繁忙，请稍后重试"));
    }

    private static String codeForStatus(HttpStatusCode status) {
        return switch (status.value()) {
            case 400 -> "BAD_REQUEST";
            case 401 -> "UNAUTHORIZED";
            case 403 -> "FORBIDDEN";
            case 404 -> "NOT_FOUND";
            case 405 -> "METHOD_NOT_ALLOWED";
            case 406 -> "NOT_ACCEPTABLE";
            case 409 -> "CONFLICT";
            case 413 -> "PAYLOAD_TOO_LARGE";
            case 415 -> "UNSUPPORTED_MEDIA_TYPE";
            case 422 -> "UNPROCESSABLE_ENTITY";
            case 429 -> "TOO_MANY_REQUESTS";
            case 500 -> "INTERNAL_ERROR";
            case 502 -> "BAD_GATEWAY";
            case 503 -> "SERVICE_UNAVAILABLE";
            case 504 -> "GATEWAY_TIMEOUT";
            default -> "HTTP_" + status.value();
        };
    }

    private static String defaultMessage(HttpStatusCode status) {
        return switch (status.value()) {
            case 400 -> "请求参数不正确";
            case 401 -> "请先登录或登录状态已过期";
            case 403 -> "没有执行此操作的权限";
            case 404 -> "请求的资源不存在";
            case 405 -> "请求方法不支持";
            case 406 -> "请求的响应类型不支持";
            case 409 -> "当前状态冲突，请刷新后重试";
            case 413 -> "请求内容过大";
            case 415 -> "请求内容类型不支持";
            case 429 -> "请求过于频繁，请稍后再试";
            case 503 -> "服务暂时不可用，请稍后再试";
            default -> status.is5xxServerError()
                    ? "系统繁忙，请稍后重试"
                    : "请求无法处理";
        };
    }

    // V7-033: validation failures are shown to consumers verbatim, so
    // they must not leak English field names / constraint text. Known
    // fields get a Chinese label; unknown fields fall back to a generic
    // label rather than the raw property name. Already-Chinese custom
    // messages pass through unchanged.
    private static final java.util.Map<String, String> FIELD_LABELS = java.util.Map.ofEntries(
            java.util.Map.entry("recipientName", "收货人"),
            java.util.Map.entry("phone", "联系电话"),
            java.util.Map.entry("province", "省份"),
            java.util.Map.entry("city", "城市"),
            java.util.Map.entry("district", "区县"),
            java.util.Map.entry("detailAddress", "详细地址"),
            java.util.Map.entry("postalCode", "邮政编码"),
            java.util.Map.entry("remark", "备注"),
            java.util.Map.entry("amount", "金额"),
            java.util.Map.entry("displayName", "昵称"),
            java.util.Map.entry("code", "登录凭证"),
            java.util.Map.entry("refreshToken", "登录凭证"),
            java.util.Map.entry("shareCode", "分享链接"),
            java.util.Map.entry("skuId", "商品规格"),
            java.util.Map.entry("addressId", "收货地址"),
            java.util.Map.entry("idempotencyKey", "提交编号"),
            java.util.Map.entry("reason", "原因"),
            java.util.Map.entry("tracking", "退货单号"),
            java.util.Map.entry("carrier", "快递公司"),
            java.util.Map.entry("quantity", "数量"),
            java.util.Map.entry("keyword", "搜索关键词"));

    static String validationMessage(String field, String defaultMessage) {
        String label = FIELD_LABELS.getOrDefault(field == null ? "" : field, "填写内容");
        String detail = translateConstraint(defaultMessage);
        return label + detail;
    }

    private static String translateConstraint(String message) {
        if (message == null || message.isBlank()) return "不正确，请检查后重试";
        if (message.chars().anyMatch(c -> c >= 0x4E00 && c <= 0x9FFF)) {
            return "：" + message;
        }
        String m = message.trim();
        if (m.equals("must not be blank") || m.equals("must not be null")
                || m.equals("must not be empty")) {
            return "不能为空";
        }
        java.util.regex.Matcher size = java.util.regex.Pattern
                .compile("size must be between (\\d+) and (\\d+)").matcher(m);
        if (size.matches()) {
            return "长度须在" + size.group(1) + "至" + size.group(2) + "个字符之间";
        }
        java.util.regex.Matcher digits = java.util.regex.Pattern
                .compile("numeric value out of bounds.*").matcher(m);
        if (digits.matches()) return "超出允许范围";
        if (m.startsWith("must be greater than")) return "必须大于允许的最小值";
        if (m.startsWith("must be less than")) return "必须小于允许的最大值";
        if (m.startsWith("must match")) return "格式不正确";
        if (m.startsWith("must be a well-formed email")) return "邮箱格式不正确";
        return "不正确，请检查后重试";
    }

    private static String lastPathNode(Path path) {
        String last = null;
        for (Path.Node node : path) {
            if (node.getName() != null) last = node.getName();
        }
        return last;
    }
}
