package com.landvoigtit.ai.knowledge;

import com.landvoigtit.config.VoiceGatewayConfig;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.Stream;

/**
 * On-demand per-turn Markdown section retriever backed by the external filesystem.
 * Never preloads files into memory and runs all disk I/O off the Vert.x event loop.
 */
@ApplicationScoped
public class FileSystemMarkdownRetriever implements KnowledgeRetriever {

    private static final Logger LOG = Logger.getLogger(FileSystemMarkdownRetriever.class);
    private static final int MAX_HEADING_LEVEL = 6;

    private static final Comparator<MarkdownSection> MIN_HEAP_ORDER = Comparator
            .comparingDouble(MarkdownSection::score)
            .thenComparing(MarkdownSection::sourceFile, Comparator.reverseOrder())
            .thenComparing(MarkdownSection::headingPath, Comparator.reverseOrder());

    private static final Comparator<MarkdownSection> RESULT_ORDER = Comparator
            .comparingDouble(MarkdownSection::score).reversed()
            .thenComparing(MarkdownSection::sourceFile)
            .thenComparing(MarkdownSection::headingPath);

    private final VoiceGatewayConfig.KnowledgeConfig config;
    private final ExecutorService executor;

    @Inject
    public FileSystemMarkdownRetriever(final VoiceGatewayConfig gatewayConfig) {
        this(gatewayConfig.ai().knowledge());
    }

