package dev.scheduler;

import java.util.Map;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ResponseBody;

@Controller
class Dashboard {
    @GetMapping({"/runs", "/runs/{id:[0-9]+}"})
    String dashboard() {
        return "forward:/index.html";
    }

    @GetMapping("/api/csrf")
    @ResponseBody
    Map<String, String> csrf(HttpServletRequest request) {
        var token = (CsrfToken) request.getAttribute(CsrfToken.class.getName());
        return token == null ? Map.of() : Map.of("headerName", token.getHeaderName(), "token", token.getToken());
    }
}
