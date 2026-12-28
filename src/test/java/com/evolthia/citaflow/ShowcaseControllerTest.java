package com.evolthia.citaflow;

import jakarta.servlet.http.Cookie;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.server.ResponseStatusException;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ShowcaseControllerTest {
    private final PlatformController platform = mock(PlatformController.class);
    private final TenantRegistry tenants = mock(TenantRegistry.class);
    private final String origin = "https://citaflow.example.test";

    private MockHttpServletRequest request() {
        var req = new MockHttpServletRequest("POST","/api/v1/showcase/start");
        req.addHeader("Origin",origin);
        req.addHeader("X-CitaFlow-Showcase","1");
        req.setSecure(true);
        return req;
    }

    @Test void disabledUntrustedOrMismatched() {
        var req = request();
        for (var controller : new ShowcaseController[]{
                new ShowcaseController(platform,tenants,false,1,origin,false),
                new ShowcaseController(platform,tenants,true,0,origin,false),
                new ShowcaseController(platform,tenants,true,1,origin,true)}) {
            assertThrows(ResponseStatusException.class,()->controller.start(req,Map.of()));
        }
        var controller = new ShowcaseController(platform,tenants,true,1,origin,false);
        req.setSecure(false);
        assertThrows(ResponseStatusException.class,()->controller.start(req,Map.of()));
        verifyNoInteractions(platform,tenants);
        req.setSecure(true);
        when(platform.company("master-barber",true)).thenReturn(
                new PlatformController.Company(2,"master-barber","Test","America/Bogota","COP","citaflow_tenant_master_barber",true),
                new PlatformController.Company(1,"master-barber","Test","America/Bogota","COP","citaflow_tenant_beta",true));
        assertThrows(ResponseStatusException.class,()->controller.start(req,Map.of()));
        assertThrows(ResponseStatusException.class,()->controller.start(req,Map.of()));
        verifyNoInteractions(tenants);
    }

    @Test @SuppressWarnings("unchecked") void expiredAndTamperedCookieCannotRead() {
        var controller = new ShowcaseController(platform,tenants,true,1,origin,false);
        when(platform.company("master-barber",true)).thenReturn(
                new PlatformController.Company(1,"master-barber","Test","America/Bogota","COP","citaflow_tenant_master_barber",true));
        var req = request();
        var issued = controller.start(req,Map.of()).getHeaders().getFirst("Set-Cookie");
        assertTrue(issued.contains("Secure") && issued.contains("HttpOnly"));
        var sessions = (Map<String,Long>)ReflectionTestUtils.getField(controller,"sessions");
        String key = sessions.keySet().iterator().next();
        req.setCookies(new Cookie(ShowcaseController.COOKIE,key));
        assertNull(controller.start(req,Map.of()).getHeaders().getFirst("Set-Cookie"));
        sessions.put(key,0L);
        assertEquals(401,assertThrows(ResponseStatusException.class,()->controller.snapshot(req)).getStatusCode().value());
        controller.cleanup();
        assertTrue(sessions.isEmpty());
        req.setCookies(new Cookie(ShowcaseController.COOKIE,key+"x"));
        assertThrows(ResponseStatusException.class,()->controller.snapshot(req));
        verifyNoInteractions(tenants);
    }
}
