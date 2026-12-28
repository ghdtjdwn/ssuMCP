package com.ssuai.domain.meal.connector;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.SocketTimeoutException;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.jsoup.HttpStatusException;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.select.Elements;
import org.jsoup.select.Selector.SelectorParseException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import com.ssuai.domain.meal.dto.MealClosure;
import com.ssuai.domain.meal.dto.MealClosureType;
import com.ssuai.domain.meal.dto.MealItem;
import com.ssuai.domain.meal.dto.MealResponse;
import com.ssuai.domain.meal.dto.MealRestaurant;
import com.ssuai.domain.meal.dto.MealType;
import com.ssuai.global.connector.ConnectorUserAgent;
import com.ssuai.global.exception.ConnectorException;
import com.ssuai.global.exception.ConnectorParseException;
import com.ssuai.global.exception.ConnectorTimeoutException;
import com.ssuai.global.exception.ConnectorUnavailableException;
import com.ssuai.global.exception.ErrorCode;

@Component
@ConditionalOnProperty(name = "ssuai.connector.meal", havingValue = "real")
class RealMealConnector implements MealConnector {

    private static final Logger log = LoggerFactory.getLogger(RealMealConnector.class);

    private static final String DEFAULT_MENU_URL = "https://soongguri.com/m/m_req/m_menu.php";
    private static final String USER_AGENT = ConnectorUserAgent.VALUE;
    private static final String ACCEPT_LANGUAGE = "ko-KR,ko;q=0.9";
    private static final String MENU_NAME_SELECTOR = "td.menu_nm";
    private static final String MENU_LIST_SELECTOR = "td.menu_list";
    private static final DateTimeFormatter MENU_DATE_FORMATTER = DateTimeFormatter.BASIC_ISO_DATE;
    private static final Pattern COMMA_SPLIT_PATTERN = Pattern.compile("\\s*,\\s*");
    private static final Pattern LINE_SPLIT_PATTERN = Pattern.compile("\\R+");
    private static final Pattern PRICE_SUFFIX_PATTERN = Pattern.compile("\\s*-\\s*\\d+(?:\\.\\d+)?\\s*$");
    private static final Pattern STAR_PREFIX_PATTERN = Pattern.compile("^★\\s*");
    private static final Pattern TRAILING_DASH_PATTERN = Pattern.compile("\\s*-\\s*$");
    private static final Pattern HANGUL_PATTERN = Pattern.compile("[가-힣]");
    private static final Pattern NOTICE_SENTENCE_PATTERN = Pattern.compile("니다\\.?$");
    private static final Set<String> NOTICE_LABELS = Set.of("제공일시", "메뉴 구성");
    private static final List<String> METADATA_MARKERS = List.of(
            "*알러지유발식품", "알러지유발식품", "*원산지", "원산지");
    // A holiday shown in place of the menu: only its name ("신정", "~신정 연휴~") or a greeting.
    // A one-line holiday special ("추석 특선", "크리스마스 디너") is food and stays a menu.
    private static final String HOLIDAY_WORDS =
            "신정|설날|설\\s*(?:연휴|명절)|구정|추석|한가위|성탄절?|크리스마스|새해|명절|연휴|대체\\s*공휴일"
                    + "|임시\\s*공휴일|삼일절|3\\.?1절|현충일|광복절|개천절|한글날|석가탄신일|부처님\\s*오신\\s*날|어린이날";
    private static final Pattern HOLIDAY_PATTERN = Pattern.compile(HOLIDAY_WORDS);
    private static final Pattern HOLIDAY_NAME_ONLY = Pattern.compile(
            "[~\\s\\p{Punct}]*(?:" + HOLIDAY_WORDS + "|설)(?:\\s*(?:연휴|휴무|휴업|휴일))*[~\\s\\p{Punct}]*");
    private static final Pattern SENTENCE_END = Pattern.compile("(?:요|다)[.!~?]*$");
    private static final int GREETING_MIN_WORDS = 4;
    private static final int MAX_REASON_CHARS = 40;
    private static final long DEFAULT_MIN_INTERVAL_MS = 1_000L;
    private static final int DEFAULT_TIMEOUT_MS = 10_000;

