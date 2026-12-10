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

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * Utility class to fetch the download URL of a GitHub asset from the releases of a given repository.
 *
 * <p>This class queries the GitHub API to retrieve the list of releases and selects an asset
 * based on customizable filtering criteria using {@link Function} filters.</p>
 */
public class GitHubAssetFetcher implements AssetFetcher {

    /**
     * Default filter that matches only non-prerelease releases.
     */
    public static final Function<JsonObject, Boolean> RELEASE_MATCHER = new ReleaseMatcher(false);

    /**
     * Filter that matches only prerelease releases.
     */
    public static final Function<JsonObject, Boolean> PRERELEASE_MATCHER = new ReleaseMatcher(true);

    /**
     * Implementation of {@link Function} to filter releases based on whether they are prereleases.
     */
    public static class ReleaseMatcher implements Function<JsonObject, Boolean> {

        private final boolean prerelease;
        private final Pattern tagPattern;

        public ReleaseMatcher(boolean prerelease) {
            this(prerelease, null);
        }

        public ReleaseMatcher(boolean prerelease, String tagGlob) {
            this.prerelease = prerelease;
            this.tagPattern = tagGlob != null ? GlobPattern.compile(tagGlob) : null;
        }

        @Override
        public Boolean apply(JsonObject release) {
            if (prerelease != getBoolean(release, "prerelease")) {
                return false;
            }
            if (tagPattern != null) {
                String tagName = release.has("tag_name") ? release.get("tag_name").getAsString() : "";
                return tagPattern.matcher(tagName).matches();
            }
            return true;
        }
    }

    /**
     * Implementation of {@link Function} to filter assets (files) within a release
     * by either a simple substring match or a glob pattern.
     */
    public static class AssetMatcher implements Function<JsonObject, Boolean> {

        private final String assetPattern;
        private final Pattern globPattern;

        /**
         * Constructs an asset filter using either a simple substring or glob pattern.
         *
         * <p>If the pattern contains '*', it is treated as a glob pattern, otherwise as a substring.</p>
         *
         * @param assetPattern the pattern to match asset names against (glob or substring)
         */
        public AssetMatcher(String assetPattern) {
            if (assetPattern.contains("*")) {
                this.assetPattern = null;
                this.globPattern = GlobPattern.compile(assetPattern);
            } else {
                this.assetPattern = assetPattern;
                this.globPattern = null;
            }
        }

        /**
         * Applies the filter to a given asset JSON object.
         *
         * @param asset the JSON object representing an asset (file) in the release
         * @return true if the asset name matches the filter pattern, false otherwise
         */
        @Override
        public Boolean apply(JsonObject asset) {
            String name = asset.get("name").getAsString();
            if (globPattern != null) {
                return globPattern.matcher(name).matches();
            }
            if (assetPattern != null) {
                return name.toLowerCase().contains(assetPattern.toLowerCase());
            }
            return false;
        }
    }

    /**
     * Converts a simple glob pattern (as used in installer config for
     * {@code tagGlob}/{@code assetPattern}) into a regex.
     *
     * <p>Every character that is not a glob metacharacter is escaped before being
     * passed to {@link Pattern#compile}, preventing regex injection. {@code ?}
     * matches exactly one non-separator character, {@code *} matches a (greedy)
     * run of non-separator characters, and {@code **} matches any sequence
     * including separators. Quantifiers must be greedy (not possessive) so that a
     * literal suffix after a wildcard (e.g. {@code "foo_*.zip"}) can still match —
     * a possessive quantifier would consume the suffix itself with no way to back
     * off, so the match would always fail. Inputs here (filenames/tags, pattern
     * capped at {@value #MAX_GLOB_LENGTH} chars) are far too short for greedy
     * backtracking on a single wildcard segment to be a performance concern. The
     * input length is capped to guard against pathological patterns.</p>
     */
    static final class GlobPattern {

        private static final int MAX_GLOB_LENGTH = 256;

        private GlobPattern() {
        }

        static Pattern compile(String glob) {
            if (glob == null || glob.length() > MAX_GLOB_LENGTH) {
                throw new IllegalArgumentException("Glob pattern is null or exceeds the maximum length of " +
                        MAX_GLOB_LENGTH + " characters: " + glob);
            }
            StringBuilder regex = new StringBuilder(glob.length() + 8);
            regex.append("\\A");
            int i = 0;
            int n = glob.length();
            while (i < n) {
                char c = glob.charAt(i);
                if (c == '*') {
                    if (i + 1 < n && glob.charAt(i + 1) == '*') {
                        regex.append(".*");
                        i += 2;
                    } else {
                        regex.append("[^/]*");
                        i++;
                    }
                } else if (c == '?') {
                    regex.append("[^/]");
                    i++;
                } else if ("\\.+()[]{}|^$".indexOf(c) >= 0) {
                    regex.append('\\').append(c);
                    i++;
                } else {
                    regex.append(c);
                    i++;
                }
            }
            regex.append("\\z");
            return Pattern.compile(regex.toString());
        }
    }

