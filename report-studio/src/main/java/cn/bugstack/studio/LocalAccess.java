package cn.bugstack.studio;

import jakarta.servlet.*;
import jakarta.servlet.http.*;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Set;

/** The desktop workspace is local to this machine, including credential-backed model calls. */
@Component
final class LocalAccess extends OncePerRequestFilter {
    private static boolean matchesOrigin(HttpServletRequest request) {
        String origin = request.getHeader("Origin");
        String expected = request.getScheme() + "://" + request.getHeader("Host");
        if (origin == null || origin.equals(expected)) return true;

        // Some local browser setups strip the port on numeric loopback requests.
        // Require the browser's same-origin signal and the actual listening port.
        return "same-origin".equals(request.getHeader("Sec-Fetch-Site"))
                && "http://127.0.0.1".equals(origin)
                && expected.equals(origin + ":" + request.getLocalPort());
    }

    @Override protected void doFilterInternal(HttpServletRequest request,HttpServletResponse response,FilterChain chain)
            throws ServletException,IOException{
        if(!Set.of("localhost","127.0.0.1","[::1]").contains(request.getServerName())
                || !matchesOrigin(request)
                || "cross-site".equals(request.getHeader("Sec-Fetch-Site")) && request.getRequestURI().startsWith("/v1/")){
            response.sendError(403);return;
        }
        response.setHeader("X-Content-Type-Options","nosniff");
        response.setHeader("Content-Security-Policy","default-src 'self'; style-src 'self' 'unsafe-inline'; img-src 'self' data:; object-src 'none'; base-uri 'self'; frame-ancestors 'self'");
        if(request.getRequestURI().startsWith("/v1/"))response.setHeader("Cache-Control","no-store");
        chain.doFilter(request,response);
    }
}