    private final String menuUrl;
    private final long minIntervalMs;
    private final int timeoutMs;
    private final ConcurrentMap<String, Object> rateLimitLocksByRcd = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Long> lastCallAtMsByRcd = new ConcurrentHashMap<>();

    @Autowired
    RealMealConnector() {
        this(DEFAULT_MENU_URL, DEFAULT_MIN_INTERVAL_MS, DEFAULT_TIMEOUT_MS);
    }

    RealMealConnector(String menuUrl, long minIntervalMs, int timeoutMs) {
        this.menuUrl = Objects.requireNonNull(menuUrl);
        this.minIntervalMs = Math.max(0L, minIntervalMs);
        this.timeoutMs = timeoutMs;
    }

    @Override
    public MealResponse fetchMeal(LocalDate date, MealRestaurant restaurant) {
        long startedAt = System.currentTimeMillis();
        String displayName = restaurant.displayName();

        try {
            waitForRateLimit(restaurant.code());

            Document document = Jsoup.connect(buildMenuUrl(restaurant.code(), date))
                    .userAgent(USER_AGENT)
                    .timeout(timeoutMs)
                    .header("Accept-Language", ACCEPT_LANGUAGE)
                    .get();

            List<MealItem> meals = parseMealItems(displayName, document, false);
            List<MealClosure> closures = parseClosures(displayName, document, !meals.isEmpty());

            if (meals.isEmpty() && closures.isEmpty()) {
                throw new ConnectorParseException();
            }

            log.debug("connector=meal status=ok restaurant={} date={} items={} closures={} ms={}",
                    displayName, date, meals.size(), closures.size(), elapsedMs(startedAt));
            return new MealResponse(date, meals, closures);
        } catch (SocketTimeoutException exception) {
            logFailure("timeout", displayName, date, startedAt);
            throw new ConnectorTimeoutException(exception);
        } catch (HttpStatusException exception) {
            logFailure("http_" + exception.getStatusCode(), displayName, date, startedAt);
            throw mapHttpStatus(exception);
        } catch (SelectorParseException exception) {
            logFailure("parse", displayName, date, startedAt);
            throw new ConnectorParseException(exception);
        } catch (ConnectorException exception) {
            logFailure(exception.getErrorCode().name().toLowerCase(Locale.ROOT),
                    displayName, date, startedAt);
            throw exception;
        } catch (IOException exception) {
            if (isTimeout(exception)) {
                logFailure("timeout", displayName, date, startedAt);
                throw new ConnectorTimeoutException(exception);
            }
            logFailure("unavailable", displayName, date, startedAt);
            throw new ConnectorUnavailableException(exception);
        }
    }

    static MealResponse parse(LocalDate date, String restaurant, Document document) {
        return new MealResponse(date, parseMealItems(restaurant, document, true));
    }

    private static List<MealItem> parseMealItems(String restaurant, Document document, boolean failOnEmptyRows) {
        Elements nameCells = document.select(MENU_NAME_SELECTOR);
        if (nameCells.isEmpty()) {
            if (failOnEmptyRows) {
                throw new ConnectorParseException();
            }
            return List.of();
        }

        List<MealItem> meals = new ArrayList<>();
        for (Element nameCell : nameCells) {
            String corner = normalizeWhitespace(nameCell.text());
            Optional<MealType> mealType = mealTypeForCorner(corner);
            if (mealType.isEmpty()) {
                continue;
            }

            Element menuCell = nameCell.nextElementSibling();
            if (menuCell == null || !menuCell.is(MENU_LIST_SELECTOR)) {
                throw new ConnectorParseException();
            }
            if (isClosureReason(menuCell.text()) || isHolidayNotice(menuCell)) {
                continue;
            }

            List<String> menu = extractMenu(menuCell);
            if (!menu.isEmpty()) {
                meals.add(new MealItem(restaurant, mealType.get(), corner, menu));
            }
        }

        if (meals.isEmpty() && failOnEmptyRows) {
            throw new ConnectorParseException();
        }

        return List.copyOf(meals);
    }