    /**
     * Hosts allowed to receive the {@code GITHUB_TOKEN} via {@code Authorization}.
     * GitHub release asset downloads redirect to {@code objects.githubusercontent.com};
     * the token must never be forwarded to any other host, even across a redirect.
     */
    private static final Set<String> GITHUB_TOKEN_ALLOWED_HOSTS =
            Set.of("api.github.com", "github.com", "objects.githubusercontent.com");

    private final String owner;
    private final String repository;

    /**
     * Constructs a GitHubAssetFetcher for a given repository owner and name.
     *
     * @param owner the GitHub repository owner
     * @param repository the GitHub repository name
     */
    public GitHubAssetFetcher(String owner, String repository) {
        this.owner = owner;
        this.repository = repository;
    }

    /**
     * Marker thrown by {@link #findAssetInPages} to signal that a page of a release's assets
     * failed to load, as opposed to having loaded successfully with no matching asset. Carries
     * no message: the real cause was already reported via {@code reporter.setText} by
     * {@link #fetchReleasesPage} before this is thrown.
     */
    private static final class AssetPageFetchFailedException extends RuntimeException {
        AssetPageFetchFailedException() {
            super(null, null, false, false);
        }
    }

    /**
     * Finds the download URL for an asset in the latest non-prerelease release matching the given asset filter.
     *
     * @param assetMatcher the filter to select the desired asset
     * @param reporter an object to report progress or status messages
     * @return the download URL of the matching asset, or null if none found
     */
    public String getDownloadUrl(Function<JsonObject, Boolean> assetMatcher,
                                           Reporter reporter) {
        return getDownloadUrl(RELEASE_MATCHER, assetMatcher, reporter);
    }

    /**
     * Finds the download URL for an asset in the latest release matching the given release filter
     * and asset filter.
     *
     * @param releaseMatcher the filter to select the desired release (e.g. prerelease or not)
     * @param assetMatcher the filter to select the desired asset within the release
     * @param reporter an object to report progress or status messages
     * @return the download URL of the matching asset, or null if none found
     */
    @Override
    public String getDownloadUrl(Function<JsonObject, Boolean> releaseMatcher,
                                           Function<JsonObject, Boolean> assetMatcher,
                                           Reporter reporter) {
        try {
            String token = resolveToken();
            reporter.setText(token != null && !token.isEmpty()
                    ? "> Using authenticated GitHub API (token configured, 5000 requests/hour)"
                    : "> Using unauthenticated GitHub API (no token configured, 60 requests/hour)");

            // Each release in the list response embeds its full assets array, so a larger
            // per_page blows up response size fast (measured: ~5MB at 10, ~15MB at 30, ~46MB
            // at GitHub's hard cap of 100 for a repo like adoptium/temurin25-binaries) — 100
            // exceeds DownloadUtils' 20MB response-size guard. 30 keeps comfortable headroom
            // under that cap while still cutting the number of paginated calls substantially
            // compared to the previous per_page=10.
            String nextUrl = "https://api.github.com/repos/" + owner + "/" + repository + "/releases?per_page=30";
            while (nextUrl != null) {
                reporter.setText("> Loading GitHub releases: " + nextUrl);
                String[] linkHeader = new String[1];
                JsonArray page = fetchReleasesPage(nextUrl, linkHeader, reporter, token);
                if (page == null) {
                    return null;
                }
                for (JsonElement releaseElem : page) {
                    JsonObject release = releaseElem.getAsJsonObject();
                    if (!releaseMatcher.apply(release)) {
                        continue;
                    }
                    String tagName = release.has("tag_name") ? release.get("tag_name").getAsString() : "?";
                    reporter.setText("> Checking release: " + tagName);
                    String assetsUrl = release.has("assets_url") ? release.get("assets_url").getAsString() : null;
                    String found;
                    try {
                        found = findAssetInPages(assetsUrl, assetMatcher, reporter, token);
                    } catch (AssetPageFetchFailedException e) {
                        // A page of this release's assets failed to load (network error, rate
                        // limit, ...) — abort the whole search instead of silently treating it
                        // like "no match in this release" and moving on, which would waste more
                        // API calls and ultimately surface a misleading "No asset found" instead
                        // of the real cause (already recorded via reporter.setText by
                        // fetchReleasesPage's catch block).
                        return null;
                    }
                    if (found != null) {
                        return found;
                    }
                }
                nextUrl = parseNextUrl(linkHeader[0]);
            }
            reporter.setText("No asset found to download....");
        }
        catch(Exception e) {
            reporter.setText("Error while searching GitHub asset", e);
        }
        return null;
    }

