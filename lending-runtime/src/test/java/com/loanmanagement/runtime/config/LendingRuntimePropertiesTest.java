package com.loanmanagement.runtime.config;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LendingRuntimePropertiesTest {

    @Test
    void rejectsLocalIssuerInProductionOnNonLoopbackOrigin() {
        LendingRuntimeProperties props = new LendingRuntimeProperties();
        props.setEnvironmentMode("production");
        props.setAuthMode("local-issuer");
        props.setPublicBaseUrl("https://lend.example.com");

        IllegalStateException ex = assertThrows(IllegalStateException.class, props::validateGuardrails);
        assertTrue(ex.getMessage().contains("local-issuer"));
    }

    @Test
    void allowsLocalIssuerInProductionOnLoopbackOrigin() {
        LendingRuntimeProperties props = new LendingRuntimeProperties();
        props.setEnvironmentMode("production");
        props.setAuthMode("local-issuer");
        props.setPublicBaseUrl("http://localhost:18300");

        assertDoesNotThrow(props::validateGuardrails);
    }

    @Test
    void allowsExternalOidcInProductionAndExposesConfiguredProperties() {
        LendingRuntimeProperties props = new LendingRuntimeProperties();
        props.setEnvironmentMode("production");
        props.setAuthMode("external-oidc");
        props.setPublicBaseUrl("https://lend.example.com");
        props.setIssuerUri("https://idp.example.com");
        props.setAudience("lend-api");
        props.setOperatorUsername("ops");
        props.setOperatorPasswordSha256("abc");
        props.setTokenTtlSeconds(900);
        props.setKafkaTopic("lend.custom.v1");
        props.setDryRun(false);

        assertDoesNotThrow(props::validateGuardrails);
        assertEquals("external-oidc", props.getAuthMode());
        assertEquals("https://idp.example.com", props.getIssuerUri());
        assertEquals("lend-api", props.getAudience());
        assertEquals("ops", props.getOperatorUsername());
        assertEquals("abc", props.getOperatorPasswordSha256());
        assertEquals(900, props.getTokenTtlSeconds());
        assertEquals("lend.custom.v1", props.getKafkaTopic());
        assertEquals(false, props.isDryRun());
    }

    @Test
    void resolvesJwksUriForExternalOidcAndRejectsInvalidUri() {
        assertTrue(LendingRuntimeSecurityConfig.resolveJwkSource(null, "https://idp.example.com/.well-known/jwks.json") != null);
        assertTrue(LendingRuntimeSecurityConfig.resolveJwkSource(null, "") != null);
        assertThrows(IllegalArgumentException.class,
                () -> LendingRuntimeSecurityConfig.resolveJwkSource(null, "not-a-valid-uri"));
    }
}
