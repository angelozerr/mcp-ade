/*******************************************************************************
 * Copyright (c) 2026 IBM Corporation and others.
 *
 * This program and the accompanying materials
 * are made available under the terms of the Eclipse Public License 2.0
 * which accompanies this distribution, and is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Contributors:
 *     Angelo ZERR - initial API and implementation
 *******************************************************************************/
package org.eclipse.mcp.ade.installer.download;

import org.eclipse.mcp.ade.progress.ProgressMonitor;
import org.jboss.logging.Logger;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLParameters;

/**
 * Utility class for downloading files and fetching text (API) resources with
 * progress tracking and defense-in-depth against SSRF, archive/response
 * bombs, and credential leakage across redirects.
 * Inspired by lsp4ij's DownloadUtils.
 */
public class DownloadUtils {
    private static final Logger LOG = Logger.getLogger(DownloadUtils.class);

    static {
        // parseAndValidate() below resolves the hostname once and rejects private/internal
        // addresses, but java.net.http.HttpClient resolves the hostname again, independently,
        // when it actually opens the connection. A DNS-rebinding attacker can answer the first
        // (validation) lookup with a public address and the second (connection) lookup with a
        // private one, bypassing the SSRF guard entirely (TOCTOU). To close that window, every
        // validated request is connected directly to the already-validated IP literal (which
        // every InetAddress/HttpClient treats as requiring no further DNS resolution at all),
        // with the original hostname preserved via an explicit "Host" header and TLS SNI/
        // certificate verification pinned to that hostname (see pinnedClientFor/sendPinned).
        // The JDK disallows setting "Host" explicitly unless this property allow-lists it; it is
        // a standard, documented java.net.http configuration knob (not an internal/reflective
        // hack) and must be set before the HttpClient implementation class loads.
        if (System.getProperty("jdk.httpclient.allowRestrictedHeaders") == null) {
            System.setProperty("jdk.httpclient.allowRestrictedHeaders", "host");
        }
    }

    private static final int MAX_REDIRECTS = 5;
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(15);
    private static final Duration REQUEST_TIMEOUT = Duration.ofMinutes(5);

    /** Maximum size accepted for a binary download (archive/runtime bundle). */
    private static final long MAX_DOWNLOAD_BYTES = 2L * 1024 * 1024 * 1024; // 2 GB

    /** Maximum size accepted for a text/API response (release/package metadata). */
    private static final long MAX_TEXT_RESPONSE_BYTES = 20L * 1024 * 1024; // 20 MB

    private static final HttpClient SHARED_CLIENT = HttpClient.newBuilder()
            .connectTimeout(CONNECT_TIMEOUT)
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    private DownloadUtils() {
    }

    /**
     * The outcome of {@link #parseAndValidate}: the original URI plus, unless the target is an
     * explicit localhost test fixture, the single already-validated address it must be connected
     * to (pinned, so the actual connection cannot re-resolve the hostname to a different,
     * unvalidated address).
     */
    private record ValidatedTarget(URI uri, InetAddress pinnedAddress) {
    }

    /**
     * Result of a download operation.
     */
    public static class DownloadResult {
        public final long contentLength;

        public DownloadResult(long contentLength) {
            this.contentLength = contentLength;
        }
    }

    /**
     * Optional hook to verify the integrity of a downloaded file (e.g. SHA-256)
     * before it is used. Callers that have no checksum available for a given
     * download may simply omit it.
     */
    @FunctionalInterface
    public interface ChecksumVerifier {
        /**
         * @throws IOException if the file does not match the expected checksum
         *                     or verification could not be performed.
         */
        void verify(Path downloadedFile) throws IOException;
    }

    /**
     * Builds a {@link ChecksumVerifier} that checks a file's SHA-256 digest
     * against an expected hex-encoded value.
     */
    public static ChecksumVerifier sha256(String expectedHex) {
        return file -> {
            String actual = sha256Hex(file);
            if (!actual.equalsIgnoreCase(expectedHex)) {
                throw new IOException("SHA-256 mismatch for " + file + ": expected " + expectedHex + " but was " + actual);
            }
        };
    }

