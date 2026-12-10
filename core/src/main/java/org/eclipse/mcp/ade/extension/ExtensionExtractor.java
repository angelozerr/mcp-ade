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
package org.eclipse.mcp.ade.extension;

import org.jboss.logging.Logger;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Utility to extract extension sources (folder, ZIP, JAR) to a target directory.
 */
public class ExtensionExtractor {

    private static final Logger LOG = Logger.getLogger(ExtensionExtractor.class);

    /** Maximum total uncompressed size accepted from a single extension archive (archive-bomb guard). */
    private static final long MAX_TOTAL_UNCOMPRESSED_BYTES = 1_073_741_824L; // 1 GB

    /** Maximum number of entries accepted from a single extension archive (archive-bomb guard). */
    private static final int MAX_ENTRY_COUNT = 100_000;

    /** Maximum uncompressed/compressed ratio accepted for a single entry (archive-bomb guard). */
    private static final long MAX_COMPRESSION_RATIO = 100L;

    public enum SourceType {
        FOLDER,
        ZIP,
        JAR
    }

    private ExtensionExtractor() {
    }

    /**
     * Detect the type of the source path.
     */
    public static SourceType detectType(Path source) {
        if (Files.isDirectory(source)) {
            return SourceType.FOLDER;
        }
        String name = source.getFileName().toString().toLowerCase();
        if (name.endsWith(".jar")) {
            return SourceType.JAR;
        }
        return SourceType.ZIP;
    }

    /**
     * Extract or copy the source to the target directory.
     * For folders: recursive copy.
     * For ZIP/JAR: extract contents.
     */
    public static void extract(Path source, Path targetDir) throws IOException {
        SourceType type = detectType(source);
        switch (type) {
            case FOLDER:
                copyDirectory(source, targetDir);
                break;
            case ZIP:
            case JAR:
                extractArchive(source, targetDir);
                break;
        }
        LOG.infof("Extracted %s (%s) to %s", source, type, targetDir);
    }

    private static void copyDirectory(Path source, Path targetDir) throws IOException {
        Files.createDirectories(targetDir);
        Files.walkFileTree(source, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                Path targetPath = targetDir.resolve(source.relativize(dir));
                Files.createDirectories(targetPath);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Path targetPath = targetDir.resolve(source.relativize(file));
                Files.copy(file, targetPath, StandardCopyOption.REPLACE_EXISTING);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private static void extractArchive(Path archivePath, Path targetDir) throws IOException {
        Files.createDirectories(targetDir);
        try (InputStream fis = Files.newInputStream(archivePath);
             ZipInputStream zis = new ZipInputStream(fis)) {
            ZipEntry entry;
            int entryCount = 0;
            long totalUncompressedBytes = 0;
            while ((entry = zis.getNextEntry()) != null) {
                entryCount++;
                if (entryCount > MAX_ENTRY_COUNT) {
                    throw new IOException("Archive contains too many entries (> " + MAX_ENTRY_COUNT + "): " + archivePath);
                }

                Path entryPath = targetDir.resolve(entry.getName()).normalize();
                // Security: prevent zip slip
                if (!entryPath.startsWith(targetDir)) {
                    throw new IOException("Zip entry outside target directory: " + entry.getName());
                }
                if (entry.isDirectory()) {
                    Files.createDirectories(entryPath);
                } else {
                    Files.createDirectories(entryPath.getParent());
                    long compressedSize = entry.getCompressedSize();
                    long written = 0;
                    byte[] buffer = new byte[8192];
                    int read;
                    try (java.io.OutputStream out = Files.newOutputStream(entryPath)) {
                        while ((read = zis.read(buffer)) != -1) {
                            written += read;
                            totalUncompressedBytes += read;
                            if (totalUncompressedBytes > MAX_TOTAL_UNCOMPRESSED_BYTES) {
                                throw new IOException("Archive exceeds maximum total uncompressed size (" +
                                        MAX_TOTAL_UNCOMPRESSED_BYTES + " bytes): " + archivePath);
                            }
                            if (compressedSize > 0 && written > compressedSize * MAX_COMPRESSION_RATIO) {
                                throw new IOException("Archive entry '" + entry.getName() +
                                        "' exceeds maximum compression ratio (" + MAX_COMPRESSION_RATIO + "x)");
                            }
                            out.write(buffer, 0, read);
                        }
                    }
                }
                zis.closeEntry();
            }
        } catch (IOException e) {
            deleteQuietly(targetDir);
            throw e;
        }
    }

    /**
     * Best-effort recursive delete of partially extracted output after an
     * extraction is aborted (e.g. archive-bomb guard tripped).
     */
    private static void deleteQuietly(Path path) {
        if (path == null || !Files.exists(path)) {
            return;
        }
        try {
            Files.walkFileTree(path, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    Files.delete(file);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path dir, IOException exc) throws IOException {
                    Files.delete(dir);
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            LOG.warnf(e, "Failed to clean up partial extraction: %s", path);
        }
    }
}
