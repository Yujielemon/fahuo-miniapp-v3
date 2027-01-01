package com.jiejie.fahuo.app.web;

import com.jiejie.fahuo.app.service.AdminAnalyticsService;
import com.jiejie.fahuo.app.service.ConsumerPaymentService;
import com.jiejie.fahuo.app.service.ShareOrderService;
import com.jiejie.fahuo.app.service.SharePaymentService;
import com.jiejie.fahuo.auth.model.ConsumerPrincipal;
import com.jiejie.fahuo.auth.model.StaffPrincipal;
import com.jiejie.fahuo.common.exception.BusinessException;
import jakarta.validation.Validation;
import jakarta.validation.constraints.Pattern;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.MethodParameter;
import org.springframework.mock.web.MockServletContext;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.validation.beanvalidation.LocalValidatorFactoryBean;
import org.springframework.web.HttpMediaTypeNotAcceptableException;
import org.springframework.web.bind.support.WebDataBinderFactory;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.method.support.ModelAndViewContainer;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartException;
import org.springframework.web.multipart.support.MissingServletRequestPartException;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.util.List;

import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * P0-1：预期 HTTP 状态不得被宽泛 Exception 兜底转成 500。
 *
 * <p>走实际控制器（ConsumerPaymentController / ConsumerShareController /
 * AdminAnalyticsController）+ 全局异常映射的真实 MVC 调用，断言状态码与
 * 统一响应体（code/message/data/timestamp）一致。修复前
 * ResponseStatusException 的 400/401/403/404/409/503、参数类型不符、
 * 405、415、请求体不可读等均返回 500 INTERNAL_ERROR。
 *
 * <p>v2 复核：方法入参校验失败是客户端输入错误（400/VALIDATION_ERROR），
 * 返回值校验失败是服务端错误（500/INTERNAL_ERROR 通用文案，不回显校验
 * 详情）；ResponseStatusException 只有已知的面向用户业务文案可透传，
 * 来源不明的 reason 回落安全默认文案，必要响应头仍保留。</p>
 */
class GlobalExceptionHandlerTest {