    /**
     * Downloads a file from the specified URL to the given local path.
     *
     * @param downloadUrl the URL to download from (must be a valid HTTP or HTTPS URL).
     * @param downloadedFile the target path where the file will be saved.
     * @param progressMonitor an optional progress monitor to display download progress.
     * @return download result with content length
     * @throws IOException if the download fails or the file cannot be written.
     */
    public static DownloadResult download(String downloadUrl,
                                          Path downloadedFile,
                                          ProgressMonitor progressMonitor) throws IOException {
        return download(downloadUrl, downloadedFile, progressMonitor, null);
    }

    /**
     * Downloads a file from the specified URL to the given local path, optionally
     * verifying its integrity once fully downloaded.
     *
     * @param downloadUrl the URL to download from (must be a valid HTTP or HTTPS URL).
     * @param downloadedFile the target path where the file will be saved.
     * @param progressMonitor an optional progress monitor to display download progress.
     * @param checksumVerifier optional integrity check run on the downloaded file; may be {@code null}.
     * @return download result with content length
     * @throws IOException if the download fails, the file cannot be written, or checksum verification fails.
     */
    public static DownloadResult download(String downloadUrl,
                                          Path downloadedFile,
                                          ProgressMonitor progressMonitor,
                                          ChecksumVerifier checksumVerifier) throws IOException {
        HttpResponse<InputStream> response = sendFollowingRedirects(downloadUrl, Map.of(), null);
        try (InputStream inputStream = response.body()) {
            if (response.statusCode() != 200) {
                throw new IOException("Download failed with status " + response.statusCode() + ": " + downloadUrl);
            }

            // Get content length for progress tracking / upfront size rejection
            long contentLength = response.headers().firstValueAsLong("Content-Length").orElse(-1);
            if (contentLength > MAX_DOWNLOAD_BYTES) {
                throw new IOException("Remote file declares a size (" + contentLength +
                        " bytes) larger than the maximum allowed (" + MAX_DOWNLOAD_BYTES + " bytes): " + downloadUrl);
            }

            // Notify progress monitor about content length before starting
            if (progressMonitor instanceof ContentLengthAware) {
                ((ContentLengthAware) progressMonitor).setContentLength(contentLength);
            }

            // Ensure parent directory exists
            Files.createDirectories(downloadedFile.getParent());

            // Download with progress tracking and a hard size cap (archive/response-bomb guard)
            try (OutputStream fileOut = Files.newOutputStream(downloadedFile)) {
                byte[] buffer = new byte[8192];
                long downloaded = 0;
                int bytesRead;

                while ((bytesRead = inputStream.read(buffer)) != -1) {
                    progressMonitor.checkCancelled();
                    downloaded += bytesRead;
                    if (downloaded > MAX_DOWNLOAD_BYTES) {
                        throw new IOException("Download exceeds maximum allowed size (" +
                                MAX_DOWNLOAD_BYTES + " bytes): " + downloadUrl);
                    }
                    fileOut.write(buffer, 0, bytesRead);

                    // Update progress
                    if (contentLength > 0) {
                        double fraction = (double) downloaded / contentLength;
                        progressMonitor.reportProgress(fraction * 100, "Downloading...");
                    }
                }
            } catch (IOException e) {
                Files.deleteIfExists(downloadedFile);
                throw e;
            }

            if (checksumVerifier != null) {
                try {
                    checksumVerifier.verify(downloadedFile);
                } catch (IOException e) {
                    Files.deleteIfExists(downloadedFile);
                    throw e;
                }
            }

            return new DownloadResult(contentLength);
        }
    }

    /**
     * Result of {@link #fetchText}: the response body plus access to response headers
     * (e.g. GitHub's {@code Link} pagination header).
     */
    public static final class TextResult {
        private final String body;
        private final HttpHeaders headers;

        TextResult(String body, HttpHeaders headers) {
            this.body = body;
            this.headers = headers;
        }

        public String body() {
            return body;
        }

        public Optional<String> header(String name) {
            return headers.firstValue(name);
        }
    }

    /**
     * Fetches a small text/JSON resource (e.g. a GitHub/Open VSX/Maven Central API
     * response), applying the same SSRF, redirect, timeout, and size protections
     * as {@link #download}. Prefer this over ad-hoc {@code HttpURLConnection} calls.
     *
     * @param url the URL to fetch (must be HTTPS unless it targets localhost).
     * @param headers request headers to send (e.g. {@code Accept}, {@code Authorization}).
     */
    public static TextResult fetchText(String url, Map<String, String> headers) throws IOException {
        return fetchText(url, headers, null);
    }

