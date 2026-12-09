package vn.medora.api.identity;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration
public class WebConfiguration implements WebMvcConfigurer {
    private final RequestContextInterceptor context;

    public WebConfiguration(RequestContextInterceptor context) { this.context = context; }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(context).addPathPatterns(
            "/api/facilities/**", "/api/admin/facilities/**", "/api/auth/permissions");
    }
}
