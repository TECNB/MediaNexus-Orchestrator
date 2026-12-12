package com.medianexus.orchestrator.service.organization;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

public record LibraryOrganizationPlan(
        String targetDirectory,
        List<RenameOperation> renames,
        List<MoveOperation> moves,
        List<DeleteOperation> deletions,
        Set<String> expectedTargetNames,
        Set<String> cleanupExcludedDirectories,
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        Publication publication
) {
    public LibraryOrganizationPlan(String targetDirectory, List<RenameOperation> renames, List<MoveOperation> moves,
                                   List<DeleteOperation> deletions, Set<String> expectedTargetNames,
                                   Set<String> cleanupExcludedDirectories) {
        this(targetDirectory, renames, moves, deletions, expectedTargetNames, cleanupExcludedDirectories, null);
    }

    public record Publication(String stagingDirectory, List<Entry> entries) {
        public Publication {
            entries = List.copyOf(entries);
        }
    }

    public record Entry(int ordinal, String sourcePath, String targetName, long bytes, Integer episode,
                        String kind, String reason) {}

    public static LibraryOrganizationPlan publish(String stagingDirectory, String targetDirectory, List<Entry> entries) {
        Set<String> expected = new LinkedHashSet<>();
        for (Entry entry : entries) {
            if (entry.targetName() != null) expected.add(entry.targetName());
        }
        return new LibraryOrganizationPlan(targetDirectory, List.of(), List.of(), List.of(), expected, Set.of(),
                new Publication(stagingDirectory, entries));
    }

    public LibraryOrganizationPlan {
        targetDirectory = requirePath(targetDirectory, "targetDirectory");
        renames = List.copyOf(Objects.requireNonNull(renames, "renames"));
        moves = List.copyOf(Objects.requireNonNull(moves, "moves"));
        deletions = List.copyOf(Objects.requireNonNull(deletions, "deletions"));
        expectedTargetNames = Set.copyOf(Objects.requireNonNull(expectedTargetNames, "expectedTargetNames"));
        cleanupExcludedDirectories = Set.copyOf(Objects.requireNonNull(
                cleanupExcludedDirectories,
                "cleanupExcludedDirectories"
        ));
    }

    public static LibraryOrganizationPlan fromGroupedOperations(
            String targetDirectory,
            Map<String, Map<String, String>> renamesByDirectory,
            Map<String, List<String>> movesByDirectory,
            Map<String, List<String>> deletionsByDirectory,
            Set<String> expectedTargetNames,
            Set<String> cleanupExcludedDirectories
    ) {
        List<RenameOperation> renames = new ArrayList<>();
        renamesByDirectory.forEach((directory, entries) -> entries.forEach((sourceName, targetName) ->
                renames.add(new RenameOperation(join(directory, sourceName), targetName))));

        List<MoveOperation> moves = new ArrayList<>();
        movesByDirectory.forEach((directory, names) -> names.forEach(name ->
                moves.add(new MoveOperation(join(directory, name), targetDirectory))));

        List<DeleteOperation> deletions = new ArrayList<>();
        deletionsByDirectory.forEach((directory, names) -> names.forEach(name ->
                deletions.add(new DeleteOperation(join(directory, name)))));

        return new LibraryOrganizationPlan(
                targetDirectory,
                renames,
                moves,
                deletions,
                new LinkedHashSet<>(expectedTargetNames),
                new LinkedHashSet<>(cleanupExcludedDirectories)
        );
    }

    /** 字幕源路径及祖先目录不能被整目录删除，缓存暂时不可见时也不清理这些目录。 */
    public LibraryOrganizationPlan preservingSourceFiles(Set<String> sourcePaths) {
        Set<String> protectedPaths = new LinkedHashSet<>();
        Set<String> excludedDirectories = new LinkedHashSet<>(cleanupExcludedDirectories);
        String root = normalizePath(targetDirectory);
        for (String sourcePath : sourcePaths) {
            String path = normalizePath(sourcePath);
            protectedPaths.add(path);
            String parent = parentPath(path);
            while (parent.startsWith(root + "/")) {
                protectedPaths.add(parent);
                excludedDirectories.add(parent);
                parent = parentPath(parent);
            }
        }
        List<DeleteOperation> safeDeletions = deletions.stream()
                .filter(operation -> !protectedPaths.contains(normalizePath(operation.path())))
                .toList();
        return new LibraryOrganizationPlan(targetDirectory, renames, moves, safeDeletions,
                expectedTargetNames, excludedDirectories, publication);
    }

    public record RenameOperation(String sourcePath, String targetName) {

        public RenameOperation {
            sourcePath = requirePath(sourcePath, "sourcePath");
            targetName = requireName(targetName, "targetName");
        }

        public String targetPath() {
            return join(parentPath(sourcePath), targetName);
        }
    }

    public record MoveOperation(String sourcePath, String targetDirectory) {

        public MoveOperation {
            sourcePath = requirePath(sourcePath, "sourcePath");
            targetDirectory = requirePath(targetDirectory, "targetDirectory");
        }
    }

    public record DeleteOperation(String path) {

        public DeleteOperation {
            path = requirePath(path, "path");
        }
    }

    public static String normalizePath(String path) {
        String normalized = requirePath(path, "path").replaceAll("/{2,}", "/");
        if (!normalized.startsWith("/")) {
            normalized = "/" + normalized;
        }
        return normalized.length() > 1 && normalized.endsWith("/")
                ? normalized.substring(0, normalized.length() - 1)
                : normalized;
    }

    public static String join(String parent, String name) {
        return normalizePath(normalizePath(parent) + "/" + requireName(name, "name"));
    }

    public static String parentPath(String path) {
        String normalized = normalizePath(path);
        int separator = normalized.lastIndexOf('/');
        return separator <= 0 ? "/" : normalized.substring(0, separator);
    }

    public static String fileName(String path) {
        String normalized = normalizePath(path);
        int separator = normalized.lastIndexOf('/');
        return separator < 0 ? normalized : normalized.substring(separator + 1);
    }

    private static String requirePath(String path, String fieldName) {
        if (path == null || path.isBlank()) {
            throw new IllegalArgumentException(fieldName + " must not be blank");
        }
        return path.trim();
    }

    private static String requireName(String name, String fieldName) {
        if (name == null || name.isBlank() || name.contains("/")) {
            throw new IllegalArgumentException(fieldName + " must be a single non-blank path segment");
        }
        return name.trim();
    }
}