    private static final List<String> OFFICIAL_CLOSURE_KEYWORDS = List.of(
            "휴무", "어린이날", "공휴일", "운영하지", "운영 안");

    /** While the restaurant serves meals, a closed corner is reported by name and not as a closure. */
    private static List<MealClosure> parseClosures(String restaurant, Document document, boolean serving) {
        Set<MealClosure> closures = new LinkedHashSet<>();
        for (Element cell : document.select("tr > td[colspan=2], td.menu_list")) {
            String reason = normalizeWhitespace(cell.text());
            if (!isClosureReason(reason)) {
                if (!cell.is(MENU_LIST_SELECTOR) || !isHolidayNotice(cell)) {
                    continue;
                }
                reason = holidayReason(reason);
            }
            Element corner = cell.previousElementSibling();
            closures.add(serving && corner != null && corner.is(MENU_NAME_SELECTOR)
                    ? new MealClosure(restaurant, normalizeWhitespace(corner.text()) + ": " + reason,
                            MealClosureType.NO_MENU)
                    : new MealClosure(restaurant, reason, closureType(reason)));
        }
        return List.copyOf(closures);
    }

    private static MealClosureType closureType(String reason) {
        if (HOLIDAY_PATTERN.matcher(reason).find()) {
            return MealClosureType.CLOSED;
        }
        for (String keyword : OFFICIAL_CLOSURE_KEYWORDS) {
            if (reason.contains(keyword)) {
                return MealClosureType.CLOSED;
            }
        }
        return MealClosureType.NO_MENU;
    }

    private String buildMenuUrl(String restaurantCode, LocalDate date) {
        String separator = menuUrl.contains("?") ? "&" : "?";
        return menuUrl + separator + "rcd=" + restaurantCode + "&sdt=" + MENU_DATE_FORMATTER.format(date);
    }

    private void waitForRateLimit(String rcd) {
        Object lock = rateLimitLocksByRcd.computeIfAbsent(rcd, key -> new Object());
        synchronized (lock) {
            long now = System.currentTimeMillis();
            long lastCallAtMs = lastCallAtMsByRcd.getOrDefault(rcd, 0L);
            long waitMs = minIntervalMs - (now - lastCallAtMs);
            if (lastCallAtMs > 0L && waitMs > 0L) {
                try {
                    Thread.sleep(waitMs);
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                    throw new ConnectorUnavailableException(exception);
                }
            }
            lastCallAtMsByRcd.put(rcd, System.currentTimeMillis());
        }
    }

    private static List<String> extractMenu(Element menuCell) {
        Set<String> items = new LinkedHashSet<>();

        for (Element element : menuCell.getAllElements()) {
            String ownText = element.wholeOwnText();
            if (containsMetadataMarker(ownText)) {
                break;
            }
            addMenuTokens(items, ownText);
        }

        return List.copyOf(items);
    }

    private static void addMenuTokens(Set<String> items, String rawText) {
        String text = stripMetadata(rawText);
        for (String rawToken : LINE_SPLIT_PATTERN.split(text)) {
            String token = cleanMenuToken(rawToken);
            for (String splitToken : splitMenuToken(token)) {
                if (shouldKeepMenuToken(splitToken)) {
                    items.add(splitToken);
                }
            }
        }
    }

    private static List<String> splitMenuToken(String token) {
        if (!token.contains(",")) {
            return List.of(token);
        }
        return COMMA_SPLIT_PATTERN.splitAsStream(token)
                .map(RealMealConnector::normalizeWhitespace)
                .filter(value -> !value.isBlank())
                .toList();
    }

    private static String stripMetadata(String text) {
        int metadataIndex = -1;
        for (String marker : METADATA_MARKERS) {
            int index = text.indexOf(marker);
            if (index >= 0 && (metadataIndex < 0 || index < metadataIndex)) {
                metadataIndex = index;
            }
        }
        if (metadataIndex < 0) {
            return text;
        }
        return text.substring(0, metadataIndex);
    }

