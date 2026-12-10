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

import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;

import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

class GitHubAssetFetcherTest {

    // =========================================================================
    // GlobPattern.compile — regression coverage for a wildcard followed by a
    // literal suffix (e.g. a file extension), which a possessive quantifier
    // (introduced by commit 9a62fdfa for ReDoS hardening) silently broke: the
    // possessive "[^/]*+" consumes the suffix itself with no way to back off,
    // so the trailing literal can never match and every real-world
    // "name_*.ext"-style pattern stops matching anything.
    // =========================================================================

    @Test
    void globPattern_singleWildcardFollowedByLiteralSuffix_matches() {
        Pattern pattern = GitHubAssetFetcher.GlobPattern.compile(
                "OpenJDK25U-jdk_x64_windows_hotspot_*.zip");
        assertTrue(pattern.matcher("OpenJDK25U-jdk_x64_windows_hotspot_25.0.5.1_2.zip").matches());
    }

    @Test
    void globPattern_singleWildcardFollowedByLiteralSuffix_rejectsNonMatchingSuffix() {
        Pattern pattern = GitHubAssetFetcher.GlobPattern.compile(
                "OpenJDK25U-jdk_x64_windows_hotspot_*.zip");
        assertFalse(pattern.matcher("OpenJDK25U-jdk_x64_windows_hotspot_25.0.5.1_2.msi").matches());
    }

    @Test
    void globPattern_wildcardDoesNotCrossPathSeparators() {
        Pattern pattern = GitHubAssetFetcher.GlobPattern.compile("foo-*.zip");
        assertFalse(pattern.matcher("foo-a/b.zip").matches());
    }

    @Test
    void globPattern_doubleWildcardCrossesPathSeparators() {
        Pattern pattern = GitHubAssetFetcher.GlobPattern.compile("foo-**.zip");
        assertTrue(pattern.matcher("foo-a/b.zip").matches());
    }

    @Test
    void globPattern_questionMarkMatchesExactlyOneCharacter() {
        Pattern pattern = GitHubAssetFetcher.GlobPattern.compile("jdk-21.0.?+10.zip");
        assertTrue(pattern.matcher("jdk-21.0.9+10.zip").matches());
        assertFalse(pattern.matcher("jdk-21.0.99+10.zip").matches());
    }

    @Test
    void globPattern_literalDotIsNotAWildcard() {
        Pattern pattern = GitHubAssetFetcher.GlobPattern.compile("a.b");
        assertTrue(pattern.matcher("a.b").matches());
        assertFalse(pattern.matcher("axb").matches());
    }

    @Test
    void globPattern_rejectsPatternExceedingMaxLength() {
        String tooLong = "a".repeat(257);
        assertThrows(IllegalArgumentException.class, () -> GitHubAssetFetcher.GlobPattern.compile(tooLong));
    }

    // =========================================================================
    // AssetMatcher — the actual matcher used against GitHub release asset JSON,
    // exercised with the real patterns shipped in extensions/java's jdk17/21/25
    // installer.json (Windows x64 variant) and real Adoptium asset names.
    // =========================================================================

    @Test
    void assetMatcher_globPattern_matchesRealTemurinWindowsAssetName() {
        var matcher = new GitHubAssetFetcher.AssetMatcher("OpenJDK25U-jdk_x64_windows_hotspot_*.zip");
        assertTrue(matcher.apply(assetNamed("OpenJDK25U-jdk_x64_windows_hotspot_25.0.5.1_2.zip")));
    }

    @Test
    void assetMatcher_globPattern_rejectsSiblingAssetWithDifferentExtension() {
        var matcher = new GitHubAssetFetcher.AssetMatcher("OpenJDK25U-jdk_x64_windows_hotspot_*.zip");
        assertFalse(matcher.apply(assetNamed("OpenJDK25U-jdk_x64_windows_hotspot_25.0.5.1_2.msi")));
        assertFalse(matcher.apply(assetNamed("OpenJDK25U-debugimage_x64_windows_hotspot_25.0.5.1_2.zip")));
    }

    @Test
    void assetMatcher_substringPattern_isCaseInsensitive() {
        var matcher = new GitHubAssetFetcher.AssetMatcher("windows");
        assertTrue(matcher.apply(assetNamed("OpenJDK25U-jdk_x64_WINDOWS_hotspot_25.0.5.1_2.msi")));
    }

    private static JsonObject assetNamed(String name) {
        JsonObject asset = new JsonObject();
        asset.addProperty("name", name);
        return asset;
    }

    // =========================================================================
    // ReleaseMatcher — prerelease filter plus optional tag glob, as used to pick
    // the right GA release (e.g. "jdk-25.0.5.1+2") out of a release list.
    // =========================================================================

    @Test
    void releaseMatcher_matchesNonPrereleaseByDefault() {
        var matcher = new GitHubAssetFetcher.ReleaseMatcher(false);
        assertTrue(matcher.apply(releaseWith("jdk-25.0.5.1+2", false)));
        assertFalse(matcher.apply(releaseWith("jdk-25.0.5.1+2", true)));
    }

    @Test
    void releaseMatcher_withTagGlob_matchesOnlyTagsThatMatch() {
        var matcher = new GitHubAssetFetcher.ReleaseMatcher(false, "jdk-25.*");
        assertTrue(matcher.apply(releaseWith("jdk-25.0.5.1+2", false)));
        assertFalse(matcher.apply(releaseWith("jdk-21.0.9+10", false)));
    }

    private static JsonObject releaseWith(String tagName, boolean prerelease) {
        JsonObject release = new JsonObject();
        release.addProperty("tag_name", tagName);
        release.addProperty("prerelease", prerelease);
        return release;
    }
}