    /**
     * Like {@link #fetchText(String, Map)}, but only forwards the {@code Authorization}
     * header to redirect targets whose host is in {@code authorizationAllowedHosts}
     * (e.g. GitHub's {@code GITHUB_TOKEN} must not leak to a host outside GitHub's
     * own domains). When {@code authorizationAllowedHosts} is {@code null}, the
     * header is forwarded to every validated hop.
     */
    public static TextResult fetchText(String url, Map<String, String> headers,
                                       Set<String> authorizationAllowedHosts) throws IOException {
        HttpResponse<InputStream> response = sendFollowingRedirects(url, headers, authorizationAllowedHosts);
        try (InputStream in = response.body()) {
            if (response.statusCode() != 200) {
                throw new IOException("Request failed with status " + response.statusCode() + ": " + url
                        + describeErrorResponse(response, in));
            }
            byte[] bytes = readBounded(in, MAX_TEXT_RESPONSE_BYTES, url);
            return new TextResult(new String(bytes, StandardCharsets.UTF_8), response.headers());
        }
    }

    /**
     * Builds a human-readable explanation for a non-200 API response: GitHub's rate-limit
     * reset time when the headers indicate one, otherwise the response body's JSON
     * {@code message} field (or the raw body, truncated) when present. Never throws — this
     * is best-effort diagnostic text appended to an already-failing request.
     */
    private static String describeErrorResponse(HttpResponse<InputStream> response, InputStream in) {
        try {
            if ("0".equals(response.headers().firstValue("X-RateLimit-Remaining").orElse(null))) {
                String resetHeader = response.headers().firstValue("X-RateLimit-Reset").orElse(null);
                String resetAt = resetHeader != null
                        ? java.time.Instant.ofEpochSecond(Long.parseLong(resetHeader)).toString()
                        : "later";
                return " — GitHub API rate limit exceeded, resets at " + resetAt
                        + ". Set the GITHUB_TOKEN environment variable to raise the limit (60/hour unauthenticated vs. 5000/hour authenticated).";
            }
            byte[] bytes = readBounded(in, 4096, "error response");
            if (bytes.length == 0) {
                return "";
            }
            String body = new String(bytes, StandardCharsets.UTF_8);
            try {
                var json = com.google.gson.JsonParser.parseString(body);
                if (json.isJsonObject() && json.getAsJsonObject().has("message")) {
                    return ": " + json.getAsJsonObject().get("message").getAsString();
                }
            } catch (RuntimeException ignored) {
                // Not JSON — fall through to raw body
            }
            return ": " + body.strip();
        } catch (Exception e) {
            return "";
        }
    }

