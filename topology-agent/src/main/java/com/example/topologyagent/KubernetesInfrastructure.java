package com.example.topologyagent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;

/** Calls the Kubernetes API with this pod's service account, limited by its Role. */
public class KubernetesInfrastructure implements Infrastructure {
    private static final Path ACCOUNT = Path.of("/var/run/secrets/kubernetes.io/serviceaccount");
    private static final String API = "https://kubernetes.default.svc";
    private static final String CHAOS_PATH = "/apis/chaos-mesh.org/v1alpha1/namespaces/%s/networkchaos";

    private final ObjectMapper json = new ObjectMapper();
    private final HttpClient http;
    private final String namespace;

    public KubernetesInfrastructure() throws IOException, GeneralSecurityException {
        this.namespace = Files.readString(ACCOUNT.resolve("namespace")).strip();
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .sslContext(clusterTrust())
                .build();
    }

    private static SSLContext clusterTrust() throws IOException, GeneralSecurityException {
        KeyStore trust = KeyStore.getInstance(KeyStore.getDefaultType());
        trust.load(null, null);
        try (InputStream certificate = Files.newInputStream(ACCOUNT.resolve("ca.crt"))) {
            trust.setCertificateEntry("cluster", CertificateFactory.getInstance("X.509").generateCertificate(certificate));
        }
        TrustManagerFactory factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        factory.init(trust);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, factory.getTrustManagers(), null);
        return context;
    }

    @Override
    public Replicas replicas(String kind, String name) throws IOException, InterruptedException {
        JsonNode workload = json.readTree(send(request(workloadPath(kind, name)).GET(), 200).body());
        return new Replicas(workload.path("spec").path("replicas").asInt(0),
                workload.path("status").path("readyReplicas").asInt(0));
    }

    @Override
    public void scale(String kind, String name, int replicas) throws IOException, InterruptedException {
        String patch = json.writeValueAsString(Map.of("spec", Map.of("replicas", replicas)));
        send(request(workloadPath(kind, name) + "/scale")
                .header("Content-Type", "application/merge-patch+json")
                .method("PATCH", HttpRequest.BodyPublishers.ofString(patch)), 200);
    }

    /** Targets the Service IP: callers send to it, and it only becomes a pod IP after leaving their pod. */
    @Override
    public void addDelay(String chaosName, List<String> callers, String target, String latency)
            throws IOException, InterruptedException {
        Map<String, Object> callerSelector = Map.of("namespaces", List.of(namespace), "expressionSelectors",
                List.of(Map.of("key", Topology.APP_LABEL, "operator", "In", "values", callers)));
        Map<String, Object> chaos = Map.of(
                "apiVersion", "chaos-mesh.org/v1alpha1",
                "kind", "NetworkChaos",
                "metadata", Map.of("name", chaosName, "namespace", namespace),
                "spec", Map.of(
                        "action", "delay",
                        "mode", "all",
                        "selector", callerSelector,
                        "direction", "to",
                        "externalTargets", List.of(serviceIp(target)),
                        "delay", Map.of("latency", latency)));
        send(request(CHAOS_PATH.formatted(namespace))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(chaos))), 201);
    }

    private String serviceIp(String name) throws IOException, InterruptedException {
        String path = "/api/v1/namespaces/" + namespace + "/services/" + name;
        return json.readTree(send(request(path).GET(), 200).body()).path("spec").path("clusterIP").asText();
    }

    @Override
    public void removeChaos(String chaosName) throws IOException, InterruptedException {
        HttpResponse<String> response = http.send(
                request(CHAOS_PATH.formatted(namespace) + "/" + chaosName).DELETE().build(),
                HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200 && response.statusCode() != 404) {
            throw failure(response);
        }
    }

    @Override
    public Set<String> activeChaos() throws IOException, InterruptedException {
        JsonNode list = json.readTree(send(request(CHAOS_PATH.formatted(namespace)).GET(), 200).body());
        Set<String> names = new HashSet<>();
        list.path("items").forEach(item -> names.add(item.path("metadata").path("name").asText()));
        return names;
    }

    @Override
    public String serviceTarget(String service) throws IOException, InterruptedException {
        String path = "/api/v1/namespaces/" + namespace + "/services/" + service;
        return json.readTree(send(request(path).GET(), 200).body()).path("spec").path("selector").path(Topology.APP_LABEL).asText();
    }

    @Override
    public void setServiceTarget(String service, String app) throws IOException, InterruptedException {
        String patch = json.writeValueAsString(Map.of("spec", Map.of("selector", Map.of(Topology.APP_LABEL, app))));
        send(request("/api/v1/namespaces/" + namespace + "/services/" + service)
                .header("Content-Type", "application/merge-patch+json")
                .method("PATCH", HttpRequest.BodyPublishers.ofString(patch)), 200);
    }

    @Override
    public String annotation(String kind, String name, String key) throws IOException, InterruptedException {
        JsonNode workload = json.readTree(send(request(workloadPath(kind, name)).GET(), 200).body());
        return workload.path("metadata").path("annotations").path(key).asText(null);
    }

    @Override
    public void annotate(String kind, String name, String key, String value) throws IOException, InterruptedException {
        String patch = json.writeValueAsString(Map.of("metadata", Map.of("annotations", Map.of(key, value))));
        send(request(workloadPath(kind, name))
                .header("Content-Type", "application/merge-patch+json")
                .method("PATCH", HttpRequest.BodyPublishers.ofString(patch)), 200);
    }

    /**
     * The stub's admin API is plain HTTP inside the cluster, not the Kubernetes API. Its Service
     * can take a few seconds to route to a pod that has just become ready, so this retries.
     */
    @Override
    public void configureStub(String stubService, String settingsJson) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://" + stubService + ":8080/__admin/settings"))
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(settingsJson))
                .build();
        IOException last = null;
        for (int attempt = 0; attempt < 15; attempt++) {
            try {
                HttpResponse<String> response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() / 100 == 2) {
                    return;
                }
                last = new IOException("The stub rejected its settings: HTTP " + response.statusCode());
            } catch (IOException e) {
                last = new IOException("Could not reach the stub's admin API: " + e, e);
            }
            Thread.sleep(2000);
        }
        throw last;
    }

    @Override
    public String stubAdmin(String stubService, String method, String path, String body)
            throws IOException, InterruptedException {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://" + stubService + ":8080" + path))
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        HttpResponse<String> response = HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() == 404) {
            return null;
        }
        if (response.statusCode() / 100 != 2) {
            throw new IOException("The stub's admin API returned HTTP " + response.statusCode() + " for " + method + " " + path);
        }
        return response.body();
    }

    @Override
    public List<JsonNode> listChaos() throws IOException, InterruptedException {
        List<JsonNode> experiments = new java.util.ArrayList<>();
        for (String kind : ChaosLink.KINDS) {
            JsonNode list = json.readTree(send(request(chaosPath(kind)).GET(), 200).body());
            String kindName = list.path("kind").asText("").replaceAll("List$", "");
            for (JsonNode item : list.path("items")) {
                if (!item.has("kind") && item.isObject()) {
                    ((com.fasterxml.jackson.databind.node.ObjectNode) item).put("kind", kindName);
                }
                experiments.add(item);
            }
        }
        return experiments;
    }

    @Override
    public void createChaos(String kind, Map<String, Object> experiment) throws IOException, InterruptedException {
        send(request(chaosPath(kind)).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(experiment))), 201);
    }

    @Override
    public void removeChaos(String kind, String name) throws IOException, InterruptedException {
        HttpResponse<String> response = http.send(request(chaosPath(kind) + "/" + name).DELETE().build(),
                HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200 && response.statusCode() != 404) {
            throw failure(response);
        }
    }

    private String chaosPath(String kind) {
        return "/apis/chaos-mesh.org/v1alpha1/namespaces/" + namespace + "/" + kind;
    }

    @Override
    public JsonNode resources(String kind, String name) throws IOException, InterruptedException {
        JsonNode workload = json.readTree(send(request(workloadPath(kind, name)).GET(), 200).body());
        return workload.path("spec").path("template").path("spec").path("containers").path(0).path("resources");
    }

    /** A JSON patch, so a removed limit is really removed rather than merged. */
    @Override
    public void setResources(String kind, String name, JsonNode resources, String original)
            throws IOException, InterruptedException {
        List<Map<String, Object>> patch = new java.util.ArrayList<>();
        patch.add(Map.of("op", "replace", "path", "/spec/template/spec/containers/0/resources", "value", resources));
        String annotation = "/metadata/annotations/" + Resources.ORIGINAL_ANNOTATION.replace("/", "~1");
        JsonNode workload = json.readTree(send(request(workloadPath(kind, name)).GET(), 200).body());
        boolean annotated = workload.path("metadata").path("annotations").has(Resources.ORIGINAL_ANNOTATION);
        if (original != null) {
            patch.add(Map.of("op", "add", "path", annotation, "value", original));
        } else if (annotated) {
            patch.add(Map.of("op", "remove", "path", annotation));
        }
        send(request(workloadPath(kind, name)).header("Content-Type", "application/json-patch+json")
                .method("PATCH", HttpRequest.BodyPublishers.ofString(json.writeValueAsString(patch))), 200);
    }

    @Override
    public boolean serviceReachesStub(String service) throws InterruptedException {
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create("http://" + service + ":8080/__admin/health"))
                    .timeout(Duration.ofSeconds(3)).GET().build();
            return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.discarding()).statusCode() == 200;
        } catch (IOException e) {
            return false;
        }
    }

    @Override
    public Map<String, String> configMapData(String name) throws IOException, InterruptedException {
        HttpResponse<String> response = http.send(request("/api/v1/namespaces/" + namespace + "/configmaps/" + name).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() == 404) {
            return Map.of();
        }
        if (response.statusCode() != 200) {
            throw failure(response);
        }
        Map<String, String> data = new java.util.TreeMap<>();
        json.readTree(response.body()).path("data").fields().forEachRemaining(f -> data.put(f.getKey(), f.getValue().asText()));
        return data;
    }

    private String workloadPath(String kind, String name) {
        return "/apis/apps/v1/namespaces/" + namespace + "/" + kind + "/" + name;
    }

    private HttpRequest.Builder request(String path) throws IOException {
        return HttpRequest.newBuilder(URI.create(API + path))
                .timeout(Duration.ofSeconds(15))
                .header("Authorization", "Bearer " + Files.readString(ACCOUNT.resolve("token")).strip())
                .header("Accept", "application/json");
    }

    /** This agent's namespace, the only one its Role reaches. */
    public String namespace() {
        return namespace;
    }

    /** A read-only GET as JSON, for the Pods page. path is under the API root, such as /api/v1/namespaces/x/pods. */
    public JsonNode read(String path) throws IOException, InterruptedException {
        return json.readTree(send(request(path).GET(), 200).body());
    }

    /** A read-only GET as text, such as a pod's log. */
    public String readText(String path) throws IOException, InterruptedException {
        return send(request(path).header("Accept", "text/plain").GET(), 200).body();
    }

    private HttpResponse<String> send(HttpRequest.Builder request, int expected) throws IOException, InterruptedException {
        HttpResponse<String> response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != expected) {
            throw failure(response);
        }
        return response;
    }

    private IOException failure(HttpResponse<String> response) {
        String message;
        try {
            message = json.readTree(response.body()).path("message").asText(response.body());
        } catch (IOException e) {
            message = response.body();
        }
        return new IOException("Kubernetes returned HTTP " + response.statusCode() + ": " + message);
    }
}
