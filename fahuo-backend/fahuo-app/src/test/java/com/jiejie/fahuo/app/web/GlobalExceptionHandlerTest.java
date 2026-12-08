package com.jiejie.fahuo.app.web;

import jakarta.validation.ConstraintViolationException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import org.junit.jupiter.api.Test;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.validation.annotation.Validated;
import org.springframework.validation.beanvalidation.LocalValidatorFactoryBean;
import org.springframework.validation.beanvalidation.MethodValidationInterceptor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.Set;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class GlobalExceptionHandlerTest {

    private MockMvc createMockMvc() {
        LocalValidatorFactoryBean validator = new LocalValidatorFactoryBean();
        validator.afterPropertiesSet();

        ProxyFactory proxyFactory = new ProxyFactory(new ProbeController());
        proxyFactory.setProxyTargetClass(true);
        proxyFactory.addAdvice(new MethodValidationInterceptor((jakarta.validation.Validator) validator));
        Object validatedController = proxyFactory.getProxy();

        return MockMvcBuilders.standaloneSetup(validatedController)
                .setControllerAdvice(new GlobalExceptionHandler())
                .setValidator(validator)
                .build();
    }

    @Test
    void responseStatusExceptionReturnsUnifiedApiResponse() throws Exception {
        MockMvc mockMvc = createMockMvc();
        mockMvc.perform(get("/probe/status-error").accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("HTTP_404"))
                .andExpect(jsonPath("$.message").value("订单不存在"));
    }

    @Test
    void duplicateKeyExceptionMapsToConflict409() throws Exception {
        MockMvc mockMvc = createMockMvc();
        mockMvc.perform(get("/probe/duplicate").accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CONFLICT"));
    }

    @Test
    void constraintViolationAndMissingParamMapTo400ValidationError() throws Exception {
        MockMvc mockMvc = createMockMvc();
        mockMvc.perform(get("/probe/constraint").accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));

        mockMvc.perform(get("/probe/param").accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
    }

    @Test
    void methodValidationFailureAndBadJsonMapTo400ValidationError() throws Exception {
        MockMvc mockMvc = createMockMvc();
        mockMvc.perform(get("/probe/validated-param").param("size", "999").accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));

        mockMvc.perform(post("/probe/body")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));

        mockMvc.perform(post("/probe/body")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{invalid-json"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
    }

    @RestController
    @Validated
    static class ProbeController {
        @GetMapping("/probe/status-error")
        String statusError() {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "订单不存在");
        }

        @GetMapping("/probe/duplicate")
        String duplicate() {
            throw new DuplicateKeyException("Duplicate entry");
        }

        @GetMapping("/probe/constraint")
        String constraint() {
            throw new ConstraintViolationException("参数不合法", Set.of());
        }

        @GetMapping("/probe/param")
        String param(@RequestParam("requiredParam") int requiredParam) {
            return Integer.toString(requiredParam);
        }

        @GetMapping("/probe/validated-param")
        String validatedParam(@RequestParam("size") @Min(1) @Max(100) int size) {
            return Integer.toString(size);
        }

        @PostMapping("/probe/body")
        String body(@Valid @RequestBody ProbeBody body) {
            return body.name();
        }
    }

    record ProbeBody(@NotBlank String name) {}
}
