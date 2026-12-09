package com.app.blindllm.web;

import com.app.blindllm.service.PayloadTransformer;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.InvalidMediaTypeException;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;
import java.util.zip.InflaterInputStream;

/**
 * Transparent path-based proxy.
 *
 * <p>Requests look like {@code /<target-host>/<provider-path>}; for example
 * {@code /api.openai.com/v1/chat/completions} is forwarded to
 * {@code https://api.openai.com/v1/chat/completions}. The proxy never stores
 * provider base URLs or API keys: all headers, including {@code Authorization},
 * {@code x-api-key} and {@code x-goog-api-key}, and the raw query string are
 * forwarded to the target.</p>
 *
 * <p>HTTPS is used for normal hosts. Local targets ({@code localhost},
 * {@code 127.0.0.1}) use HTTP so a local Ollama or vLLM instance can also be
 * reached.</p>
 */
@RestController
public class ProxyController {

    private static final Logger log = LoggerFactory.getLogger(ProxyController.class);

    private static final Set<String> HOP_BY_HOP = Set.of(
            "connection",
            "keep-alive",
            "proxy-authenticate",
            "proxy-authorization",
            "te",
            "trailer",
            "transfer-encoding",
            "upgrade"
    );

    private static final Set<String> REQUEST_SKIP = Set.of(
            "host",
            "content-length",
            "accept-encoding",
            "expect"
    );

    private static final Set<String> RESPONSE_SKIP = Set.of(
            "content-length",
            "content-encoding"
    );

    private static final Pattern TARGET_HOST = Pattern.compile(
            "^(?:(?:[a-z0-9](?:[a-z0-9-]*[a-z0-9])?\\.)+[a-z0-9](?:[a-z0-9-]*[a-z0-9])?"
                    + "|localhost|127\\.0\\.0\\.1)(?::\\d{1,5})?$",
            Pattern.CASE_INSENSITIVE
    );

    /**
     * Maximum number of body characters written at DEBUG level. Bodies above the
     * limit are truncated so a large prompt cannot flood the log.
     */
    private static final int DEBUG_BODY_LIMIT = 8 * 1024;

    /**
     * Common API prefixes used when a client configures only the provider host as
     * its base URL. A path that already starts with the prefix (or with a
     * versioned native path such as {@code /v1beta}) is left untouched.
     */
    private static final Map<String, String> DEFAULT_API_PREFIXES = Map.of(
            "api.openai.com", "/v1",
            "api.anthropic.com", "/v1",
            "generativelanguage.googleapis.com", "/v1beta/openai",
            "openrouter.ai", "/api/v1"
    );

    private final RestClient.Builder restClientBuilder;
    private final PayloadTransformer payloadTransformer;
    private final OllamaCompatibilityService ollamaCompatibilityService;

    public ProxyController(RestClient.Builder restClientBuilder,
                           PayloadTransformer payloadTransformer,
                           OllamaCompatibilityService ollamaCompatibilityService) {
        this.restClientBuilder = restClientBuilder;
        this.payloadTransformer = payloadTransformer;
        this.ollamaCompatibilityService = ollamaCompatibilityService;
    }

