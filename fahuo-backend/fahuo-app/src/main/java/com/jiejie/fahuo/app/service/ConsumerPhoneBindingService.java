package com.jiejie.fahuo.app.service;

import com.jiejie.fahuo.app.wechat.WechatPhoneNumberClient;
import com.jiejie.fahuo.auth.model.ConsumerPrincipal;
import com.jiejie.fahuo.common.exception.BusinessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

@Service
public class ConsumerPhoneBindingService {
    private final JdbcTemplate jdbc;
    private final WechatPhoneNumberClient wechat;

    public ConsumerPhoneBindingService(JdbcTemplate jdbc, WechatPhoneNumberClient wechat) {
        this.jdbc = jdbc;
        this.wechat = wechat;
    }

    public PhoneBindingResult bindWechatPhone(ConsumerPrincipal principal, String code) {
        if (principal == null) {
            throw BusinessException.unauthorized("CONSUMER_AUTH_REQUIRED", "请先登录");
        }
        if (!StringUtils.hasText(code) || code.length() > 512) {
            throw BusinessException.badRequest("WECHAT_PHONE_CODE_INVALID", "微信手机号授权凭证无效");
        }

        // Exchange the one-time code before writing customer data. The code and
        // full phone number are never logged or returned by this service.
        String phone = wechat.exchange(code.trim());
        if (!StringUtils.hasText(phone) || !phone.matches("\\+?[0-9]{6,20}")) {
            throw BusinessException.badRequest("WECHAT_PHONE_INVALID", "微信未返回有效手机号");
        }

        int updated = jdbc.update("""
                UPDATE customer
                SET phone=?
                WHERE merchant_id=? AND id=? AND status=1 AND auth_version=?
                """, phone, principal.merchantId(), principal.customerId(), principal.authVersion());
        if (updated != 1) {
            throw BusinessException.unauthorized("CUSTOMER_ACCOUNT_DISABLED", "客户账户不可用，请重新登录");
        }
        return new PhoneBindingResult(true, mask(phone));
    }

    private String mask(String phone) {
        String digits = phone.replaceAll("\\D", "");
        if (digits.startsWith("86") && digits.length() == 13) digits = digits.substring(2);\n        if (digits.length() < 7) return "已绑定";
        return digits.substring(0, 3) + "****" + digits.substring(digits.length() - 4);
    }

    public record PhoneBindingResult(boolean phoneBound, String phoneMasked) {}
}