    private static String cleanMenuToken(String rawToken) {
        String token = STAR_PREFIX_PATTERN.matcher(normalizeWhitespace(rawToken)).replaceFirst("");
        token = PRICE_SUFFIX_PATTERN.matcher(token).replaceFirst("");
        token = TRAILING_DASH_PATTERN.matcher(token).replaceFirst("");
        return normalizeWhitespace(token);
    }

    private static boolean shouldKeepMenuToken(String token) {
        return !token.isBlank()
                && !token.startsWith("[")
                && !token.startsWith("*")
                && !token.startsWith("-")  // filters add-on items like "-면추가", "-삶은계란"
                // special-menu notice block: "제공일시: 12. 02.(수) 11:20~", "메뉴 구성", "... 특식 제공됩니다."
                && !token.startsWith(":")
                && !NOTICE_LABELS.contains(token)
                && !NOTICE_SENTENCE_PATTERN.matcher(token).find()
                && !token.contains("알러지")
                && !token.contains("원산지")
                && HANGUL_PATTERN.matcher(token).find();
    }

    private static boolean containsMetadataMarker(String text) {
        return METADATA_MARKERS.stream().anyMatch(text::contains);
    }

    private static boolean isClosureReason(String text) {
        return !text.isBlank()
                && (text.contains("쉽니다")
                || text.contains("휴무")
                || text.contains("공휴일")
                || text.contains("운영하지")
                || text.contains("운영 안"));
    }

    /**
     * A menu cell that only announces a holiday: the holiday's name alone (with 연휴/휴무 and
     * decoration), or a holiday greeting made only of sentences, never dish names.
     */
    private static boolean isHolidayNotice(Element menuCell) {
        String text = normalizeWhitespace(menuCell.text());
        if (HOLIDAY_NAME_ONLY.matcher(text).matches()) {
            return true;
        }
        if (!HOLIDAY_PATTERN.matcher(text).find()) {
            return false;
        }
        List<String> lines = extractMenu(menuCell);
        return lines.isEmpty()
                || (lines.stream().allMatch(line -> line.split(" ").length >= GREETING_MIN_WORDS)
                        && lines.stream().anyMatch(line -> SENTENCE_END.matcher(line).find()));
    }

    private static String holidayReason(String text) {
        String reason = text.replaceAll("^[~\\s]+|[~\\s]+$", "");
        if (reason.length() <= MAX_REASON_CHARS) {
            return reason;
        }
        Matcher matcher = HOLIDAY_PATTERN.matcher(reason);
        return matcher.find() ? matcher.group() + " 휴무" : reason.substring(0, MAX_REASON_CHARS);
    }

    private static Optional<MealType> mealTypeForCorner(String corner) {
        if (corner.equals("메뉴") || corner.contains("상시")) {
            return Optional.of(MealType.ALL_DAY);
        }
        if (corner.startsWith("조식")) {
            return Optional.of(MealType.BREAKFAST);
        }
        if (corner.startsWith("중식")) {
            return Optional.of(MealType.LUNCH);
        }
        if (corner.startsWith("석식")) {
            return Optional.of(MealType.DINNER);
        }
        return Optional.empty();
    }

    private static String normalizeWhitespace(String value) {
        return value.replace(' ', ' ')
                .replace('　', ' ')
                .replaceAll("\\s+", " ")
                .trim();
    }

    private static ConnectorException mapHttpStatus(HttpStatusException exception) {
        int statusCode = exception.getStatusCode();
        if (statusCode == 408 || statusCode == 504) {
            return new ConnectorTimeoutException(exception);
        }
        return new ConnectorUnavailableException(exception);
    }

    private static boolean isTimeout(IOException exception) {
        String message = exception.getMessage();
        return exception instanceof InterruptedIOException
                || (message != null && message.toLowerCase(Locale.ROOT).contains("timed out"));
    }

    private static long elapsedMs(long startedAt) {
        return System.currentTimeMillis() - startedAt;
    }


    private static void logFailure(String reason, String restaurant, LocalDate date, long startedAt) {
        log.warn("connector=meal status=fail restaurant={} date={} reason={} ms={}",
                restaurant, date, reason, elapsedMs(startedAt));
    }
}
