package com.example.demo;

import dev.aikido.agent_api.SetUser;
import jakarta.servlet.*;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.io.IOException;

import static dev.aikido.agent_api.SetUser.setUser;

@Component
@Order(0)
public class SetUserFilter implements Filter {

    @Override
    public void doFilter(
            ServletRequest request,
            ServletResponse response,
            FilterChain chain) throws IOException, ServletException {
        String id = ((HttpServletRequest) request).getHeader("user");
        if (id != null) {
            // Useful for end2end tests:
            setUser(new SetUser.UserObject(id, "John Doe"));
        }
        chain.doFilter(request, response);
    }
}
