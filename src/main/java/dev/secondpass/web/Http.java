package dev.secondpass.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.secondpass.desk.Desk;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;

/**
 * The screens and the JSON they read, on the loopback address only.
 *
 * <p>Signing in here is a name and a company with no password: it is a demonstration, and it says so on
 * the screen. What is real is what the session then allows. Every request under {@code /api/t/<company>/}
 * is refused unless the session belongs to that company, the person's name on an answer or an approval is
 * taken from the session and never from the request, and a request that changes anything must be JSON
 * sent from this site's own pages. Every request must also name this machine as its host: a page on
 * another site can point its own name at 127.0.0.1 (DNS rebinding), and then its Origin and Host agree
 * with each other, so the Origin check alone would let it in.
 */
public final class Http implements AutoCloseable {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,79}");
    private static final int MAX_BODY = 2_000_000;
    private static final Pattern LOCAL_HOST = Pattern.compile("(localhost|127\\.0\\.0\\.1|\\[::1\\])(:[0-9]{1,5})?");
    private static final Map<String, String> STATIC = Map.of(
            "/", "index.html", "/index.html", "index.html", "/app.js", "app.js", "/app.css", "app.css", "/mark.svg", "mark.svg");

    private record Session(String tenant, String name) {}

    /** An answer that is not a 200: the status and what to tell the caller. */
    private static final class Refusal extends RuntimeException {
        final int status;

        Refusal(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    private final App app;
    private final Desk desk;
    private final HttpServer server;
    private final Map<String, Session> sessions = new ConcurrentHashMap<>();
    private final SecureRandom random = new SecureRandom();

    public Http(App app, int port) throws IOException {
        this.app = app;
        this.desk = app.desk();
        this.server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", this::handle);
        server.start();
    }

    public int port() {
        return server.getAddress().getPort();
    }

    private void handle(HttpExchange ex) throws IOException {
        try (ex) {
            String path = ex.getRequestURI().getPath();
            try {
                String host = ex.getRequestHeaders().getFirst("Host");
                if (host == null || !LOCAL_HOST.matcher(host).matches()) {
                    throw new Refusal(421, "This desk only answers to localhost or 127.0.0.1.");
                }
                if (!path.startsWith("/api/")) {
                    serveFile(ex, path);
                    return;
                }
                boolean post = ex.getRequestMethod().equals("POST");
                if (!post && !ex.getRequestMethod().equals("GET")) throw new Refusal(405, "Only GET and POST are served.");
                JsonNode body = post ? body(ex) : null;
                Object out = route(ex, path, post, body);
                send(ex, 200, out);
            } catch (Refusal r) {
                send(ex, r.status, error(r.getMessage()));
            } catch (NoSuchElementException e) {
                send(ex, 404, error(e.getMessage() == null ? "Not found." : e.getMessage()));
            } catch (IllegalArgumentException e) {
                send(ex, 400, error(e.getMessage()));
            } catch (RuntimeException e) {
                System.err.println(ex.getRequestMethod() + " " + path + ": " + e);
                send(ex, 500, error("Something went wrong on the server. The log has the details."));
            }
        }
    }

    private Object route(HttpExchange ex, String path, boolean post, JsonNode body) {
        String[] p = path.substring(5).split("/");
        if (p[0].equals("companies") && !post) return companies();
        if (p[0].equals("login") && post) return login(ex, body);
        if (p[0].equals("logout") && post) {
            String t = token(ex);
            if (t != null) sessions.remove(t);
            ex.getResponseHeaders().add("Set-Cookie", "sp=; Path=/; Max-Age=0; HttpOnly; SameSite=Strict");
            return JSON.createObjectNode().put("ok", true);
        }
        if (p[0].equals("me") && !post) {
            Session s = session(ex);
            ObjectNode n = JSON.createObjectNode().put("tenant", s.tenant()).put("name", s.name());
            n.put("rule_pack", desk.network(s.tenant()).pack()).put("rule_version", desk.network(s.tenant()).version());
            n.put("label", app.label(s.tenant()));
            n.set("system", app.system());
            return n;
        }
        if (!p[0].equals("t") || p.length < 3) throw new NoSuchElementException("No such address.");

        Session s = session(ex);
        String tenant = p[1];
        if (!s.tenant().equals(tenant)) throw new Refusal(403, "This session belongs to another company.");
        Map<String, String> q = query(ex);

        if (p[2].equals("cases") && p.length == 3 && !post) return cases(tenant);
        if (p[2].equals("cases") && p.length == 3) {
            String id = body.path("case_id").asText("");
            if (id.isBlank()) id = "in-" + HexFormat.of().formatHex(bytes(5));
            checkId(id);
            String xml = body.path("xml").asText("");
            if (xml.isBlank()) throw new IllegalArgumentException("Send the rejected invoice as \"xml\".");
            Desk.Network net = desk.network(tenant);
            desk.open(tenant, id, net.pack(), net.version(), xml.getBytes(StandardCharsets.UTF_8), null);
            app.submit(tenant, id);
            return JSON.createObjectNode().put("case_id", id);
        }
        if (p[2].equals("cases") && p.length >= 4) {
            String id = checkId(decode(p[3]));
            if (p.length == 4 && !post) {
                ObjectNode v = desk.view(tenant, id, q.containsKey("at") ? Long.valueOf(q.get("at")) : null);
                v.put("working", app.working(tenant, id));
                v.put("work_error", app.lastError(tenant, id));
                return v;
            }
            if (p.length == 5 && p[4].equals("recheck") && !post) return desk.recheck(tenant, id);
            if (p.length == 5 && p[4].equals("answer") && post) {
                desk.answer(tenant, id, body.path("path").asText(), body.path("value").asText(), s.name());
                app.submit(tenant, id);
                return JSON.createObjectNode().put("ok", true);
            }
            if (p.length == 5 && p[4].equals("approve") && post) {
                // The page sends the version it showed; without it the latest version is approved.
                JsonNode seen = body.path("version_no");
                if (!seen.isMissingNode() && !seen.isNull() && !seen.isInt()) throw new IllegalArgumentException("version_no is a number.");
                Desk.Decision d;
                try {
                    d = desk.approve(tenant, id, s.name(), seen.isInt() ? seen.asInt() : null);
                } catch (Desk.Stale e) {
                    throw new Refusal(409, e.getMessage());
                }
                return JSON.createObjectNode().put("ok", d.ok()).put("reason", d.reason());
            }
        }
        if (p[2].equals("audit") && !post) return desk.audit(tenant);
        if (p[2].equals("causes") && !post) return desk.causes(tenant);
        if (p[2].equals("forecast") && !post) {
            if (!q.containsKey("to")) {
                ObjectNode n = JSON.createObjectNode();
                n.put("rule_pack", desk.network(tenant).pack()).put("in_force", desk.network(tenant).version());
                n.set("other_versions", JSON.valueToTree(desk.otherVersions(tenant)));
                return n;
            }
            if (!desk.otherVersions(tenant).contains(q.get("to"))) throw new NoSuchElementException("No such rule version.");
            return desk.forecast(tenant, q.get("to"));
        }
        throw new NoSuchElementException("No such address.");
    }

    private ObjectNode companies() {
        ObjectNode n = JSON.createObjectNode();
        ArrayNode list = n.putArray("companies");
        for (String t : desk.tenants()) {
            list.addObject().put("id", t).put("rule_pack", desk.network(t).pack()).put("rule_version", desk.network(t).version())
                    .put("label", app.label(t));
        }
        return n;
    }

    private ObjectNode login(HttpExchange ex, JsonNode body) {
        String tenant = body.path("tenant").asText(""), name = body.path("name").asText("").strip();
        if (!desk.tenants().contains(tenant)) throw new NoSuchElementException("No such company.");
        if (name.isEmpty() || name.length() > 60) throw new IllegalArgumentException("Give your name, so answers and approvals carry it.");
        String token = HexFormat.of().formatHex(bytes(32));
        sessions.put(token, new Session(tenant, name));
        ex.getResponseHeaders().add("Set-Cookie", "sp=" + token + "; Path=/; HttpOnly; SameSite=Strict");
        return JSON.createObjectNode().put("tenant", tenant).put("name", name);
    }

    private ObjectNode cases(String tenant) {
        ObjectNode n = JSON.createObjectNode();
        ArrayNode list = desk.list(tenant);
        Map<String, Integer> stages = new TreeMap<>();
        for (JsonNode c : list) {
            ((ObjectNode) c).put("working", app.working(tenant, c.path("case_id").asText()));
            stages.merge(c.path("stage").asText(), 1, Integer::sum);
        }
        n.set("cases", list);
        n.set("stages", JSON.valueToTree(stages));
        n.set("outbox", JSON.valueToTree(desk.outbox(tenant).counts()));
        return n;
    }

    // ---- the checks every request goes through ----

    private Session session(HttpExchange ex) {
        String t = token(ex);
        Session s = t == null ? null : sessions.get(t);
        if (s == null) throw new Refusal(401, "Sign in first.");
        return s;
    }

    private static String token(HttpExchange ex) {
        for (String header : ex.getRequestHeaders().getOrDefault("Cookie", java.util.List.of())) {
            for (String c : header.split(";")) {
                String[] kv = c.strip().split("=", 2);
                if (kv.length == 2 && kv[0].equals("sp")) return kv[1];
            }
        }
        return null;
    }

    /** A request that changes something must be JSON, and if a browser sent it, it must come from our own pages. */
    private JsonNode body(HttpExchange ex) throws IOException {
        String type = ex.getRequestHeaders().getFirst("Content-Type");
        if (type == null || !type.toLowerCase().startsWith("application/json")) throw new Refusal(415, "Send JSON.");
        String origin = ex.getRequestHeaders().getFirst("Origin");
        String host = ex.getRequestHeaders().getFirst("Host");
        if (origin != null && !origin.equals("http://" + host)) throw new Refusal(403, "This request did not come from this site.");
        byte[] bytes;
        try (InputStream in = ex.getRequestBody()) {
            bytes = in.readNBytes(MAX_BODY + 1);
        }
        if (bytes.length > MAX_BODY) throw new Refusal(413, "Too large.");
        try {
            return bytes.length == 0 ? JSON.createObjectNode() : JSON.readTree(bytes);
        } catch (IOException e) {
            throw new IllegalArgumentException("That is not JSON.");
        }
    }

    private static String checkId(String id) {
        if (!ID.matcher(id).matches()) throw new IllegalArgumentException("A case id is letters, digits, dot, dash or underscore.");
        return id;
    }

    private static String decode(String s) {
        return URLDecoder.decode(s, StandardCharsets.UTF_8);
    }

    private static Map<String, String> query(HttpExchange ex) {
        Map<String, String> out = new LinkedHashMap<>();
        String raw = ex.getRequestURI().getRawQuery();
        if (raw == null) return out;
        for (String pair : raw.split("&")) {
            String[] kv = pair.split("=", 2);
            if (kv.length == 2) out.put(decode(kv[0]), decode(kv[1]));
        }
        return out;
    }

    private byte[] bytes(int n) {
        byte[] b = new byte[n];
        random.nextBytes(b);
        return b;
    }

    // ---- answers ----

    private static ObjectNode error(String message) {
        return JSON.createObjectNode().put("error", message);
    }

    private static void send(HttpExchange ex, int status, Object body) throws IOException {
        byte[] bytes = JSON.writeValueAsBytes(body);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        ex.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        ex.sendResponseHeaders(status, bytes.length);
        ex.getResponseBody().write(bytes);
    }

    private static void serveFile(HttpExchange ex, String path) throws IOException {
        String name = STATIC.get(path);
        byte[] bytes = null;
        if (name != null) {
            try (InputStream in = Http.class.getResourceAsStream("/web/" + name)) {
                if (in != null) bytes = in.readAllBytes();
            }
        }
        if (bytes == null) {
            send(ex, 404, error("Not found."));
            return;
        }
        String type = name.endsWith(".js") ? "text/javascript" : name.endsWith(".css") ? "text/css"
                : name.endsWith(".svg") ? "image/svg+xml" : "text/html";
        var h = ex.getResponseHeaders();
        h.set("Content-Type", type + "; charset=utf-8");
        h.set("Cache-Control", "no-cache");
        h.set("X-Content-Type-Options", "nosniff");
        h.set("Referrer-Policy", "no-referrer");
        h.set("Content-Security-Policy", "default-src 'none'; script-src 'self'; style-src 'self'; img-src 'self'; connect-src 'self'; "
                + "base-uri 'none'; form-action 'none'; frame-ancestors 'none'");
        ex.sendResponseHeaders(200, bytes.length);
        ex.getResponseBody().write(bytes);
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