    @RequestMapping("/**")
    public ResponseEntity<byte[]> proxy(HttpServletRequest request) throws IOException {
        ProxyTarget target = target(request);
        if (ollamaCompatibilityService.supports(target, request.getMethod())) {
            log.debug("Ollama compatibility request {} {}{} contentType={}",
                    request.getMethod(),
                    target.safeValue(),
                    queryMarker(request.getQueryString()),
                    request.getContentType());
            return ollamaCompatibilityService.handle(request, target);
        }

        byte[] requestBody = request.getInputStream().readAllBytes();
        MediaType requestContentType = parseContentType(request.getContentType());
        logIncomingRequest(request, requestBody, requestContentType);
        PayloadTransformer.PreparedRequest prepared =
                payloadTransformer.anonymizeRequest(requestBody, requestContentType);
        if (prepared.edited()) {
            request.setAttribute(RequestLoggingFilter.EDITED_ATTRIBUTE, Boolean.TRUE);
        }
        byte[] outboundBody = prepared.body();

        HttpHeaders outboundHeaders = forwardRequestHeaders(request);
        if (outboundBody.length > 0 && outboundHeaders.getFirst(HttpHeaders.CONTENT_TYPE) == null) {
            outboundHeaders.setContentType(MediaType.APPLICATION_OCTET_STREAM);
        }
        // The upstream call is always non-streaming when the body is JSON. Some
        // providers honour Accept and would otherwise return SSE even when
        // stream=false, which the proxy cannot convert into one full answer.
        if (PayloadTransformer.isJson(requestContentType)) {
            outboundHeaders.setAccept(List.of(MediaType.APPLICATION_JSON));
        }
        logOutgoingRequest(request.getMethod(), target, request.getQueryString(),
                outboundHeaders, outboundBody, requestContentType);

        HttpMethod method;
        try {
            method = HttpMethod.valueOf(request.getMethod());
        } catch (IllegalArgumentException exception) {
            throw new InvalidTargetException("Unsupported HTTP method: " + request.getMethod());
        }

        ResponseEntity<byte[]> upstream;
        try {
            RestClient.RequestBodySpec spec = restClientBuilder.build()
                    .method(method)
                    .uri(target.uri())
                    .headers(headers -> headers.putAll(outboundHeaders));
            if (outboundBody.length > 0) {
                spec.body(outboundBody);
            }
            upstream = spec.exchange((clientRequest, clientResponse) -> {
                byte[] responseBody = clientResponse.getBody().readAllBytes();
                String contentEncoding = clientResponse.getHeaders()
                        .getFirst(HttpHeaders.CONTENT_ENCODING);
                responseBody = decodeBody(responseBody, contentEncoding);
                log.debug("Upstream response {} {} status={} type={} encoding={} body={} bytes",
                        request.getMethod(),
                        target.safeValue(),
                        clientResponse.getStatusCode().value(),
                        clientResponse.getHeaders().getContentType(),
                        contentEncoding,
                        responseBody.length);
                return ResponseEntity.status(clientResponse.getStatusCode())
                        .headers(filterResponseHeaders(clientResponse.getHeaders()))
                        .body(responseBody);
            });
        } catch (RestClientException | IllegalArgumentException exception) {
            // Do not log the message: target URLs and provider errors may contain API keys.
            log.warn("Upstream request failed for {}", target.safeValue());
            throw new UpstreamRequestException();
        }

        MediaType responseContentType = upstream.getHeaders().getContentType();
        byte[] upstreamBody = upstream.getBody() == null ? new byte[0] : upstream.getBody();
        byte[] clientBody = payloadTransformer.deanonymizeResponse(upstreamBody, responseContentType);
        boolean convertedToSse = false;

        if (prepared.clientRequestedStream()
                && upstream.getStatusCode().is2xxSuccessful()
                && PayloadTransformer.isJson(responseContentType)) {
            byte[] sse = payloadTransformer.toSseCompletion(clientBody);
            if (sse != null) {
                clientBody = sse;
                responseContentType = new MediaType("text", "event-stream", StandardCharsets.UTF_8);
                convertedToSse = true;
            }
        }

        log.debug("Proxy {} {} -> {} upstreamType={} upstreamBytes={} clientStream={} sse={} clientBytes={}",
                request.getMethod(),
                target.safeValue(),
                upstream.getStatusCode().value(),
                upstream.getHeaders().getContentType(),
                upstreamBody.length,
                prepared.clientRequestedStream(),
                convertedToSse,
                clientBody.length);

        ResponseEntity.BodyBuilder response = ResponseEntity.status(upstream.getStatusCode())
                .headers(upstream.getHeaders())
                .contentType(responseContentType == null
                        ? MediaType.APPLICATION_OCTET_STREAM
                        : responseContentType);
        if (convertedToSse) {
            response.header(HttpHeaders.CACHE_CONTROL, "no-cache");
        }
        return response.body(clientBody);
    }

    /**
     * Logs the client request as received, including its raw body, at DEBUG
     * level. The body may still contain PII, so this is only enabled when
     * {@code com.app.blindllm} is explicitly set to DEBUG. Header names are
     * logged, never header values, and the query string is redacted because it
     * can carry an API key.
     */
    private static void logIncomingRequest(HttpServletRequest request,
                                           byte[] body,
                                           MediaType contentType) {
        if (!log.isDebugEnabled()) {
            return;
        }
        log.debug("Incoming request {} {}{} contentType={} headers={}{}",
                request.getMethod(),
                request.getRequestURI(),
                queryMarker(request.getQueryString()),
                contentType,
                headerNames(request),
                bodyBlock("body", body, contentType));
    }

