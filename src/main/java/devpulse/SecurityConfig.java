package devpulse;

import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.HttpStatusEntryPoint;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

/**
 * Everything except the webhook requires a signed-in session. The webhook is called by GitHub, which cannot log
 * in, and is protected by its HMAC signature instead.
 */
@Configuration
@EnableWebSecurity
class SecurityConfig {

    @Bean
    SecurityFilterChain filterChain(HttpSecurity http) throws Exception {
        http
            .cors(Customizer.withDefaults())
            // Nothing authenticated changes state (the feed is read-only) and the session cookie is SameSite=Lax,
            // so CSRF tokens are skipped for the three POST endpoints that cannot carry one.
            .csrf(csrf -> csrf.ignoringRequestMatchers("/webhook", "/login", "/logout"))
            .authorizeHttpRequests(auth -> auth
                .requestMatchers(HttpMethod.POST, "/webhook", "/login").permitAll()
                .requestMatchers("/error").permitAll() // otherwise a 500 from the webhook would be turned into a 401
                .anyRequest().authenticated())
            .formLogin(form -> form
                .loginPage("/login")
                .loginProcessingUrl("/login")
                .successHandler((request, response, auth) -> response.setStatus(HttpStatus.NO_CONTENT.value()))
                .failureHandler((request, response, ex) -> response.setStatus(HttpStatus.UNAUTHORIZED.value())))
            .logout(logout -> logout
                .logoutUrl("/logout")
                .logoutSuccessHandler((request, response, auth) -> response.setStatus(HttpStatus.NO_CONTENT.value())))
            // An API should answer 401, not redirect to a login page.
            .exceptionHandling(ex -> ex.authenticationEntryPoint(new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED)));
        return http.build();
    }

    @Bean
    PasswordEncoder passwordEncoder() {
        return PasswordEncoderFactories.createDelegatingPasswordEncoder();
    }

    /** One shared team account. Fails closed: no password, or a short one, and the app does not start. */
    @Bean
    UserDetailsService users(@Value("${devpulse.dashboard-password}") String password, PasswordEncoder encoder) {
        if (password.length() < 12) {
            throw new IllegalStateException("devpulse.dashboard-password must be at least 12 characters");
        }
        return new InMemoryUserDetailsManager(
                User.withUsername("team").password(encoder.encode(password)).roles("USER").build());
    }

    @Bean
    CorsConfigurationSource corsConfigurationSource(
            @Value("${devpulse.allowed-origin:http://localhost:3000}") String origin) {
        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        register(source, origin, List.of("GET"), "/events/**", "/overlaps", "/session");
        register(source, origin, List.of("POST"), "/login", "/logout");
        return source; // the webhook is server-to-server and is deliberately not listed
    }

    private static void register(UrlBasedCorsConfigurationSource source, String origin,
                                 List<String> methods, String... patterns) {
        CorsConfiguration config = new CorsConfiguration();
        config.setAllowedOrigins(List.of(origin)); // an explicit origin is required when credentials are allowed
        config.setAllowedMethods(methods);
        config.setAllowedHeaders(List.of("*"));
        config.setAllowCredentials(true);
        for (String pattern : patterns) source.registerCorsConfiguration(pattern, config);
    }
}
