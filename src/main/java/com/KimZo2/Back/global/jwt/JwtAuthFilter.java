package com.KimZo2.Back.global.jwt;

import com.KimZo2.Back.domain.guest.GuestSessions;
import com.KimZo2.Back.global.exception.CustomException;
import com.KimZo2.Back.global.exception.ErrorCode;
import io.jsonwebtoken.ExpiredJwtException;
import io.jsonwebtoken.MalformedJwtException;
import io.jsonwebtoken.UnsupportedJwtException;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.List;

@Component
@RequiredArgsConstructor
public class JwtAuthFilter extends OncePerRequestFilter {

    private final JwtUtil jwtUtil;
    private final GuestSessions guests;

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {

        if ("OPTIONS".equalsIgnoreCase(request.getMethod())) {
            filterChain.doFilter(request, response);
            return;
        }

        String token = jwtUtil.resolveToken(request);

        try {
            if (token != null) {
                // 토큰 검증
                jwtUtil.validateAccessToken(token);

                // 인증 정보 SecurityContext에 저장
                Authentication authentication = jwtUtil.getAuthenticationFromAccessToken(token);
                SecurityContextHolder.getContext().setAuthentication(authentication);
            } else if (request.getHeader("Authorization") == null && allowsGuestCookie(request)) {
                guests.findPrincipal(request).ifPresent(guest -> SecurityContextHolder.getContext().setAuthentication(
                        new UsernamePasswordAuthenticationToken(guest, null, List.of())));
            }
        } catch (CustomException e) {
            request.setAttribute("exception", e.getErrorCode());
        } catch (SecurityException | MalformedJwtException e) {
            request.setAttribute("exception", ErrorCode.INVALID_TOKEN_SIGNATURE);
        } catch (ExpiredJwtException e) {
            request.setAttribute("exception", ErrorCode.TOKEN_EXPIRED);
        } catch (UnsupportedJwtException e) {
            request.setAttribute("exception", ErrorCode.UNSUPPORTED_TOKEN_ERROR);
        } catch (IllegalArgumentException e) {
            request.setAttribute("exception", ErrorCode.TOKEN_PARSING_FAILED);
        }

        filterChain.doFilter(request, response);
    }

    private static boolean allowsGuestCookie(HttpServletRequest request) {
        String method = request.getMethod();
        String uri = request.getRequestURI();
        if ("GET".equals(method) && "/room".equals(uri)) return true;
        if ("/guest/rooms/invite/preview".equals(uri)) return false;
        return uri != null && (uri.equals("/guest/rooms") || uri.startsWith("/guest/rooms/"));
    }
}
