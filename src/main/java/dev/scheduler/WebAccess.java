package dev.scheduler;

import jakarta.servlet.DispatcherType;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;

@Configuration(proxyBeanMethods = false)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
class WebAccess {
    @Bean
    SecurityFilterChain webSecurity(HttpSecurity http,
                                      @Value("${app.hosted:false}") boolean hosted) throws Exception {
        if (hosted) {
            http.authorizeHttpRequests(auth -> auth
                    .dispatcherTypeMatchers(DispatcherType.ERROR).permitAll()
                    .requestMatchers("/actuator/health").permitAll()
                    .anyRequest().authenticated())
                .httpBasic(Customizer.withDefaults())
                .csrf(csrf -> csrf.csrfTokenRepository(new CookieCsrfTokenRepository()));
        } else {
            http.authorizeHttpRequests(auth -> auth.anyRequest().permitAll())
                .csrf(AbstractHttpConfigurer::disable);
        }
        return http.build();
    }

    @Bean
    UserDetailsService users(@Value("${app.hosted:false}") boolean hosted,
                             @Value("${app.username:operator}") String username,
                             @Value("${app.password:}") String password) {
        if (!hosted) {
            return new InMemoryUserDetailsManager();
        }
        int passwordBytes = password.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
        if (username.isBlank() || passwordBytes < 16 || passwordBytes > 72) {
            throw new IllegalStateException("Hosted mode requires a username and password of 16–72 UTF-8 bytes");
        }
        return new InMemoryUserDetailsManager(User.withUsername(username)
            .password("{bcrypt}" + new BCryptPasswordEncoder().encode(password)).roles("OPERATOR").build());
    }
}
