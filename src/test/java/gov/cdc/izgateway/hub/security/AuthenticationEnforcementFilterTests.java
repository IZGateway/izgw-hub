package gov.cdc.izgateway.hub.security;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import gov.cdc.izgateway.logging.ClientIpResolver;
import gov.cdc.izgateway.security.UnauthenticatedPrincipal;
import gov.cdc.izgateway.security.service.PrincipalService;
import jakarta.servlet.FilterChain;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class AuthenticationEnforcementFilterTests {

    @Mock private PrincipalService principalService;
    @Mock private HttpServletRequest request;
    @Mock private HttpServletResponse response;
    @Mock private FilterChain filterChain;

    @InjectMocks
    private AuthenticationEnforcementFilter filter;

    @Test
    void unauthenticatedPrincipal_returns401_doesNotContinueChain() throws Exception {
        when(principalService.getPrincipal(request)).thenReturn(new UnauthenticatedPrincipal());

        filter.doFilterInternal(request, response, filterChain);

        verify(response).sendError(HttpServletResponse.SC_UNAUTHORIZED, "Authentication required");
        verifyNoInteractions(filterChain);
    }

    @Test
    void healthEndpoint_isExemptFromAuthCheck() throws Exception {
        when(request.getServletPath()).thenReturn("/rest/health");

        boolean skipped = filter.shouldNotFilter(request);

        assert skipped : "Health check endpoint must bypass auth filter to allow ALB health checks";
    }

    @Test
    void healthyEndpoint_isExemptFromAuthCheck() {
        when(request.getServletPath()).thenReturn("/rest/healthy");

        assert filter.shouldNotFilter(request)
                : "The container health check probes /rest/healthy and must bypass the auth filter";
    }

    /** The exemption is for the two probe paths, not for everything beneath or beside them. */
    @Test
    void otherPathsSharingTheHealthPrefix_areNotExempt() {
        when(request.getServletPath()).thenReturn("/rest/healthReport");

        assert !filter.shouldNotFilter(request)
                : "Only the exact probe paths may skip authentication";
    }

    @Test
    void authenticatedPrincipal_continuesFilterChain() throws Exception {
        ApiKeyPrincipal principal = new ApiKeyPrincipal("ORG", "jti-123", "dns.example.gov", "http://issuer");
        when(principalService.getPrincipal(request)).thenReturn(principal);

        filter.doFilterInternal(request, response, filterChain);

        verify(filterChain).doFilter(request, response);
        verify(response, never()).sendError(anyInt(), anyString());
    }

    /**
     * IGDD-3604: the rejection is logged with the original caller (the rightmost X-Forwarded-For
     * entry, which the ALB appends) as well as the load balancer. RFC 5737 / RFC 1918 addresses.
     */
    @Test
    void unauthenticatedPrincipal_logsWarnWithClientAndLoadBalancer() throws Exception {
        when(principalService.getPrincipal(request)).thenReturn(new UnauthenticatedPrincipal());
        when(request.getMethod()).thenReturn("GET");
        when(request.getRequestURI()).thenReturn("/rest/status/dev");
        when(request.getRemoteAddr()).thenReturn("10.1.2.3");
        when(request.getHeaders(ClientIpResolver.X_FORWARDED_FOR))
            .thenReturn(Collections.enumeration(List.of("198.51.100.66, 203.0.113.10")));

        Logger logger = (Logger) LoggerFactory.getLogger(AuthenticationEnforcementFilter.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            filter.doFilterInternal(request, response, filterChain);
        } finally {
            logger.detachAppender(appender);
        }

        assertEquals(1, appender.list.size());
        ILoggingEvent event = appender.list.get(0);
        assertEquals(Level.WARN, event.getLevel());
        assertEquals("Authentication required for GET /rest/status/dev by unauthenticated user at 203.0.113.10 via 10.1.2.3",
            event.getFormattedMessage());
        verify(response).sendError(HttpServletResponse.SC_UNAUTHORIZED, "Authentication required");
    }

    @Test
    void describeCaller_withoutForwardedFor_isJustThePeer() {
        when(request.getRemoteAddr()).thenReturn("10.1.2.3");
        when(request.getHeaders(ClientIpResolver.X_FORWARDED_FOR)).thenReturn(Collections.emptyEnumeration());

        assertEquals("10.1.2.3", AuthenticationEnforcementFilter.describeCaller(request));
    }
}