    /**
     * Logs the request exactly as it is sent upstream (after anonymization) at
     * DEBUG level. Header values are omitted because they contain provider API
     * keys; the query string is redacted for the same reason.
     */
    private static void logOutgoingRequest(String method,
                                           ProxyTarget target,
                                           String query,
                                           HttpHeaders headers,
                                           byte[] body,
                                           MediaType contentType) {
        if (!log.isDebugEnabled()) {
            return;
        }
        log.debug("Outgoing request {} {}{} contentType={} headers={}{}",
                method,
                target.safeValue(),
                queryMarker(query),
                headers.getContentType(),
                headerNames(headers),
                bodyBlock("body", body, contentType));
    }

    private static String queryMarker(String query) {
        return query == null || query.isEmpty() ? "" : "?<redacted>";
    }

    private static String headerNames(HttpServletRequest request) {
        List<String> names = new ArrayList<>();
        Enumeration<String> enumeration = request.getHeaderNames();
        while (enumeration != null && enumeration.hasMoreElements()) {
            names.add(enumeration.nextElement());
        }
        return sortedNames(names);
    }

    private static String headerNames(HttpHeaders headers) {
        List<String> names = new ArrayList<>();
        headers.forEach((name, values) -> names.add(name));
        return sortedNames(names);
    }

    private static String sortedNames(List<String> names) {
        return names.stream()
                .map(name -> name.toLowerCase(Locale.ROOT))
                .distinct()
                .sorted()
                .toList()
                .toString();
    }

    /**
     * Renders a request body for the DEBUG log. Text bodies are printed up to
     * {@link #DEBUG_BODY_LIMIT}; anything that is not obviously text is shown as
     * a byte count so binary uploads do not turn into log noise.
     */
    private static String bodyBlock(String label, byte[] body, MediaType contentType) {
        if (body == null || body.length == 0) {
            return "";
        }
        String prefix = "\n" + label + " (" + body.length + " bytes):\n";
        if (!isLoggableText(contentType, body)) {
            return prefix + "<binary>";
        }
        Charset charset = contentType != null && contentType.getCharset() != null
                ? contentType.getCharset()
                : StandardCharsets.UTF_8;
        String text = new String(body, charset);
        if (text.length() <= DEBUG_BODY_LIMIT) {
            return prefix + text;
        }
        return prefix + text.substring(0, DEBUG_BODY_LIMIT)
                + "\n<truncated at " + DEBUG_BODY_LIMIT + " of " + text.length() + " chars>";
    }

    private static boolean isLoggableText(MediaType contentType, byte[] body) {
        if (contentType == null) {
            for (byte value : body) {
                if (value == ' ' || value == '\n' || value == '\r' || value == '\t') {
                    continue;
                }
                return value == '{' || value == '[';
            }
            return true;
        }
        String type = contentType.getType().toLowerCase(Locale.ROOT);
        String subtype = contentType.getSubtype().toLowerCase(Locale.ROOT);
        return "text".equals(type)
                || "json".equals(subtype)
                || subtype.endsWith("+json")
                || "x-ndjson".equals(subtype)
                || "ndjson".equals(subtype)
                || "x-www-form-urlencoded".equals(subtype)
                || "xml".equals(subtype)
                || subtype.endsWith("+xml");
    }

    /**
     * Decompresses a gzip/deflate upstream body when the HTTP client left it
     * compressed. The magic-byte check avoids decompressing a body twice when
     * the underlying client already did it.
     */
    private static byte[] decodeBody(byte[] body, String contentEncoding) {
        if (body == null || body.length < 2 || contentEncoding == null) {
            return body;
        }
        String encoding = contentEncoding.toLowerCase(Locale.ROOT);
        try {
            if (encoding.contains("gzip")
                    && (body[0] & 0xff) == 0x1f
                    && (body[1] & 0xff) == 0x8b) {
                try (GZIPInputStream gzip = new GZIPInputStream(new ByteArrayInputStream(body))) {
                    return gzip.readAllBytes();
                }
            }
            if (encoding.contains("deflate") && (body[0] & 0xff) == 0x78) {
                try (InflaterInputStream inflater =
                             new InflaterInputStream(new ByteArrayInputStream(body))) {
                    return inflater.readAllBytes();
                }
            }
        } catch (IOException exception) {
            log.warn("Could not decompress upstream response ({})", encoding);
        }
        return body;
    }

