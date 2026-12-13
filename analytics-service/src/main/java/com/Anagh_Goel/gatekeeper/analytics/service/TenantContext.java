package com.Anagh_Goel.gatekeeper.analytics.service;

import com.Anagh_Goel.gatekeeper.analytics.exception.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Component;

@Component
public class TenantContext {

    public Long getOrganizationId() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (!(authentication instanceof JwtAuthenticationToken jwtAuth)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "Tenant identity is missing");
        }

        Object claim = jwtAuth.getToken().getClaim("organizationId");
        if (claim instanceof Number number) {
            return number.longValue();
        }
        throw new ApiException(HttpStatus.FORBIDDEN, "Tenant identity is missing");
    }
}
