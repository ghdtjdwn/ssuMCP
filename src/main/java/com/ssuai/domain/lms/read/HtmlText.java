package com.ssuai.domain.lms.read;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Locale;
import java.util.Set;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.nodes.Node;
import org.jsoup.nodes.TextNode;
import org.jsoup.select.NodeFilter;
import org.jsoup.select.NodeTraversor;

/**
 * Turns an LMS HTML body (assignment description, announcement, syllabus) into plain text an LLM
 * can use, keeping what carries meaning: headings, paragraphs, nested lists, table rows, link
 * targets and image descriptions. Scripts, styles, forms, hidden elements and 1x1 tracking images
 * are dropped. Links are written out, never fetched; signed query strings are removed.
 *
 * <p>The walk is iterative (no recursion depth limit to hit) and checks a deadline, and every
 * regular expression here runs in linear time.
 */
public final class HtmlText {

    /** The conversion ran past its deadline. */
    public static final class DeadlineExceededException extends RuntimeException {
        DeadlineExceededException() {
            super("HTML conversion deadline exceeded", null, false, false);
        }
    }

    private static final Set<String> DROPPED = Set.of(
            "script", "style", "noscript", "template", "svg", "head", "form", "input", "button", "select",
            "textarea", "object", "embed", "canvas", "map");
    private static final Set<String> BLOCKS = Set.of(
            "p", "div", "section", "article", "header", "footer", "main", "aside", "nav", "figure",
            "figcaption", "address", "dl", "dt", "dd", "hr", "center");
    private static final Set<String> STRUCTURE = Set.of("ul", "ol", "table", "thead", "tbody", "tfoot", "tr");
    /** A query parameter whose name contains one of these makes the URL a capability: drop its query. */
    private static final String[] SIGNED_PARAMETER_PARTS = {
        "verifier", "token", "signature", "sig", "credential", "key", "policy", "auth", "x-amz-", "x-goog-"};
    private static final int DEADLINE_CHECK_EVERY = 1_024;
    /** Deeper lists keep this indentation, so the text stays linear in the size of the HTML. */
    private static final int MAX_INDENT = 8;

    private final StringBuilder out = new StringBuilder();
    private final long deadline;
    /** One counter per open list: 0 for an unordered list, the next number for an ordered one. */
    private final Deque<int[]> lists = new ArrayDeque<>();
    /** Output offsets where the open links and table cells started. */
    private final Deque<Integer> starts = new ArrayDeque<>();
    private int visited;

    private HtmlText(long deadline) {
        this.deadline = deadline;
    }

    /** Plain text of {@code html}; relative links resolve against {@code baseUrl}. */
    public static String toText(String html, String baseUrl) {
        return toText(html, baseUrl, Duration.ofSeconds(30));
    }

    /**
     * As {@link #toText(String, String)}, giving up with {@link DeadlineExceededException} once
     * {@code budget} has passed.
     */
    public static String toText(String html, String baseUrl, Duration budget) {
        if (html == null || html.isBlank()) {
            return "";
        }
        HtmlText text = new HtmlText(System.nanoTime() + budget.toNanos());
        Document document = Jsoup.parseBodyFragment(html, baseUrl == null ? "" : baseUrl);
        text.checkDeadline();
        NodeTraversor.filter(text.new Walker(), document.body());
        return text.out.toString()
                .replaceAll("(?<![ \\t])[ \\t]+\\n", "\n")
                .replaceAll("\\n{3,}", "\n\n")
                .strip();
    }

    private final class Walker implements NodeFilter {

        @Override
        public FilterResult head(Node node, int depth) {
            if (++visited % DEADLINE_CHECK_EVERY == 0) {
                checkDeadline();
            }
            if (node instanceof TextNode text) {
                if (node.parent() instanceof Element parent && STRUCTURE.contains(parent.normalName())) {
                    return FilterResult.SKIP_ENTIRELY;
                }
                text(text);
                return FilterResult.CONTINUE;
            }
            if (!(node instanceof Element element)) {
                return FilterResult.CONTINUE;
            }
            String tag = element.normalName();
            if ("body".equals(tag)) {
                return FilterResult.CONTINUE;
            }
            if (DROPPED.contains(tag) || hidden(element) || misplaced(element)) {
                return FilterResult.SKIP_ENTIRELY;
            }
            switch (tag) {
                case "br" -> out.append('\n');
                case "h1", "h2", "h3", "h4", "h5", "h6" -> {
                    block();
                    out.append("#".repeat(tag.charAt(1) - '0')).append(' ');
                }
                case "ul", "ol" -> {
                    if (lists.isEmpty()) {
                        block();
                    } else {
                        lineStart(); // a nested list continues its parent item without a blank line
                    }
                    lists.push(new int[] {"ol".equals(tag) ? 1 : 0});
                }
                case "li" -> {
                    lineStart();
                    int[] counter = lists.peek();
                    out.append("  ".repeat(Math.min(MAX_INDENT, lists.size() - 1)))
                            .append(counter == null || counter[0] == 0 ? "- " : counter[0]++ + ". ");
                }
                case "table" -> block();
                case "tr" -> {
                    lineStart();
                    out.append('|');
                }
                case "td", "th" -> starts.push(out.length());
                case "blockquote" -> {
                    block();
                    out.append("> ");
                }
                case "pre" -> {
                    block();
                    out.append(element.wholeText());
                    block();
                    return FilterResult.SKIP_ENTIRELY;
                }
                case "a" -> starts.push(out.length());
                case "img" -> image(element);
                case "iframe", "video", "audio" -> {
                    String src = safeUrl(element.absUrl("src"));
                    out.append(src == null ? "[삽입 콘텐츠]" : "[삽입 콘텐츠: " + src + "]");
                    return FilterResult.SKIP_ENTIRELY;
                }
                default -> {
                    if (BLOCKS.contains(tag)) {
                        block();
                    }
                }
            }
            return FilterResult.CONTINUE;
        }