    private ProxyTarget target(HttpServletRequest request) {
        String uri = request.getRequestURI();
        String contextPath = request.getContextPath();
        if (contextPath != null && !contextPath.isEmpty() && uri.startsWith(contextPath)) {
            uri = uri.substring(contextPath.length());
        }
        if (uri.startsWith("/")) {
            uri = uri.substring(1);
        }

        int slash = uri.indexOf('/');
        String host = slash < 0 ? uri : uri.substring(0, slash);
        String path = slash < 0 ? "" : uri.substring(slash);
        if (host.isEmpty() || !TARGET_HOST.matcher(host).matches()) {
            throw new InvalidTargetException(
                    "Target host is missing or invalid. Use /<provider-host>/<endpoint-path>.");
        }

        path = normalizePath(host, path);
        String scheme = isLocalHost(host) ? "http" : "https";
        String safeValue = scheme + "://" + host + path;
        String query = request.getQueryString();
        String fullUrl = query == null || query.isEmpty() ? safeValue : safeValue + "?" + query;

        try {
            return new ProxyTarget(URI.create(fullUrl), safeValue, scheme, host, path);
        } catch (IllegalArgumentException exception) {
            // Keep the raw URL out of the response and logs; it may contain an API key.
            throw new InvalidTargetException("Target URL is invalid.");
        }
    }

    static HttpHeaders forwardRequestHeaders(HttpServletRequest request) {
        HttpHeaders headers = new HttpHeaders();
        Enumeration<String> names = request.getHeaderNames();
        while (names.hasMoreElements()) {
            String name = names.nextElement();
            if (isPseudoHeader(name) || shouldSkip(name, REQUEST_SKIP)) {
                continue;
            }
            Enumeration<String> values = request.getHeaders(name);
            List<String> collected = new ArrayList<>();
            while (values.hasMoreElements()) {
                collected.add(values.nextElement());
            }
            if (!collected.isEmpty()) {
                headers.put(name, collected);
            }
        }
        // Compression would hide replacements from the response transformer.
        headers.set(HttpHeaders.ACCEPT_ENCODING, "identity");
        return headers;
    }

    private static HttpHeaders filterResponseHeaders(HttpHeaders upstreamHeaders) {
        HttpHeaders headers = new HttpHeaders();
        upstreamHeaders.forEach((name, values) -> {
            if (!isPseudoHeader(name) && !shouldSkip(name, RESPONSE_SKIP)) {
                headers.put(name, new ArrayList<>(values));
            }
        });
        return headers;
    }

    /**
     * HTTP/2 pseudo-headers such as {@code :status} are not valid HTTP/1.1 header
     * names. The JDK client exposes them in the response headers when the upstream
     * speaks HTTP/2 (for example Gemini). Forwarding them makes strict clients such
     * as Node's undici reject the whole response with {@code fetch failed}, even
     * though the body itself is valid, so they are always dropped.
     */
    private static boolean isPseudoHeader(String name) {
        return name != null && !name.isEmpty() && name.charAt(0) == ':';
    }

    private static boolean shouldSkip(String name, Set<String> additional) {
        String lowerCase = name.toLowerCase(Locale.ROOT);
        return HOP_BY_HOP.contains(lowerCase) || additional.contains(lowerCase);
    }

    private static boolean isLocalHost(String host) {
        String hostWithoutPort = hostName(host);
        return hostWithoutPort.equalsIgnoreCase("localhost")
                || hostWithoutPort.equals("127.0.0.1");
    }

    private static String hostName(String host) {
        int colon = host.lastIndexOf(':');
        return colon > 0 ? host.substring(0, colon) : host;
    }

    private static String normalizePath(String host, String path) {
        String prefix = DEFAULT_API_PREFIXES.get(hostName(host).toLowerCase(Locale.ROOT));
        if (prefix == null || path.isEmpty() || "/".equals(path)) {
            return path;
        }
        if (path.equals(prefix) || path.startsWith(prefix + "/")) {
            return path;
        }
        // Keep native/versioned provider paths such as Gemini's /v1beta/models.
        if (path.equals("/v1") || path.startsWith("/v1/")
                || path.equals("/v1beta") || path.startsWith("/v1beta/")) {
            return path;
        }
        log.debug("Normalizing path for {}: {} -> {}", host, path, prefix + path);
        return prefix + path;
    }

    private static MediaType parseContentType(String contentType) {
        if (contentType == null || contentType.isBlank()) {
            return null;
        }
        try {
            return MediaType.parseMediaType(contentType);
        } catch (InvalidMediaTypeException exception) {
            return null;
        }
    }
}
