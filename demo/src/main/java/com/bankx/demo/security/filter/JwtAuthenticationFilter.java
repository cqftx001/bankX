package com.bankx.demo.security.filter;

import com.bankx.demo.common.constant.SuperConstant;
import com.bankx.demo.common.enums.ErrorCode;
import com.bankx.demo.common.utils.JwtUtils;
import com.bankx.demo.security.model.CustomUserDetails;
import com.bankx.demo.security.service.TokenRevocationService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.authentication.WebAuthenticationDetailsSource;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.time.LocalDateTime;
import java.util.*;

@Slf4j
@Component
@RequiredArgsConstructor
public class JwtAuthenticationFilter extends OncePerRequestFilter {

    private final JwtUtils jwtUtil;
    private final StringRedisTemplate redisTemplate;
    private final TokenRevocationService tokenRevocationService;


    @Override
    protected void doFilterInternal(@NonNull HttpServletRequest request,
                                    @NonNull HttpServletResponse response,
                                    @NonNull FilterChain filterChain)
            throws ServletException, IOException {

        String token = jwtUtil.extractToken(request);

        if(token != null && jwtUtil.isValid(token)){
            // blacklist check (single token, set on logout / email change)
            String blackListKey = SuperConstant.REDIS_BLACKLIST_PREFIX + token;
            if (Boolean.TRUE.equals(redisTemplate.hasKey(blackListKey))) {
                log.warn("Blacklisted token used, uri={}", request.getRequestURI());
                writeUnauthorized(request, response, "Token has been invalidated, please login again");
                return;
            }

            // per-user revocation check (all tokens issued before a freeze / role change)
            if (tokenRevocationService.isRevoked(jwtUtil.extractUserId(token), jwtUtil.extractIssuedAt(token))) {
                log.warn("Revoked token used, uri={}", request.getRequestURI());
                writeUnauthorized(request, response, "Session revoked, please login again");
                return;
            }

            try {
                // Build principal and authorities from token claims - no DB calls
                UUID userId = jwtUtil.extractUserId(token);
                String email = jwtUtil.extractEmail(token);
                String roleString = jwtUtil.extractRoles(token);
                // extract authorization
                List<SimpleGrantedAuthority> authorities = parseAuthorities(roleString);

                CustomUserDetails userDetails = new CustomUserDetails(userId, email, null, true,  authorities);
                UsernamePasswordAuthenticationToken authentication = new UsernamePasswordAuthenticationToken(userDetails, null, authorities);
                authentication.setDetails(new WebAuthenticationDetailsSource().buildDetails(request));

                SecurityContextHolder.getContext().setAuthentication(authentication);

                log.debug("JWT authenticated: userId={}, email={}, roles={}", userId, email, roleString);
            } catch (Exception e){
                // don't leak exception details in logs, just log that authentication failed
                log.warn("Failed to set authentication from JWT: {}", e.getMessage());
                SecurityContextHolder.clearContext();
            }
        }
        filterChain.doFilter(request, response);
    }

    // —— helper ————————————————————————————————————————————————
    private void writeUnauthorized(HttpServletRequest request, HttpServletResponse response, String message)
            throws IOException {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", ErrorCode.UNAUTHORIZED.getCode());
        body.put("message", message);
        body.put("data", null);
        body.put("timestamp", LocalDateTime.now().toString());
        body.put("requestId", JwtUtils.resolveRequestId(request));

        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setContentType("application/json;charset=UTF-8");
        new ObjectMapper()
                .registerModule(new JavaTimeModule())
                .writeValue(response.getOutputStream(), body);
    }

    private List<SimpleGrantedAuthority> parseAuthorities(String roleString){
        if(!StringUtils.hasText(roleString)) return List.of();

        return Arrays.stream(roleString.split( ","))
                .map(String::trim)
                .filter(StringUtils::hasText)
                .map(SimpleGrantedAuthority::new)
                .toList();
    }
}
