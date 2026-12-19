package com.example.topologyagent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class SourceCodeTest {
    static final String CONTROLLER = """
            package com.example.payments;

            /** Simulated bank. */
            @Path("/gateway")
            @IfBuildProfile("gateway")
            public class BankGatewayController {
                @POST
                @Path("/authorize")
                @Consumes(MediaType.APPLICATION_JSON)
                public Response authorize(Map<String, Object> request) {
                    return switch (token) {
                        case "tok_declined" -> decline("CARD_DECLINED");
                        case "tok_fraud" -> decline("FRAUD_SUSPECTED");
                        default -> Response.ok("APPROVED").build();
                    };
                }
            }
            """;
    static final String CLIENT = """
            @RegisterRestClient(configKey = "bank-api")
            @Path("/gateway")
            public interface BankApi {
                @POST
                @Path("/authorize")
                String authorize(Map<String, Object> request);
            }
            """;

    static SourceCode snapshot() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("payment-service/src/main/java/com/example/payments/BankGatewayController.java", CONTROLLER);
        files.put("payment-service/src/main/java/com/example/payments/BankApi.java", CLIENT);
        files.put("payment-service/src/main/java/com/example/payments/a/very/long/folder/name/that/goes/past/one/hundred/characters/Deep.java", "class Deep {}\n");
        files.put("README.md", "line one\nline two\nGATEWAY_TIMEOUT here\n");
        return SourceCode.fromTar(new ByteArrayInputStream(SourceCode.tar(files, "059cc23aabbccdd")));
    }

    @Test
    void stripsTheTopFolderGitHubAdds() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("acme-shop-059cc23/README.md", "hello\n");
        files.put("acme-shop-059cc23/payment-service/src/main/java/A.java", "class A {}\n");
        SourceCode source = SourceCode.fromTar(new ByteArrayInputStream(SourceCode.tar(files, "059cc23aabbccdd")), true);
        assertEquals(2, source.fileCount());
        assertTrue(source.content("README.md").isPresent());
        assertTrue(source.content("payment-service/src/main/java/A.java").isPresent());
        assertEquals("059cc23aabbccdd", source.commit());
    }

    @Test
    void readsFilesLongPathsAndTheCommit() throws Exception {
        SourceCode source = snapshot();
        assertEquals(4, source.fileCount());
        assertEquals("059cc23aabbccdd", source.commit());
        assertTrue(source.content("payment-service/src/main/java/com/example/payments/a/very/long/folder/name/that/goes/past/one/hundred/characters/Deep.java").isPresent());
        assertTrue(source.content("./README.md").isPresent());
    }

    @Test
    void readsNumberedLinesAndSearches() throws Exception {
        SourceCode source = snapshot();
        Map<String, Object> read = source.read("README.md", 2, 3);
        assertEquals("2: line two\n3: GATEWAY_TIMEOUT here\n", read.get("text"));
        assertEquals(3, read.get("totalLines"));
        List<Map<String, Object>> hits = source.search("gateway_timeout", "");
        assertEquals(1, hits.size());
        assertEquals(3, hits.get(0).get("line"));
        assertEquals(2, source.list("payment-service/src/main/java/com/example/payments/B", 10).size());
    }

    @Test
    void refusesPathsOutsideTheRepo() throws Exception {
        SourceCode source = snapshot();
        assertThrows(IllegalArgumentException.class, () -> source.read("../etc/passwd", 1, 0));
        assertThrows(IllegalArgumentException.class, () -> source.read("missing.txt", 1, 0));
    }

    @Test
    void findsServedAndCalledEndpointsAndCaseLabels() throws Exception {
        SourceCode source = snapshot();
        List<Endpoints.Endpoint> endpoints = Endpoints.extract(source, List.of(
                "payment-service/src/main/java/com/example/payments/BankGatewayController.java",
                "payment-service/src/main/java/com/example/payments/BankApi.java"));
        assertEquals(2, endpoints.size());
        Endpoints.Endpoint served = endpoints.get(0);
        assertEquals("POST", served.method());
        assertEquals("/gateway/authorize", served.path());
        assertEquals("authorize", served.javaMethod());
        assertEquals(10, served.line());
        assertTrue(served.serves());
        assertFalse(endpoints.get(1).serves());
        assertEquals(Set.of("tok_declined", "tok_fraud"), Endpoints.caseLabels(source,
                List.of("payment-service/src/main/java/com/example/payments/BankGatewayController.java")));
    }

    @Test
    void catalogCarriesTheCodeMap() throws Exception {
        List<CatalogEntity> entities = CatalogParser.parse("""
                apiVersion: backstage.io/v1alpha1
                kind: Component
                metadata:
                  name: bank-gateway
                  annotations:
                    dt-payments/failure-target: bank
                    dt-payments/build-profile: gateway
                    dt-payments/source: >-
                      payment-service/src/main/java/com/example/payments/BankGatewayController.java,
                      payment-service/src/main/java/com/example/payments/BankApi.java
                """, Set.of("bank"));
        CatalogEntity bank = entities.get(0);
        assertEquals("gateway", bank.buildProfile());
        assertEquals(2, bank.source().size());
        Map<String, Object> map = new CodeTools(snapshot(), null).codeMap(bank);
        assertEquals(List.of("POST /gateway/authorize (BankGatewayController.java:10, authorize)"), map.get("serves"));
        assertEquals(1, ((List<?>) map.get("calls")).size());

        assertThrows(IllegalArgumentException.class, () -> CatalogParser.parse("""
                kind: Component
                metadata:
                  name: x
                  annotations:
                    dt-payments/source: ../secrets.txt
                """, Set.of()));
    }

    @Test
    void theDefaultCatalogsCodeMapPointsAtRealFiles() throws Exception {
        String catalog = new String(getClass().getResourceAsStream("/catalog-info.yaml").readAllBytes());
        java.nio.file.Path repo = java.nio.file.Path.of("..").toAbsolutePath().normalize();
        // Repo files are not in the Docker build, so this runs only in a full checkout.
        org.junit.jupiter.api.Assumptions.assumeTrue(java.nio.file.Files.exists(repo.resolve("payment-service")));
        for (CatalogEntity entity : CatalogParser.parse(catalog, Set.of("process", "system", "bank", "database"))) {
            for (String path : entity.source()) {
                assertTrue(java.nio.file.Files.exists(repo.resolve(path)), entity.name() + " lists a missing file: " + path);
            }
        }
    }
}
