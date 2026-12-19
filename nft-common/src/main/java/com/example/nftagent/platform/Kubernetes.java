package com.example.nftagent.platform;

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
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;

/** Calls the Kubernetes API with this pod's service account, limited by its Role. */
public class Kubernetes {
    private static final Path ACCOUNT = Path.of("/var/run/secrets/kubernetes.io/serviceaccount");
    private static final String API = "https://kubernetes.default.svc";

    private final ObjectMapper json = new ObjectMapper();
    private final HttpClient http;
    private final String namespace;

    public Kubernetes() throws IOException, GeneralSecurityException {
        this.namespace = Files.readString(ACCOUNT.resolve("namespace")).strip();
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .sslContext(clusterTrust())
                .build();
    }

    public String namespace() {
        return namespace;
    }

    /** Returns the object, or null when it does not exist. */
    public JsonNode get(String path) throws IOException, InterruptedException {
        HttpResponse<String> response = http.send(request(path).GET().build(), HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() == 404) {
            return null;
        }
        check(response, path);
        return json.readTree(response.body());
    }

    public String getText(String path) throws IOException, InterruptedException {
        HttpResponse<String> response = http.send(request(path).GET().build(), HttpResponse.BodyHandlers.ofString());
        check(response, path);
        return response.body();
    }

    public void create(String path, Object body) throws IOException, InterruptedException {
        HttpRequest.Builder builder = request(path)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
        check(http.send(builder.build(), HttpResponse.BodyHandlers.ofString()), path);
    }

    /** Applies a JSON merge patch, for example to a ConfigMap's data and annotations. */
    public void patch(String path, Object body) throws IOException, InterruptedException {
        HttpRequest.Builder builder = request(path)
                .header("Content-Type", "application/merge-patch+json")
                .method("PATCH", HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
        check(http.send(builder.build(), HttpResponse.BodyHandlers.ofString()), path);
    }

    /** Deletes the object and its pods. A missing object is not an error. */
    public void delete(String path) throws IOException, InterruptedException {
        HttpRequest.Builder builder = request(path)
                .header("Content-Type", "application/json")
                .method("DELETE", HttpRequest.BodyPublishers.ofString("{\"propagationPolicy\":\"Background\"}"));
        HttpResponse<String> response = http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 404) {
            check(response, path);
        }
    }

    private HttpRequest.Builder request(String path) throws IOException {
        String token = Files.readString(ACCOUNT.resolve("token")).strip();
        return HttpRequest.newBuilder(URI.create(API + path))
                .timeout(Duration.ofSeconds(20))
                .header("Authorization", "Bearer " + token)
                .header("Accept", "application/json");
    }

    private static void check(HttpResponse<String> response, String path) throws IOException {
        if (response.statusCode() / 100 != 2) {
            String body = response.body();
            throw new IOException("Kubernetes " + response.statusCode() + " for " + path + ": "
                    + (body.length() > 300 ? body.substring(0, 300) : body));
        }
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
}