        @Override
        public FilterResult tail(Node node, int depth) {
            if (!(node instanceof Element element)) {
                return FilterResult.CONTINUE;
            }
            String tag = element.normalName();
            switch (tag) {
                case "h1", "h2", "h3", "h4", "h5", "h6", "table", "blockquote" -> block();
                case "ul", "ol" -> {
                    lists.pop();
                    if (lists.isEmpty()) {
                        block();
                    }
                }
                case "td", "th" -> {
                    int start = starts.pop();
                    String cell = out.substring(start).strip().replaceAll("\\s+", " ");
                    out.setLength(start);
                    out.append(' ').append(cell).append(" |");
                }
                case "a" -> link(element, starts.pop());
                default -> {
                    if (BLOCKS.contains(tag)) {
                        block();
                    }
                }
            }
            return FilterResult.CONTINUE;
        }
    }

    /** Only items in lists and only rows and cells in tables are written (text between them is layout). */
    private static boolean misplaced(Element element) {
        if (!(element.parent() instanceof Element parent)) {
            return false;
        }
        String tag = element.normalName();
        return switch (parent.normalName()) {
            case "ul", "ol" -> !"li".equals(tag);
            case "tr" -> !"td".equals(tag) && !"th".equals(tag);
            case "table", "thead", "tbody", "tfoot" ->
                    !Set.of("thead", "tbody", "tfoot", "tr").contains(tag);
            default -> false;
        };
    }

    /** Hidden content the student does not see (and that could carry instructions for the LLM). */
    private static boolean hidden(Element element) {
        if (element.hasAttr("hidden")) {
            return true;
        }
        String style = element.attr("style").toLowerCase(Locale.ROOT).replace(" ", "");
        return style.contains("display:none") || style.contains("visibility:hidden");
    }

    private void text(TextNode text) {
        String value = text.getWholeText().replaceAll("\\s+", " ");
        if (!value.isBlank() || (out.length() > 0 && !endsWithSpace())) {
            out.append(value.isBlank() ? " " : value);
        }
    }

    private void link(Element element, int start) {
        String label = out.substring(start).strip();
        String href = safeUrl(element.absUrl("href"));
        if (href == null && element.attr("href").toLowerCase(Locale.ROOT).startsWith("mailto:")) {
            href = element.attr("href");
        }
        if (href != null && !href.equals(label)) {
            out.append(label.isEmpty() ? href : " (" + href + ")");
        }
    }

    private void image(Element element) {
        if ("1".equals(element.attr("width").strip()) || "1".equals(element.attr("height").strip())) {
            return; // tracking pixel
        }
        String alt = element.attr("alt").strip();
        out.append(alt.isEmpty() ? "[이미지]" : "[이미지: " + alt + "]");
    }

    /** http(s) only; a URL carrying a signature, token or key loses its whole query string. */
    static String safeUrl(String url) {
        if (url == null || url.isBlank()) {
            return null;
        }
        try {
            URI uri = URI.create(url.strip());
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            if (!scheme.equals("http") && !scheme.equals("https")) {
                return null;
            }
            String query = uri.getRawQuery();
            if (query == null) {
                return uri.toString();
            }
            String base = uri.toString().substring(0, uri.toString().indexOf('?'));
            for (String parameter : query.split("&")) {
                String name = parameter.split("=", 2)[0].toLowerCase(Locale.ROOT);
                for (String part : SIGNED_PARAMETER_PARTS) {
                    if (name.contains(part)) {
                        return base;
                    }
                }
            }
            return uri.toString();
        } catch (IllegalArgumentException malformed) {
            return null;
        }
    }

    private void checkDeadline() {
        if (System.nanoTime() - deadline > 0) {
            throw new DeadlineExceededException();
        }
    }

    private void block() {
        lineStart();
        int length = out.length();
        if (length > 0 && !(length >= 2 && out.charAt(length - 1) == '\n' && out.charAt(length - 2) == '\n')) {
            out.append('\n');
        }
    }

    private void lineStart() {
        int end = out.length();
        while (end > 0 && out.charAt(end - 1) == ' ') {
            end--;
        }
        out.setLength(end);
        if (out.length() > 0 && out.charAt(out.length() - 1) != '\n') {
            out.append('\n');
        }
    }

    private boolean endsWithSpace() {
        char last = out.charAt(out.length() - 1);
        return last == ' ' || last == '\n';
    }
}