    private ConsumerPaymentService payments;
    private SharePaymentService sharePayments;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        payments = mock(ConsumerPaymentService.class);
        ShareOrderService share = mock(ShareOrderService.class);
        sharePayments = mock(SharePaymentService.class);
        AdminAnalyticsService analytics = mock(AdminAnalyticsService.class);
        LocalValidatorFactoryBean validator = new LocalValidatorFactoryBean();
        validator.afterPropertiesSet();
        mvc = MockMvcBuilders.standaloneSetup(
                        new ConsumerPaymentController(payments),
                        new ConsumerShareController(share, sharePayments),
                        new AdminAnalyticsController(analytics),
                        new CheckedExceptionController())
                .setControllerAdvice(new GlobalExceptionHandler())
                .setCustomArgumentResolvers(principalResolver())
                .setValidator(validator)
                .build();
    }

    private static HandlerMethodArgumentResolver principalResolver() {
        return new HandlerMethodArgumentResolver() {
            @Override
            public boolean supportsParameter(MethodParameter parameter) {
                return parameter.getParameterType() == ConsumerPrincipal.class
                        || parameter.getParameterType() == StaffPrincipal.class;
            }

            @Override
            public Object resolveArgument(MethodParameter parameter,
                                          ModelAndViewContainer container,
                                          NativeWebRequest request,
                                          WebDataBinderFactory factory) {
                if (parameter.getParameterType() == StaffPrincipal.class) {
                    return new StaffPrincipal(1L, 1L, "staff", "staff",
                            List.of(), List.of());
                }
                return new ConsumerPrincipal(1L, 1L, "consumer");
            }
        };
    }

    private ResultActions expect(MockHttpServletRequestBuilder request,
                                 int status, String code) throws Exception {
        return expect(mvc, request, status, code);
    }

    private ResultActions expect(MockMvc mockMvc,
                                 MockHttpServletRequestBuilder request,
                                 int status, String code) throws Exception {
        return mockMvc.perform(request)
                .andExpect(status().is(status))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.code").value(code))
                .andExpect(jsonPath("$.data").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.timestamp").exists());
    }

    // ---- ResponseStatusException：实际业务入口 ----

    @Test
    void responseStatus404FromActualPaymentEntryKeepsStatusAndBody()
            throws Exception {
        when(payments.startWechatPayment(any(), anyString()))
                .thenThrow(new ResponseStatusException(
                        HttpStatus.NOT_FOUND, "订单不存在"));

        expect(post("/api/v1/consumer/orders/NOPE123/payments/wechat"),
                404, "NOT_FOUND")
                .andExpect(jsonPath("$.message").value("订单不存在"));
    }

    @Test
    void responseStatus409FromActualPaymentEntryKeepsStatusAndBody()
            throws Exception {
        when(payments.getPaymentStatus(any(), anyString()))
                .thenThrow(new ResponseStatusException(
                        HttpStatus.CONFLICT, "订单状态已变化，请刷新后重试"));

        expect(get("/api/v1/consumer/orders/NOPE123/payment-status"),
                409, "CONFLICT")
                .andExpect(jsonPath("$.message").value("订单状态已变化，请刷新后重试"));
    }

    @Test
    void responseStatus404FromActualShareEntryKeepsStatusAndBody()
            throws Exception {
        when(sharePayments.mockPaySuccess(any(), anyLong()))
                .thenThrow(new ResponseStatusException(
                        HttpStatus.NOT_FOUND, "模拟支付未开启"));

        expect(post("/api/v1/consumer/share-orders/9/payments/mock-success"),
                404, "NOT_FOUND")
                .andExpect(jsonPath("$.message").value("模拟支付未开启"));
    }

    @Test
    void responseStatus400401403503KeepStatusCodeAndReason() throws Exception {
        Object[][] cases = {
                {HttpStatus.BAD_REQUEST, "BAD_REQUEST", "微信支付金额或币种信息无效"},
                {HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "请先微信登录"},
                {HttpStatus.FORBIDDEN, "FORBIDDEN", "当前客户账户不可用"},
                {HttpStatus.SERVICE_UNAVAILABLE, "SERVICE_UNAVAILABLE", "新支付已暂停，请稍后再试"},
        };
        for (Object[] c : cases) {
            reset(payments);
            when(payments.getPaymentStatus(any(), anyString()))
                    .thenThrow(new ResponseStatusException(
                            (HttpStatus) c[0], (String) c[2]));
            expect(get("/api/v1/consumer/orders/X1/payment-status"),
                    ((HttpStatus) c[0]).value(), (String) c[1])
                    .andExpect(jsonPath("$.message").value(c[2]));
        }
    }

    @Test
    void responseStatusHeadersArePreserved() throws Exception {
        ResponseStatusException unavailable = new ResponseStatusException(
                HttpStatus.SERVICE_UNAVAILABLE, "新支付已暂停，请稍后再试") {
            @Override
            public HttpHeaders getHeaders() {
                HttpHeaders headers = new HttpHeaders();
                headers.set(HttpHeaders.RETRY_AFTER, "30");
                return headers;
            }
        };
        when(payments.getPaymentStatus(any(), anyString()))
                .thenThrow(unavailable);

        expect(get("/api/v1/consumer/orders/X1/payment-status"),
                503, "SERVICE_UNAVAILABLE")
                .andExpect(header().string(HttpHeaders.RETRY_AFTER, "30"));
    }

    @Test
    void responseStatus500ReasonIsNotLeaked() throws Exception {
        when(payments.getPaymentStatus(any(), anyString()))
                .thenThrow(new ResponseStatusException(
                        HttpStatus.INTERNAL_SERVER_ERROR,
                        "SELECT secret FROM t"));

        expect(get("/api/v1/consumer/orders/X1/payment-status"),
                500, "INTERNAL_ERROR")
                .andExpect(jsonPath("$.message").value("系统繁忙，请稍后重试"))
                .andExpect(content().string(not(containsString("secret"))));
    }

    // ---- 既有契约保持不变 ----

    @Test
    void businessExceptionContractUnchanged() throws Exception {
        when(payments.getPaymentStatus(any(), anyString()))
                .thenThrow(BusinessException.conflict(
                        "SHARE_ORDER_STATE", "当前状态不需要付款"));

        expect(get("/api/v1/consumer/orders/X1/payment-status"),
                409, "SHARE_ORDER_STATE")
                .andExpect(jsonPath("$.message").value("当前状态不需要付款"));
    }

    @Test
    void bodyValidationContractUnchanged() throws Exception {
        expect(post("/api/v1/consumer/share-orders")
                        .contentType(MediaType.APPLICATION_JSON).content("{}"),
                400, "VALIDATION_ERROR")
                .andExpect(jsonPath("$.message", containsString("不能为空")))
                .andExpect(jsonPath("$.message", not(containsString("must not be blank"))));
    }

    @Test
    void accessDeniedContractUnchangedAndDetailHidden() throws Exception {
        when(payments.getPaymentStatus(any(), anyString()))
                .thenThrow(new AccessDeniedException("denied-secret-detail"));

        expect(get("/api/v1/consumer/orders/X1/payment-status"),
                403, "FORBIDDEN")
                .andExpect(jsonPath("$.message").value("没有执行此操作的权限"))
                .andExpect(content().string(not(containsString("secret"))));
    }

    @Test
    void authenticationFailureIs401WithUnifiedBody() throws Exception {
        when(payments.getPaymentStatus(any(), anyString()))
                .thenThrow(new BadCredentialsException("bad-secret-credential"));

        expect(get("/api/v1/consumer/orders/X1/payment-status"),
                401, "UNAUTHORIZED")
                .andExpect(jsonPath("$.message").value("请先登录或登录状态已过期"))
                .andExpect(content().string(not(containsString("secret"))));
    }

    @Test
    void uploadTooLargeContractUnchanged() throws Exception {
        when(payments.getPaymentStatus(any(), anyString()))
                .thenThrow(new MaxUploadSizeExceededException(10L * 1024 * 1024));

        expect(get("/api/v1/consumer/orders/X1/payment-status"),
                413, "IMAGE_FILE_TOO_LARGE")
                .andExpect(jsonPath("$.message").value("单张图片不能超过10MB"));
    }

    @Test
    void unknownExceptionStays500WithoutLeakingDetail() throws Exception {
        when(payments.getPaymentStatus(any(), anyString()))
                .thenThrow(new IllegalStateException(
                        "SELECT secret FROM t WHERE token='abc'"));

        expect(get("/api/v1/consumer/orders/X1/payment-status"),
                500, "INTERNAL_ERROR")
                .andExpect(jsonPath("$.message").value("系统繁忙，请稍后重试"))
                .andExpect(content().string(not(containsString("secret"))))
                .andExpect(content().string(not(containsString("IllegalState"))));
    }

    // ---- Spring MVC 标准客户端错误 ----

    @Test
    void pathVariableTypeMismatchIs400Not500() throws Exception {
        expect(get("/api/v1/consumer/share-orders/abc"),
                400, "VALIDATION_ERROR")
                .andExpect(jsonPath("$.message").value("参数格式不正确：id"))
                .andExpect(content().string(not(containsString("abc"))));
    }

    @Test
    void missingRequiredParameterIs400Not500() throws Exception {
        expect(get("/api/v1/admin/analytics/dashboard"),
                400, "VALIDATION_ERROR")
                .andExpect(jsonPath("$.message").value("缺少必填参数：from"));
    }

    @Test
    void missingRequestPartIs400Not500() throws Exception {
        expect(get("/test-p01/missing-part"),
                400, "VALIDATION_ERROR")
                .andExpect(jsonPath("$.message").value("缺少必填参数：file"));
    }

    @Test
    void methodNotAllowedIs405WithAllowHeader() throws Exception {
        expect(delete("/api/v1/consumer/orders/X1/payment-status"),
                405, "METHOD_NOT_ALLOWED")
                .andExpect(header().string(HttpHeaders.ALLOW,
                        containsString("GET")));
    }

    @Test
    void unsupportedMediaTypeIs415WithAcceptHeader() throws Exception {
        expect(post("/api/v1/consumer/share-orders")
                        .contentType(MediaType.TEXT_PLAIN).content("x"),
                415, "UNSUPPORTED_MEDIA_TYPE")
                .andExpect(header().string(HttpHeaders.ACCEPT,
                        containsString("application/json")));
    }

    @Test
    void notAcceptableIs406Not500() throws Exception {
        expect(get("/test-p01/not-acceptable"),
                406, "NOT_ACCEPTABLE");
    }

    @Test
    void malformedJsonIs400WithoutParserDetail() throws Exception {
        expect(post("/api/v1/consumer/share-orders")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"shareCode\": secret-token"),
                400, "BAD_REQUEST")
                .andExpect(jsonPath("$.message").value("请求内容格式不正确"))
                .andExpect(content().string(not(containsString("secret"))));
    }

    @Test
    void noResourceIs404WithoutEchoingPath() throws Exception {
        expect(get("/test-p01/no-resource"),
                404, "NOT_FOUND")
                .andExpect(content().string(not(containsString("secret"))));
    }

    @Test
    void multipartFailureIs400Not500() throws Exception {
        when(payments.getPaymentStatus(any(), anyString()))
                .thenThrow(new MultipartException("parse secret detail"));

        expect(get("/api/v1/consumer/orders/X1/payment-status"),
                400, "BAD_REQUEST")
                .andExpect(content().string(not(containsString("secret"))));
    }

    record CodeForm(@Pattern(regexp = "^[A-Za-z0-9]{12}$") String code) {
    }

    @Test
    void constraintViolationIs400ValidationError() throws Exception {
        var violations = Validation.buildDefaultValidatorFactory()
                .getValidator().validate(new CodeForm("bad!"));
        when(payments.getPaymentStatus(any(), anyString()))
                .thenThrow(new jakarta.validation.ConstraintViolationException(
                        violations));

        expect(get("/api/v1/consumer/orders/X1/payment-status"),
                400, "VALIDATION_ERROR")
                .andExpect(jsonPath("$.message", containsString("格式不正确")))
                .andExpect(content().string(not(containsString("bad!"))));
    }



    // @Validated 生产控制器走 AOP 方法校验，返回值违规以
    // ConstraintViolationException 抛出，同样是服务端错误。
    @Test
    void constraintViolationOnReturnValueIs500WithoutLeakingDetail()
            throws Exception {
        var violations = Validation.buildDefaultValidatorFactory()
                .getValidator().forExecutables().validateReturnValue(
                        new MethodValidationController(),
                        MethodValidationController.class
                                .getDeclaredMethod("validatedReturn"),
                        "not-valid-secret");
        when(payments.getPaymentStatus(any(), anyString()))
                .thenThrow(new jakarta.validation.ConstraintViolationException(
                        violations));

        expect(get("/api/v1/consumer/orders/X1/payment-status"),
                500, "INTERNAL_ERROR")
                .andExpect(jsonPath("$.message").value("系统繁忙，请稍后重试"))
                .andExpect(content().string(not(containsString("secret"))))
                .andExpect(content().string(not(containsString("返回值约束"))));
    }

    // ---- 方法校验：输入错误 400 vs 返回值错误 500 ----

    @Test
    void methodParameterValidationIs400ValidationError() throws Exception {
        expect(methodValidationMvc(),
                get("/test-p01/validated-input").param("code", "bad-secret"),
                400, "VALIDATION_ERROR")
                .andExpect(jsonPath("$.message", containsString("code")))
                .andExpect(content().string(not(containsString("bad-secret"))))
                .andExpect(result -> {
                    HandlerMethodValidationException ex = assertInstanceOf(
                            HandlerMethodValidationException.class,
                            result.getResolvedException());
                    assertFalse(ex.isForReturnValue());
                });
    }

    @Test
    void methodReturnValueValidationIs500WithoutLeakingDetail()
            throws Exception {
        expect(methodValidationMvc(), get("/test-p01/validated-return"),
                500, "INTERNAL_ERROR")
                .andExpect(jsonPath("$.message").value("系统繁忙，请稍后重试"))
                .andExpect(content().string(not(containsString("secret"))))
                .andExpect(content().string(not(containsString("返回值约束"))))
                .andExpect(result -> {
                    HandlerMethodValidationException ex = assertInstanceOf(
                            HandlerMethodValidationException.class,
                            result.getResolvedException());
                    assertTrue(ex.isForReturnValue());
                });
    }

    // ---- ResponseStatusException reason 透传边界 ----

    @Test
    void unknownReasonOn4xxIsSanitizedButHeadersPreserved() throws Exception {
        ResponseStatusException conflict = new ResponseStatusException(
                HttpStatus.CONFLICT,
                "SELECT secret_token FROM sys_user WHERE id=1") {
            @Override
            public HttpHeaders getHeaders() {
                HttpHeaders headers = new HttpHeaders();
                headers.set(HttpHeaders.ALLOW, "GET");
                return headers;
            }
        };
        when(payments.getPaymentStatus(any(), anyString()))
                .thenThrow(conflict);

        expect(get("/api/v1/consumer/orders/X1/payment-status"),
                409, "CONFLICT")
                .andExpect(jsonPath("$.message")
                        .value("当前状态冲突，请刷新后重试"))
                .andExpect(header().string(HttpHeaders.ALLOW, "GET"))
                .andExpect(content().string(not(containsString("secret"))))
                .andExpect(content().string(not(containsString("SELECT"))));
    }

    @Test
    void unknownReasonOn503IsSanitizedButRetryAfterPreserved()
            throws Exception {
        ResponseStatusException unavailable = new ResponseStatusException(
                HttpStatus.SERVICE_UNAVAILABLE,
                "upstream jdbc secret detail at 10.0.0.9:3306") {
            @Override
            public HttpHeaders getHeaders() {
                HttpHeaders headers = new HttpHeaders();
                headers.set(HttpHeaders.RETRY_AFTER, "45");
                return headers;
            }
        };
        when(payments.getPaymentStatus(any(), anyString()))
                .thenThrow(unavailable);

        expect(get("/api/v1/consumer/orders/X1/payment-status"),
                503, "SERVICE_UNAVAILABLE")
                .andExpect(jsonPath("$.message")
                        .value("服务暂时不可用，请稍后再试"))
                .andExpect(header().string(HttpHeaders.RETRY_AFTER, "45"))
                .andExpect(content().string(not(containsString("secret"))))
                .andExpect(content().string(not(containsString("jdbc"))));
    }

    @Test
    void unknownReasonOnOther4xxFallsBackToSafeDefaults() throws Exception {
        Object[][] cases = {
                {HttpStatus.BAD_REQUEST, "BAD_REQUEST", "请求参数不正确"},
                {HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "请先登录或登录状态已过期"},
                {HttpStatus.FORBIDDEN, "FORBIDDEN", "没有执行此操作的权限"},
                {HttpStatus.NOT_FOUND, "NOT_FOUND", "请求的资源不存在"},
        };
        for (Object[] c : cases) {
            reset(payments);
            when(payments.getPaymentStatus(any(), anyString()))
                    .thenThrow(new ResponseStatusException(
                            (HttpStatus) c[0], "internal secret detail"));
            expect(get("/api/v1/consumer/orders/X1/payment-status"),
                    ((HttpStatus) c[0]).value(), (String) c[1])
                    .andExpect(jsonPath("$.message").value(c[2]))
                    .andExpect(content().string(
                            not(containsString("secret"))));
        }
    }

    @Test
    void knownBusinessReasonOn503StillPassesThrough() throws Exception {
        when(payments.getPaymentStatus(any(), anyString()))
                .thenThrow(new ResponseStatusException(
                        HttpStatus.SERVICE_UNAVAILABLE,
                        "支付服务不可用，无法查单结算"));

        expect(get("/api/v1/consumer/orders/X1/payment-status"),
                503, "SERVICE_UNAVAILABLE")
                .andExpect(jsonPath("$.message")
                        .value("支付服务不可用，无法查单结算"));
    }

    /** Checked MVC exceptions cannot be stubbed on service mocks. */
    @org.springframework.web.bind.annotation.RestController
    static class CheckedExceptionController {
        @org.springframework.web.bind.annotation.GetMapping("/test-p01/missing-part")
        String missingPart() throws MissingServletRequestPartException {
            throw new MissingServletRequestPartException("file");
        }

        @org.springframework.web.bind.annotation.GetMapping("/test-p01/not-acceptable")
        String notAcceptable() throws HttpMediaTypeNotAcceptableException {
            throw new HttpMediaTypeNotAcceptableException(
                    List.of(MediaType.APPLICATION_JSON));
        }

        @org.springframework.web.bind.annotation.GetMapping("/test-p01/no-resource")
        String noResource() throws NoResourceFoundException {
            throw new NoResourceFoundException(
                    org.springframework.http.HttpMethod.GET,
                    "/secret-path", "secret-path");
        }
    }


    /**
     * standaloneSetup does not wire MVC method validation, so these two
     * cases use a real @EnableWebMvc context (same
     * WebMvcConfigurationSupport path as production Boot MVC) with the
     * validator supplied through WebMvcConfigurer#getValidator.
     */
    private MockMvc methodValidationMvc() {
        AnnotationConfigWebApplicationContext context =
                new AnnotationConfigWebApplicationContext();
        context.setServletContext(new MockServletContext());
        context.register(MethodValidationMvcConfig.class);
        context.refresh();
        return MockMvcBuilders.webAppContextSetup(context).build();
    }

    @Configuration
    @EnableWebMvc
    static class MethodValidationMvcConfig implements WebMvcConfigurer {
        @Bean
        MethodValidationController methodValidationController() {
            return new MethodValidationController();
        }

        @Bean
        GlobalExceptionHandler globalExceptionHandler() {
            return new GlobalExceptionHandler();
        }

        @Override
        public org.springframework.validation.Validator getValidator() {
            return new LocalValidatorFactoryBean();
        }
    }

    /**
     * Triggers real HandlerMethodValidationException for input/return.
     * Deliberately not @Validated: with @Validated, Spring MVC disables
     * its integrated method validation in favour of the AOP
     * MethodValidationPostProcessor (ConstraintViolationException);
     * without it, constraint annotations are validated by MVC itself
     * and reported as HandlerMethodValidationException.
     */
    @RestController
    static class MethodValidationController {
        @GetMapping("/test-p01/validated-input")
        String validatedInput(
                @RequestParam("code")
                @Pattern(regexp = "^[A-Z]{3}$", message = "code格式不正确")
                String code) {
            return code;
        }

        @GetMapping("/test-p01/validated-return")
        @Pattern(regexp = "^[A-Z]{3}$", message = "内部返回值约束-secret-detail")
        String validatedReturn() {
            return "not-valid-secret";
        }
    }
}
