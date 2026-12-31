package com.dorisjobs.config;

import com.dorisjobs.PlatformConfig;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;

@Configuration
class SecurityConfig {
    /** 从外部配置建立共享研发账号，prod 要求至少 12 位密码，不自动生成生产密码。 */
    @Bean UserDetailsService users(PlatformConfig config) {
        String password = config.auth().password();
        if (!config.demo() && (password == null || password.length() < 12))
            throw new IllegalArgumentException("prod 模式必须配置至少 12 位 PLATFORM_PASSWORD");
        return new InMemoryUserDetailsManager(User.withUsername(config.auth().username())
                .password("{noop}" + (password == null || password.isBlank() ? "local-demo-only" : password))
                .roles("DEVELOPER").build());
    }
    /** 配置登录、接口访问与 CSRF 防护；无密码 demo 可免登录，prod 需要认证。 */
    @Bean SecurityFilterChain security(HttpSecurity http, PlatformConfig config) throws Exception {
        http.authorizeHttpRequests(a -> {
            if (config.demo() && (config.auth().password() == null || config.auth().password().isBlank())) a.anyRequest().permitAll();
            else a.requestMatchers("/api/health", "/api/login-csrf", "/login.html").permitAll().anyRequest().authenticated();
        }).httpBasic(b -> b.authenticationEntryPoint((request, response, exception) -> response.sendError(401)))
          .formLogin(f -> f.loginPage("/login.html").loginProcessingUrl("/login")
                  .defaultSuccessUrl("/", true).failureUrl("/login.html?error").permitAll())
          .exceptionHandling(e -> e.authenticationEntryPoint((request, response, exception) -> {
              if (request.getRequestURI().startsWith("/api/")) response.sendError(401);
              else response.sendRedirect(request.getContextPath() + "/login.html");
          }))
          .csrf(c -> c.csrfTokenRepository(CookieCsrfTokenRepository.withHttpOnlyFalse()))
          .headers(h -> h.contentTypeOptions(Customizer.withDefaults()));
        return http.build();
    }
}
