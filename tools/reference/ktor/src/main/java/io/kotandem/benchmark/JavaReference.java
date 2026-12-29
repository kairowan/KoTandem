package io.kotandem.benchmark;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.Strictness;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.security.MessageDigest;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Executors;
import static java.nio.charset.StandardCharsets.UTF_8;

/** Single-route loopback benchmark using the same JDBC transport as the Kotlin reference. */
public final class JavaReference {
    private static final Gson JSON = new GsonBuilder().setStrictness(Strictness.STRICT).create();
    private final ArrayBlockingQueue<PreparedStatement> pool = new ArrayBlockingQueue<>(4);
    private final byte[] token;

    private JavaReference(JsonObject config) throws SQLException {
        token = ("Bearer " + config.get("token").getAsString()).getBytes(UTF_8);
        if (!config.get("directory").isJsonNull()) {
            var props = new Properties();
            props.setProperty("user", "kotandem_test");
            props.setProperty("sslmode", "disable");
            props.setProperty("socketFactory", "org.newsclub.net.unix.AFUNIXSocketFactory$FactoryArg");
            props.setProperty("socketFactoryArg", config.get("directory").getAsString() + "/.s.PGSQL.5432");
            props.setProperty("prepareThreshold", "1");
            for (int i = 0; i < 4; i++) {
                var db = DriverManager.getConnection("jdbc:postgresql://localhost/postgres", props);
                pool.add(db.prepareStatement("SELECT id, username, avatar FROM kotandem.users WHERE id = ?"));
            }
        }
    }

    private Map<String, String> lookup(String id) throws SQLException, InterruptedException {
        var query = pool.take();
        try {
            query.setString(1, id);
            try (var rows = query.executeQuery()) {
                if (!rows.next()) throw new SQLException("Missing fixture");
                return Map.of("id", rows.getString(1), "username", rows.getString(2));
            }
        } finally {
            pool.add(query);
        }
    }

    private void serve(HttpExchange request, boolean database) throws IOException {
        try (request) {
            if (!"POST".equals(request.getRequestMethod()) || !"/rpc/v1.user.get".equals(request.getRequestURI().toString())) {
                request.sendResponseHeaders(404, -1);
                return;
            }
            var auth = request.getRequestHeaders().get("Authorization");
            if (auth == null || auth.size() != 1 || !MessageDigest.isEqual(auth.get(0).getBytes(UTF_8), token)) {
                request.sendResponseHeaders(401, -1);
                return;
            }
            var bytes = request.getRequestBody().readNBytes(65537);
            if (bytes.length > 65536) {
                request.sendResponseHeaders(413, -1);
                return;
            }
            try {
                var input = JSON.fromJson(new String(bytes, UTF_8), JsonObject.class);
                if (input == null || input.size() != 1 || !input.has("id") || !input.get("id").isJsonPrimitive()
                        || !input.getAsJsonPrimitive("id").isString() || !"10001".equals(input.get("id").getAsString())) {
                    request.sendResponseHeaders(403, -1);
                    return;
                }
                var id = input.get("id").getAsString();
                var body = JSON.toJson(database ? lookup(id) : Map.of("id", id, "username", "Ada")).getBytes(UTF_8);
                request.getResponseHeaders().set("Content-Type", "application/json");
                request.sendResponseHeaders(200, body.length);
                request.getResponseBody().write(body);
            } catch (JsonParseException invalid) {
                request.sendResponseHeaders(400, -1);
            } catch (SQLException failure) {
                request.sendResponseHeaders(500, -1);
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
                request.sendResponseHeaders(503, -1);
            }
        }
    }

    public static void main(String[] args) throws Exception {
        var config = JSON.fromJson(new InputStreamReader(System.in, UTF_8), JsonObject.class);
        var reference = new JavaReference(config);
        boolean database = !reference.pool.isEmpty();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 64);
        server.createContext("/rpc/v1.user.get", request -> reference.serve(request, database));
        server.setExecutor(Executors.newFixedThreadPool(8));
        server.start();
        System.out.printf("{\"event\":\"server.ready\",\"port\":%d}%n", server.getAddress().getPort());
    }
}