    /**
     * Searches all pages of a release's assets endpoint for a matching asset.
     *
     * @param assetsUrl the assets_url from the release JSON (without per_page)
     * @param assetMatcher the filter to select the desired asset
     * @param reporter an object to report progress or status messages
     * @return the browser_download_url of the matching asset, or null if not found
     */
    private String findAssetInPages(String assetsUrl, Function<JsonObject, Boolean> assetMatcher, Reporter reporter,
                                     String token) {
        if (assetsUrl == null) {
            return null;
        }
        String nextUrl = assetsUrl + "?per_page=100";
        while (nextUrl != null) {
            String[] linkHeader = new String[1];
            JsonArray assetsPage = fetchReleasesPage(nextUrl, linkHeader, reporter, token);
            if (assetsPage == null) {
                throw new AssetPageFetchFailedException();
            }
            for (JsonElement assetElem : assetsPage) {
                JsonObject asset = assetElem.getAsJsonObject();
                if (assetMatcher.apply(asset)) {
                    String downloadUrl = asset.get("browser_download_url").getAsString();
                    reporter.setText("Asset found " + downloadUrl);
                    return downloadUrl;
                }
            }
            nextUrl = parseNextUrl(linkHeader[0]);
        }
        return null;
    }

    /**
     * Fetches one page of releases from the GitHub API.
     *
     * @param urlStr the page URL (including per_page and page params)
     * @param linkHeader a one-element array filled with the raw Link response header
     * @param reporter an object to report progress or status messages
     * @param token the GitHub token to authenticate with, or {@code null}/empty for none
     * @return the JSON array of releases for this page, or null if an error occurred
     */
    private JsonArray fetchReleasesPage(String urlStr, String[] linkHeader, Reporter reporter, String token) {
        try {
            Map<String, String> headers = new LinkedHashMap<>();
            headers.put("Accept", "application/vnd.github+json");
            headers.put("User-Agent", "mcp-ade");
            if (token != null && !token.isEmpty()) {
                headers.put("Authorization", "Bearer " + token);
            }
            // The token (if any) is only ever forwarded to GitHub's own hosts, even
            // if a redirect hop would otherwise point somewhere else.
            DownloadUtils.TextResult result = DownloadUtils.fetchText(urlStr, headers, GITHUB_TOKEN_ALLOWED_HOSTS);
            linkHeader[0] = result.header("Link").orElse(null);
            return JsonParser.parseString(result.body()).getAsJsonArray();
        } catch (IOException | RuntimeException e) {
            reporter.setText("Error while loading GitHub releases: ", e);
        }
        return null;
    }

    /**
     * Resolves the GitHub token: the admin-configured {@code github.token} setting takes
     * priority, falling back to the {@code GITHUB_TOKEN} environment variable. {@link
     * org.eclipse.mcp.ade.configuration.ApplicationConfiguration} is a CDI bean, but this
     * class is a plain POJO constructed directly from installer JSON with no DI — so the
     * bean is looked up on demand via Arc, the same bridge pattern already used elsewhere
     * (e.g. {@code ActivityAdminResource}) to reach CDI beans from non-managed code.
     */
    private static String resolveToken() {
        try {
            var config = io.quarkus.arc.Arc.container()
                    .instance(org.eclipse.mcp.ade.configuration.ApplicationConfiguration.class).get();
            if (config != null) {
                String token = config.getGithubToken();
                if (token != null) {
                    return token;
                }
            }
        } catch (RuntimeException e) {
            // Arc container not available (e.g. outside a running Quarkus app) — fall back to env var.
        }
        return System.getenv("GITHUB_TOKEN");
    }

    /**
     * Parses the URL for the next page from a GitHub Link response header.
     *
     * @param linkHeader the raw Link header value, e.g. {@code <url>; rel="next", <url>; rel="last"}
     * @return the next page URL, or null if there is no next page
     */
    private static String parseNextUrl(String linkHeader) {
        if (linkHeader == null) {
            return null;
        }
        for (String part : linkHeader.split(",")) {
            part = part.trim();
            if (part.endsWith("; rel=\"next\"")) {
                int start = part.indexOf('<');
                int end = part.indexOf('>');
                if (start >= 0 && end > start) {
                    return part.substring(start + 1, end);
                }
            }
        }
        return null;
    }

    /**
     * Helper to get boolean from JSON object.
     */
    private static boolean getBoolean(JsonObject obj, String property) {
        if (!obj.has(property)) {
            return false;
        }
        var element = obj.get(property);
        return element != null && element.isJsonPrimitive() && element.getAsBoolean();
    }
}
