package com.jiejie.fahuo.app.config;

import jakarta.annotation.PostConstruct;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * P0-7 启动保护：生产入口误用开发配置时在启动期直接失败，而不是
 * 静默带着开发功能对外服务。
 *
 * <ul>
 *   <li>生产专用入口（systemd ExecStart / Docker command 给 jar 追加
 *       {@code --fahuo.production-entry=true}）生效时，最终激活 profile
 *       必须包含 prod 且不包含 dev，否则终止启动。这一条是必需的：
 *       systemd 中 EnvironmentFile 里的同名变量优先于 unit 的
 *       {@code Environment=SPRING_PROFILES_ACTIVE=prod}（见 systemd.exec），
 *       env 文件沿用 .env.example 的 dev 值时最终只激活 dev，单靠 unit
 *       默认值和 prod/dev 冲突检查都拦不住。仓库当前只有 dev/prod 两个
 *       profile 配置、无辅助 profile；prod 与非 dev 辅助 profile 并存
 *       不拦截，避免误伤将来新增的辅助 profile。</li>
 *   <li>prod 与 dev 同时激活（如 SPRING_PROFILES_ACTIVE=prod,dev）直接失败，
 *       不依赖生产入口标记。</li>
 *   <li>分享单模拟支付（fahuo.share.mock-payment-enabled）只允许在纯 dev
 *       环境开启，即激活 profile 恰好只有 dev。prod、dev+staging、未知
 *       profile 或无 profile 时开启都会失败——测试环境需要模拟支付时
 *       必须显式设置 SPRING_PROFILES_ACTIVE=dev。</li>
 * </ul>
 *
 * 本地/CI 不设置 profile 时 application.yml 仍默认 dev，不受影响；
 * bootstrap 首次初始化、微信支付/快递等开关不在本保护范围内。
 * 校验只读取 profile 与布尔开关，不读取或输出任何凭证。
 */
@Component
public class ProductionConfigGuard {
    static final String PRODUCTION_ENTRY_PROPERTY = "fahuo.production-entry";

    private final Environment environment;

    public ProductionConfigGuard(Environment environment) {
        this.environment = environment;
    }

    @PostConstruct
    public void validate() {
        List<String> active = List.of(environment.getActiveProfiles());
        boolean prod = active.contains("prod");
        boolean dev = active.contains("dev");
        if (prod && dev) {
            throw new IllegalStateException(
                    "SPRING_PROFILES_ACTIVE 同时包含 prod 与 dev，拒绝启动："
                            + "生产环境只能使用 prod，开发/测试环境只能使用 dev");
        }
        boolean productionEntry = environment.getProperty(
                PRODUCTION_ENTRY_PROPERTY, Boolean.class, false);
        if (productionEntry && (!prod || dev)) {
            throw new IllegalStateException(
                    "生产入口（--fahuo.production-entry=true）要求最终激活 profile "
                            + "包含 prod 且不包含 dev，当前激活 profile=" + active
                            + "，拒绝启动：请检查 env 文件中 SPRING_PROFILES_ACTIVE "
                            + "是否为 prod（EnvironmentFile 同名变量会覆盖 unit 的 "
                            + "Environment=SPRING_PROFILES_ACTIVE=prod）");
        }
        boolean mockPayment = environment.getProperty(
                "fahuo.share.mock-payment-enabled", Boolean.class, false);
        if (mockPayment && !active.equals(List.of("dev"))) {
            throw new IllegalStateException(
                    "fahuo.share.mock-payment-enabled=true 只允许在纯 dev 环境"
                            + "（激活 profile 恰好只有 dev）开启，当前激活 profile="
                            + active + "，拒绝启动：生产环境请关闭模拟支付，"
                            + "测试环境请显式设置 SPRING_PROFILES_ACTIVE=dev");
        }
    }
}