    public FileSystemMarkdownRetriever(final VoiceGatewayConfig.KnowledgeConfig config) {
        this.config = config;
        this.executor = Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("md-rag-", 0).factory());
    }

    @PreDestroy
    void shutdown() {
        executor.shutdownNow();
    }

    @Override
    public CompletionStage<List<MarkdownSection>> retrieve(final String query) {
        if (!config.enabled() || query == null || query.isBlank()) {
            return CompletableFuture.completedFuture(List.of());
        }
        final String dirConfig = config.directory().map(String::trim).orElse("");
        if (dirConfig.isEmpty()) {
            return CompletableFuture.completedFuture(List.of());
        }
        return CompletableFuture.supplyAsync(() -> scanDirectory(Path.of(dirConfig), query), executor);
    }

    private List<MarkdownSection> scanDirectory(final Path configuredDir, final String query) {
        final Set<String> queryTokens = MarkdownSectionScorer.tokenizeQuery(query);
        if (queryTokens.isEmpty()) {
            return List.of();
        }

        final Path root = configuredDir.toAbsolutePath().normalize();
        if (!Files.isDirectory(root)) {
            LOG.warnf("Markdown knowledge directory does not exist or is not a directory: %s", root);
            return List.of();
        }

        final int maxSections = Math.max(1, config.maxSections());
        final PriorityQueue<MarkdownSection> topSections = new PriorityQueue<>(maxSections + 1, MIN_HEAP_ORDER);
        final List<Path> markdownFiles = discoverMarkdownFiles(root);
        LOG.debugf("Scanning %d Markdown file(s) in %s for query tokens %s", markdownFiles.size(), root, queryTokens);

        for (final Path file : markdownFiles) {
            scanMarkdownFile(root, file, queryTokens, topSections, maxSections);
        }

        return applyContextBudget(topSections);
    }

    private List<Path> discoverMarkdownFiles(final Path root) {
        final int maxDepth = Math.max(1, config.maxDepth());
        try (Stream<Path> walk = Files.walk(root, maxDepth)) {
            return walk
                    .filter(path -> isEligibleMarkdownFile(root, path))
                    .sorted()
                    .toList();
        } catch (final IOException e) {
            LOG.warnf("Failed to walk Markdown knowledge directory %s: %s", root, e.getMessage());
            return List.of();
        }
    }

    private boolean isEligibleMarkdownFile(final Path root, final Path path) {
        if (!Files.isRegularFile(path) || Files.isSymbolicLink(path)) {
            return false;
        }
        final Path relative = root.relativize(path);
        for (final Path part : relative) {
            if (part.toString().startsWith(".")) {
                return false;
            }
        }
        final String fileName = path.getFileName().toString().toLowerCase(Locale.ROOT);
        if (!fileName.endsWith(".md")) {
            return false;
        }
        try {
            return Files.size(path) <= config.maxFileBytes();
        } catch (final IOException e) {
            return false;
        }
    }

    private void scanMarkdownFile(
            final Path root,
            final Path file,
            final Set<String> queryTokens,
            final PriorityQueue<MarkdownSection> topSections,
            final int maxSections) {
        final String sourceFile = root.relativize(file).toString().replace('\\', '/');
        final String defaultHeading = stripExtension(file.getFileName().toString());
        final String[] headingStack = new String[MAX_HEADING_LEVEL];
        final StringBuilder sectionBody = new StringBuilder();
        final int maxSectionChars = Math.max(100, config.maxSectionChars());

        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            boolean inFrontmatter = false;
            boolean inCodeFence = false;
            int lineNumber = 0;
            String line;

            while ((line = reader.readLine()) != null) {
                lineNumber++;
                final String trimmed = line.trim();

                if (lineNumber == 1 && "---".equals(trimmed)) {
                    inFrontmatter = true;
                    continue;
                }
                if (inFrontmatter) {
                    if ("---".equals(trimmed) || "...".equals(trimmed)) {
                        inFrontmatter = false;
                    }
                    continue;
                }

                if (trimmed.startsWith("```") || trimmed.startsWith("~~~")) {
                    inCodeFence = !inCodeFence;
                }

                final int headingLevel = inCodeFence ? 0 : parseHeadingLevel(line);
                if (headingLevel > 0) {
                    final String headingTitle = extractHeadingTitle(line, headingLevel);
                    if (!isSeparatorHeading(headingTitle)) {
                        evaluateAndOffer(sourceFile, buildHeadingPath(headingStack, defaultHeading),
                                sectionBody, queryTokens, topSections, maxSections);
                        sectionBody.setLength(0);
                        updateHeadingStack(headingStack, headingLevel, headingTitle);
                    }
                    continue;
                }

                appendLineBounded(sectionBody, line, maxSectionChars);
            }

            evaluateAndOffer(sourceFile, buildHeadingPath(headingStack, defaultHeading),
                    sectionBody, queryTokens, topSections, maxSections);
        } catch (final IOException e) {
            LOG.debugf("Skipping unreadable Markdown file %s: %s", sourceFile, e.getMessage());
        }
    }

    private void evaluateAndOffer(
            final String sourceFile,
            final String headingPath,
            final StringBuilder sectionBody,
            final Set<String> queryTokens,
            final PriorityQueue<MarkdownSection> topSections,
            final int maxSections) {
        final String content = sectionBody.toString().trim();
        if (content.isEmpty()) {
            return;
        }
        final double score = MarkdownSectionScorer.scoreSection(queryTokens, sourceFile, headingPath, content);
        if (score < config.minScore()) {
            return;
        }
        topSections.offer(new MarkdownSection(sourceFile, headingPath, content, score));
        if (topSections.size() > maxSections) {
            topSections.poll();
        }
    }

    private List<MarkdownSection> applyContextBudget(final PriorityQueue<MarkdownSection> topSections) {
        if (topSections.isEmpty()) {
            return List.of();
        }
        final List<MarkdownSection> ranked = new ArrayList<>(topSections);
        ranked.sort(RESULT_ORDER);

        final int maxContextChars = Math.max(200, config.maxContextChars());
        final List<MarkdownSection> selected = new ArrayList<>();
        int usedChars = 0;

        for (final MarkdownSection section : ranked) {
            final int remaining = maxContextChars - usedChars;
            if (remaining <= 0) {
                break;
            }
            if (section.content().length() <= remaining) {
                selected.add(section);
                usedChars += section.content().length();
            } else if (remaining >= 120) {
                final String truncated = section.content().substring(0, remaining - 3).trim() + "...";
                selected.add(new MarkdownSection(section.sourceFile(), section.headingPath(), truncated, section.score()));
                break;
            }
        }
        return List.copyOf(selected);
    }

    private static int parseHeadingLevel(final String line) {
        int level = 0;
        while (level < line.length() && level < MAX_HEADING_LEVEL && line.charAt(level) == '#') {
            level++;
        }
        if (level == 0 || level >= line.length() || line.charAt(level) != ' ') {
            return 0;
        }
        return level;
    }

    private static String extractHeadingTitle(final String line, final int level) {
        return line.substring(level + 1)
                .replace("**", "")
                .replace("\\.", ".")
                .trim();
    }

    private static boolean isSeparatorHeading(final String headingTitle) {
        if (headingTitle.isEmpty()) {
            return true;
        }
        for (int i = 0; i < headingTitle.length(); i++) {
            final char c = headingTitle.charAt(i);
            if (c != '-' && c != '_' && c != '*' && !Character.isWhitespace(c)) {
                return false;
            }
        }
        return true;
    }

    private static void updateHeadingStack(final String[] stack, final int level, final String title) {
        stack[level - 1] = title;
        for (int i = level; i < stack.length; i++) {
            stack[i] = null;
        }
    }

    private static String buildHeadingPath(final String[] stack, final String fallback) {
        final StringBuilder path = new StringBuilder();
        for (final String heading : stack) {
            if (heading != null && !heading.isBlank()) {
                if (!path.isEmpty()) {
                    path.append(" > ");
                }
                path.append(heading);
            }
        }
        return path.isEmpty() ? fallback : path.toString();
    }

    private static void appendLineBounded(final StringBuilder body, final String line, final int maxChars) {
        if (body.length() >= maxChars) {
            return;
        }
        if (!body.isEmpty()) {
            body.append('\n');
        }
        final int remaining = maxChars - body.length();
        if (line.length() <= remaining) {
            body.append(line);
        } else if (remaining > 0) {
            body.append(line, 0, remaining);
        }
    }

    private static String stripExtension(final String fileName) {
        final int dot = fileName.lastIndexOf('.');
        return dot > 0 ? fileName.substring(0, dot) : fileName;
    }
}
