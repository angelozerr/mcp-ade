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
package org.eclipse.mcp.ade.security;

import java.net.URI;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Shared path-safety helpers. Every filesystem operation driven by an
 * external identifier (extension id, server id, test name, upload file name)
 * or an external URI (file edits, trace export, contribution bundles) must
 * go through this class instead of concatenating/resolving paths directly.
 */
public final class PathPolicy {

    /** Conservative identifier charset: letters, digits, dot, dash, underscore. No separators, no "..". */
    private static final Pattern SAFE_IDENTIFIER = Pattern.compile("[A-Za-z0-9._-]{1,128}");

    private PathPolicy() {
    }

    /**
     * Validates an externally supplied identifier (extensionId, serverId,
     * runtimeId, testName, ...) that will be used as a single path segment.
     *
     * @throws SecurityException if the identifier is empty, too long, contains
     *                           a path separator, or is {@code "."}/{@code ".."}.
     */
    public static String requireSafeIdentifier(String id, String fieldName) {
        if (id == null || id.isEmpty() || id.equals(".") || id.equals("..") || !SAFE_IDENTIFIER.matcher(id).matches()) {
            throw new SecurityException("Invalid " + fieldName + ": '" + id +
                    "' (expected 1-128 characters matching [A-Za-z0-9._-])");
        }
        return id;
    }

    /**
     * Asserts that {@code candidate} resolves inside {@code root} once both are
     * normalized to absolute paths, rejecting {@code ..} traversal and absolute
     * overrides. Does not require either path to exist; callers that need
     * symlink-escape protection should additionally canonicalize existing
     * parent directories with {@link Path#toRealPath}.
     *
     * @return the normalized, absolute candidate path.
     * @throws SecurityException if {@code candidate} escapes {@code root}.
     */
    public static Path requireContained(Path root, Path candidate) {
        Path realRoot = root.toAbsolutePath().normalize();
        Path realCandidate = candidate.toAbsolutePath().normalize();
        if (!realCandidate.equals(realRoot) && !realCandidate.startsWith(realRoot)) {
            throw new SecurityException("Path escapes allowed root '" + realRoot + "': " + realCandidate);
        }
        return realCandidate;
    }

    /**
     * Resolves a single, externally supplied child segment against {@code root}
     * and asserts containment. Prefer this over {@code root.resolve(child)}
     * whenever {@code child} is not a trusted, hardcoded literal.
     */
    public static Path resolveContained(Path root, String childSegment) {
        return requireContained(root, root.resolve(childSegment));
    }

    /**
     * Resolves a {@code file://} URI to a filesystem path and asserts it falls
     * within one of the given allowed roots (e.g. open workspace roots).
     *
     * @throws SecurityException if the URI is not a {@code file} URI or falls
     *                           outside every allowed root.
     */
    public static Path requireFileUriContained(URI uri, List<Path> allowedRoots) {
        if (uri.getScheme() == null || !uri.getScheme().equalsIgnoreCase("file")) {
            throw new SecurityException("Only file:// URIs are allowed: " + uri);
        }
        Path candidate = Path.of(uri).toAbsolutePath().normalize();
        for (Path root : allowedRoots) {
            Path realRoot = root.toAbsolutePath().normalize();
            if (candidate.equals(realRoot) || candidate.startsWith(realRoot)) {
                return candidate;
            }
        }
        throw new SecurityException("Path is outside every open workspace root: " + candidate);
    }

    /**
     * Slugifies free-form external text (e.g. a trace export test name) into a
     * value safe to use as a single path segment, instead of rejecting it
     * outright. Non-matching characters are replaced with {@code _}; the
     * result is truncated and never empty.
     */
    public static String slugify(String text, int maxLength) {
        if (text == null || text.isEmpty()) {
            return "unnamed";
        }
        String slug = text.replaceAll("[^A-Za-z0-9._-]", "_");
        if (slug.equals(".") || slug.equals("..")) {
            slug = "_";
        }
        return slug.length() > maxLength ? slug.substring(0, maxLength) : slug;
    }
}