    /**
     * Sends a GET request, manually following redirects (never relying on the
     * HTTP client's automatic redirect handling) so that every hop's target can
     * be validated against SSRF address-range rules, and so that sensitive
     * headers are only forwarded to allow-listed hosts.
     */
    private static HttpResponse<InputStream> sendFollowingRedirects(String initialUrl,
                                                                     Map<String, String> headers,
                                                                     Set<String> authorizationAllowedHosts) throws IOException {
        String currentUrl = initialUrl;
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            ValidatedTarget target = parseAndValidate(currentUrl);
            URI uri = target.uri();
            URI connectUri = target.pinnedAddress() != null
                    ? withPinnedAddress(uri, target.pinnedAddress())
                    : uri;

            HttpRequest.Builder requestBuilder = HttpRequest.newBuilder(connectUri)
                    .timeout(REQUEST_TIMEOUT)
                    .GET();
            if (target.pinnedAddress() != null) {
                requestBuilder.header("Host", hostHeaderValue(uri));
            }
            boolean hostAllowsAuthorization = authorizationAllowedHosts == null
                    || authorizationAllowedHosts.contains(uri.getHost());
            for (Map.Entry<String, String> header : headers.entrySet()) {
                if ("Authorization".equalsIgnoreCase(header.getKey()) && !hostAllowsAuthorization) {
                    LOG.debugf("Not forwarding Authorization header to non-allow-listed host: %s", uri.getHost());
                    continue;
                }
                requestBuilder.header(header.getKey(), header.getValue());
            }

            HttpClient client = target.pinnedAddress() != null
                    ? pinnedClientFor(uri.getHost())
                    : SHARED_CLIENT;
            HttpResponse<InputStream> response = sendWithTransientRetry(client, requestBuilder.build());

            int status = response.statusCode();
            if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
                Optional<String> location = response.headers().firstValue("Location");
                try {
                    response.body().close();
                } catch (IOException ignored) {
                }
                if (location.isEmpty()) {
                    throw new IOException("Redirect response without Location header: " + currentUrl);
                }
                currentUrl = uri.resolve(location.get()).toString();
                continue;
            }
            return response;
        }
        throw new IOException("Too many redirects (> " + MAX_REDIRECTS + ") for: " + initialUrl);
    }

    /** Short backoff schedule for transient upstream errors (502/503/504); one retry per entry. */
    private static final long[] TRANSIENT_RETRY_BACKOFF_MILLIS = {500, 1500};

    /**
     * Sends a request, retrying a transient upstream error (502/503/504 — e.g. a brief
     * GitHub API backend hiccup, confirmed to happen in practice and to clear itself within
     * seconds) a couple of times with a short backoff before giving up and returning the
     * last (failing) response to the caller as-is.
     */
    private static HttpResponse<InputStream> sendWithTransientRetry(HttpClient client, HttpRequest request)
            throws IOException {
        for (int attempt = 0; ; attempt++) {
            HttpResponse<InputStream> response;
            try {
                response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Request interrupted: " + request.uri(), e);
            }
            boolean transientError = isTransientServerError(response.statusCode());
            if (!transientError || attempt >= TRANSIENT_RETRY_BACKOFF_MILLIS.length) {
                return response;
            }
            try {
                response.body().close();
            } catch (IOException ignored) {
            }
            LOG.debugf("Transient status %d from %s, retrying in %dms", Integer.valueOf(response.statusCode()),
                    request.uri(), Long.valueOf(TRANSIENT_RETRY_BACKOFF_MILLIS[attempt]));
            try {
                Thread.sleep(TRANSIENT_RETRY_BACKOFF_MILLIS[attempt]);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Retry wait interrupted: " + request.uri(), e);
            }
        }
    }

    private static boolean isTransientServerError(int status) {
        return status == 502 || status == 503 || status == 504;
    }

    /**
     * Validates that a URL is safe to connect to: HTTPS only (plain HTTP is
     * permitted solely for an explicit {@code localhost}/loopback target, to
     * support local dev/test fixtures), and - unless it is such an explicit
     * localhost target - resolves to a public (non-private/loopback/link-local/
     * multicast) address.
     */
    private static ValidatedTarget parseAndValidate(String urlStr) throws IOException {
        URI uri;
        try {
            uri = URI.create(urlStr);
        } catch (IllegalArgumentException e) {
            throw new IOException("Invalid URL: " + urlStr, e);
        }
        String scheme = uri.getScheme();
        String host = uri.getHost();
        if (host == null) {
            throw new IOException("URL has no host: " + urlStr);
        }

        boolean explicitLocalhost = isExplicitLocalhost(host);
        if (!"https".equalsIgnoreCase(scheme) && !("http".equalsIgnoreCase(scheme) && explicitLocalhost)) {
            throw new IOException("Only https:// URLs are allowed (plain http:// is only permitted " +
                    "for localhost test fixtures): " + urlStr);
        }

        if (explicitLocalhost) {
            return new ValidatedTarget(uri, null);
        }

        InetAddress[] addresses;
        try {
            addresses = InetAddress.getAllByName(host);
        } catch (UnknownHostException e) {
            throw new IOException("Cannot resolve host: " + host, e);
        }
        for (InetAddress address : addresses) {
            if (isDisallowedAddress(address)) {
                throw new IOException("Refusing to connect to a private/internal address (" +
                        address.getHostAddress() + ") resolved for host: " + host);
            }
        }
        // Pin the connection to the first validated address: see the static initializer above
        // for why this is necessary (DNS-rebinding TOCTOU between this lookup and the one the
        // HTTP client would otherwise perform on its own when actually connecting).
        return new ValidatedTarget(uri, addresses[0]);
    }

    /**
     * Returns {@code uri} with its host replaced by the literal {@code address}, so that
     * connecting to it triggers no further DNS resolution. The scheme, port, path and query are
     * preserved; the original hostname is carried separately via {@link #hostHeaderValue} and
     * {@link #pinnedClientFor} so that the "Host" header and TLS SNI/certificate verification
     * still target the real hostname.
     *
     * <p>Built via the single-String {@link URI#URI(String)} constructor rather than the
     * component constructor: the component constructor treats {@code getRawPath()}/
     * {@code getRawQuery()} as unescaped input and re-quotes them, which escapes the
     * {@code %} of any percent-encoded character already present (e.g. a release tag's
     * {@code %2B} becomes {@code %252B}), breaking any URL whose path or query contains
     * one. Parsing a pre-assembled string instead leaves already-escaped sequences intact.</p>
     */
    private static URI withPinnedAddress(URI uri, InetAddress address) throws IOException {
        try {
            StringBuilder sb = new StringBuilder();
            sb.append(uri.getScheme()).append("://").append(address.getHostAddress());
            if (uri.getPort() != -1) {
                sb.append(':').append(uri.getPort());
            }
            if (uri.getRawPath() != null) {
                sb.append(uri.getRawPath());
            }
            if (uri.getRawQuery() != null) {
                sb.append('?').append(uri.getRawQuery());
            }
            return new URI(sb.toString());
        } catch (URISyntaxException e) {
            throw new IOException("Failed to pin connection to resolved address " +
                    address.getHostAddress() + " for " + uri, e);
        }
    }

    private static String hostHeaderValue(URI uri) {
        int port = uri.getPort();
        boolean isDefaultPort = port == -1 || port == 443;
        return isDefaultPort ? uri.getHost() : uri.getHost() + ":" + port;
    }

    /**
     * Builds an {@link HttpClient} whose TLS layer sends {@code hostname} as the SNI server name
     * and verifies the server certificate against it (the JDK's "HTTPS" endpoint identification
     * algorithm falls back to the requested SNI server name when the connection itself was made
     * to an IP literal), even though the underlying socket connects to a pinned IP address rather
     * than resolving {@code hostname} itself.
     */
    private static HttpClient pinnedClientFor(String hostname) {
        SSLParameters sslParameters = new SSLParameters();
        sslParameters.setServerNames(List.of(new SNIHostName(hostname)));
        sslParameters.setEndpointIdentificationAlgorithm("HTTPS");
        return HttpClient.newBuilder()
                .connectTimeout(CONNECT_TIMEOUT)
                .followRedirects(HttpClient.Redirect.NEVER)
                .sslParameters(sslParameters)
                .build();
    }

    private static boolean isExplicitLocalhost(String host) {
        String h = host.toLowerCase(Locale.ROOT);
        return h.equals("localhost") || h.equals("127.0.0.1") || h.equals("::1") || h.equals("[::1]");
    }

    /**
     * Rejects loopback, link-local, site-local (RFC1918), multicast, any-local,
     * and IPv6 unique-local (fc00::/7) addresses - covering 10.0.0.0/8,
     * 172.16.0.0/12, 192.168.0.0/16, 127.0.0.0/8, 169.254.0.0/16, ::1, fc00::/7,
     * and fe80::/10.
     */
    private static boolean isDisallowedAddress(InetAddress address) {
        if (address.isLoopbackAddress() || address.isLinkLocalAddress() || address.isSiteLocalAddress()
                || address.isMulticastAddress() || address.isAnyLocalAddress()) {
            return true;
        }
        byte[] bytes = address.getAddress();
        return bytes.length == 16 && (bytes[0] & 0xFE) == 0xFC; // fc00::/7 (unique local address)
    }

    private static byte[] readBounded(InputStream in, long maxBytes, String context) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        long total = 0;
        int read;
        while ((read = in.read(buffer)) != -1) {
            total += read;
            if (total > maxBytes) {
                throw new IOException("Response exceeds maximum allowed size (" + maxBytes + " bytes): " + context);
            }
            out.write(buffer, 0, read);
        }
        return out.toByteArray();
    }

    private static String sha256Hex(Path file) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IOException("SHA-256 algorithm not available", e);
        }
        try (InputStream in = Files.newInputStream(file)) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) != -1) {
                digest.update(buffer, 0, read);
            }
        }
        byte[] hash = digest.digest();
        StringBuilder sb = new StringBuilder(hash.length * 2);
        for (byte b : hash) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }
}
