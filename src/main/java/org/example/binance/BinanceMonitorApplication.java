package org.example.binance;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * 币安带单员操作监控 + HTX 自动跟单服务。
 * <p>
 * 非 web 应用，靠 @Scheduled 的调度线程（非守护线程）保持进程存活。
 * 数据源是币安站内未公开接口，没有 SLA，路径与字段可能随时变动。
 * <p>
 * 配置放在 {@code config/application.yml}（Spring Boot 自动加载，已 gitignore），
 * 也可用 {@code BN_*} / {@code HTX_*} 环境变量覆盖。
 * <p>
 * <b>跟单风险提示：</b>{@code htx.enabled} 与 {@code htx.dry-run} 两道开关都放开后
 * 才会向 HTX 提交真实委托。开仓信号是无条件跟随的，带单员的判断失误会被原样复制到你的账户，
 * 且平仓依赖监控本身不掉线 —— 进程挂掉期间的平仓信号会因超过
 * {@code htx.max-signal-age-ms} 而被跳过，留下裸仓。
 * <p>
 * scanBasePackages 需显式包含 org.example.htx，跟单相关的 Bean 都在那个包下。
 */
@SpringBootApplication(scanBasePackages = {"org.example.binance", "org.example.htx"})
@EnableScheduling
public class BinanceMonitorApplication {

    public static void main(String[] args) {
        SpringApplication.run(BinanceMonitorApplication.class, args);
    }
}
