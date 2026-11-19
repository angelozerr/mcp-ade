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

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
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
            this.tagPattern = tagGlob != null ? compileGlobToRegex(tagGlob) : null;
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

        private static Pattern compileGlobToRegex(String glob) {
            String regex = glob
                    .replace(".", "\\.")
                    .replace("*", ".*");
            return Pattern.compile(regex);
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
                this.globPattern = compileGlobToRegex(assetPattern);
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

        /**
         * Converts a simple glob pattern to a compiled regular expression.
         *
         * <p>Currently supports only '*' as a wildcard matching any sequence of characters.</p>
         *
         * @param glob the glob pattern to convert
         * @return the compiled regex {@link Pattern}
         */
        private static Pattern compileGlobToRegex(String glob) {
            // Escape '.' and replace '*' with '.*' for regex matching
            String regex = glob
                    .replace(".", "\\.")    // Escape dot character
                    .replace("*", ".*");    // Replace '*' with regex wildcard
            return Pattern.compile(regex);
        }
    }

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
            String nextUrl = "https://api.github.com/repos/" + owner + "/" + repository + "/releases?per_page=100";
            while (nextUrl != null) {
                reporter.setText("> Loading GitHub releases: " + nextUrl);
                String[] linkHeader = new String[1];
                JsonArray page = fetchReleasesPage(nextUrl, linkHeader, reporter);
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
                    String found = findAssetInPages(assetsUrl, assetMatcher, reporter);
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
    private String findAssetInPages(String assetsUrl, Function<JsonObject, Boolean> assetMatcher, Reporter reporter) {
        if (assetsUrl == null) {
            return null;
        }
        String nextUrl = assetsUrl + "?per_page=100";
        while (nextUrl != null) {
            String[] linkHeader = new String[1];
            JsonArray assetsPage = fetchReleasesPage(nextUrl, linkHeader, reporter);
            if (assetsPage == null) {
                return null;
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
     * @return the JSON array of releases for this page, or null if an error occurred
     */
    private JsonArray fetchReleasesPage(String urlStr, String[] linkHeader, Reporter reporter) {
        try {
            URL url = new URL(urlStr);
            HttpURLConnection conn = (HttpURLConnection) url.openConnection();
            try {
                conn.setRequestMethod("GET");
                conn.setRequestProperty("Accept", "application/vnd.github+json");
                conn.setRequestProperty("User-Agent", "mcp-ade");
                String token = System.getenv("GITHUB_TOKEN");
                if (token != null && !token.isEmpty()) {
                    conn.setRequestProperty("Authorization", "Bearer " + token);
                }
                int responseCode = conn.getResponseCode();
                if (responseCode != 200) {
                    throw new RuntimeException("GitHub API returned HTTP " + responseCode);
                }
                linkHeader[0] = conn.getHeaderField("Link");
                try (BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream()))) {
                    StringBuilder sb = new StringBuilder();
                    String line;
                    while ((line = br.readLine()) != null) {
                        sb.append(line);
                    }
                    return JsonParser.parseString(sb.toString()).getAsJsonArray();
                }
            } finally {
                conn.disconnect();
            }
        }
        catch(Exception e) {
            reporter.setText("Error while loading GitHub releases: ", e);
        }
        return null;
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
