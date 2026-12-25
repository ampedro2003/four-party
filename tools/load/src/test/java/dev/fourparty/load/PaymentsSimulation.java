package dev.fourparty.load;

import static io.gatling.javaapi.core.CoreDsl.StringBody;
import static io.gatling.javaapi.core.CoreDsl.constantUsersPerSec;
import static io.gatling.javaapi.core.CoreDsl.csv;
import static io.gatling.javaapi.core.CoreDsl.exec;
import static io.gatling.javaapi.core.CoreDsl.incrementUsersPerSec;
import static io.gatling.javaapi.core.CoreDsl.jsonPath;
import static io.gatling.javaapi.core.CoreDsl.percent;
import static io.gatling.javaapi.core.CoreDsl.randomSwitch;
import static io.gatling.javaapi.core.CoreDsl.responseTimeInMillis;
import static io.gatling.javaapi.core.CoreDsl.rampUsersPerSec;
import static io.gatling.javaapi.core.CoreDsl.scenario;
import static io.gatling.javaapi.http.HttpDsl.http;
import static io.gatling.javaapi.http.HttpDsl.status;

import io.gatling.javaapi.core.ChainBuilder;
import io.gatling.javaapi.core.FeederBuilder;
import io.gatling.javaapi.core.OpenInjectionStep;
import io.gatling.javaapi.core.ScenarioBuilder;
import io.gatling.javaapi.core.Session;
import io.gatling.javaapi.core.Simulation;
import io.gatling.javaapi.http.HttpProtocolBuilder;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicLong;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Card payments at the processor, the way a merchant's systems send them (PL6 design).
 *
 * <p>An open model: payments arrive at a set rate whatever the answers do, so a slow system shows as
 * latency rather than as a quietly lower request rate. Each arrival is one contactless payment on a
 * random seeded card for €0.50 to €5.00; an approved one is then captured (70%) or cancelled (30%).
 *
 * <p>System properties: {@code profile} ({@code ramp}, {@code steady} or {@code spike}), {@code cards} (the seeded
 * cards.csv), {@code baseUrl}, {@code merchantKey}; {@code hotShare}, the percentage of payments made on one
 * card ({@code hotCard}, a one-row cards file), measured apart as {@code authorize hot}; {@code merchants}, how
 * many of the seeded merchants ({@code merchantsFile}: code, key) to spread payments over, instead of all
 * on one; for ramp {@code start}, {@code step}, {@code steps}
 * and {@code stepSeconds} (payments per second, and how long each level lasts); for steady
 * {@code rate} and {@code seconds}, after a one-minute warm-up; for spike {@code rate} for a minute, then
 * {@code spike} for {@code spikeSeconds}, then {@code rate} again for {@code seconds}.
 */
public class PaymentsSimulation extends Simulation {

    private static String prop(String name, String fallback) {
        return System.getProperty(name, fallback);
    }

    private static int number(String name, int fallback) {
        return Integer.parseInt(prop(name, String.valueOf(fallback)));
    }

    private final HttpProtocolBuilder protocol = http.baseUrl(prop("baseUrl", "http://localhost:8082"))
            .contentTypeHeader("application/json")
            .acceptHeader("application/json")
            // One merchant backend with a connection pool, not a new connection per payment.
            .shareConnections();

    private final FeederBuilder<String> cards = csv(prop("cards", ".snapshot/cards.csv")).random();

    private static final int HOT_SHARE = number("hotShare", 0);

    /** The hot card: number, expMonth, expYear (seed.py makes it with a large balance and the highest limits). */
    private static final String[] HOT_CARD = HOT_SHARE == 0 ? null : readRows(prop("hotCard", ".snapshot/hot.csv")).get(0);

    /** The merchants' keys to spread payments over; just the default merchant's when there are none. */
    private static final List<String> KEYS = number("merchants", 0) == 0
            ? List.of(prop("merchantKey", "sk_dev_coffee_corner_change_me"))
            : readRows(prop("merchantsFile", ".snapshot/merchants.csv")).stream()
                    .limit(number("merchants", 0))
                    .map(row -> row[1])
                    .toList();

    private static List<String[]> readRows(String file) {
        try {
            return Files.readAllLines(Path.of(file)).stream()
                    .skip(1)
                    .filter(line -> !line.isBlank())
                    .map(line -> line.split(","))
                    .toList();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Chooses the merchant, and with {@code hotShare} percent chance swaps the fed card for the hot one. */
    private static Session choose(Session session) {
        ThreadLocalRandom random = ThreadLocalRandom.current();
        Session chosen = session.set("amount", amount())
                .set("key", "Bearer " + KEYS.get(random.nextInt(KEYS.size())))
                .set("hot", false);
        if (HOT_CARD != null && random.nextInt(100) < HOT_SHARE) {
            chosen = chosen.set("number", HOT_CARD[0])
                    .set("expMonth", HOT_CARD[1])
                    .set("expYear", HOT_CARD[2])
                    .set("hot", true);
        }
        return chosen;
    }

    /** Response times per request name, kept here because Gatling's report has no data file to read. */
    private static final Map<String, ConcurrentLinkedQueue<Long>> TIMES = new ConcurrentHashMap<>();

    private static final Map<String, AtomicLong> ERRORS = new ConcurrentHashMap<>();

    private static ChainBuilder record(String request) {
        return exec(session -> {
            String name = "authorize".equals(request) && session.getBoolean("hot") ? "authorize hot" : request;
            if (session.isFailed()) {
                ERRORS.computeIfAbsent(name, n -> new AtomicLong()).incrementAndGet();
                return session.markAsSucceeded();
            }
            TIMES.computeIfAbsent(name, n -> new ConcurrentLinkedQueue<>()).add(session.getLong("rt"));
            return session;
        });
    }

    private final ChainBuilder capture = exec(http("capture")
                    .post("/v1/payments/#{id}/capture")
                    .header("Authorization", "#{key}")
                    .header("Idempotency-Key", "#{randomUuid()}")
                    .check(status().is(200), responseTimeInMillis().saveAs("rt")))
            .exec(record("capture"));

    private final ChainBuilder cancel = exec(http("cancel")
                    .post("/v1/payments/#{id}/cancel")
                    .header("Authorization", "#{key}")
                    .header("Idempotency-Key", "#{randomUuid()}")
                    .check(status().is(200), responseTimeInMillis().saveAs("rt")))
            .exec(record("cancel"));

    private final ScenarioBuilder payments = scenario("payments")
            .feed(cards)
            .exec(PaymentsSimulation::choose)
            .exec(http("authorize")
                    .post("/v1/payments")
                    .header("Authorization", "#{key}")
                    .header("Idempotency-Key", "#{randomUuid()}")
                    .body(StringBody("""
                            {"amount": {"amountMinor": #{amount}, "currency": "EUR"},
                             "card": {"number": "#{number}", "expMonth": #{expMonth}, "expYear": #{expYear}},
                             "entryMode": "CONTACTLESS"}"""))
                    // A decline is an answer (201), not an error; only the status decides what follows.
                    .check(status().is(201), jsonPath("$.id").saveAs("id"), jsonPath("$.status").saveAs("status"),
                            responseTimeInMillis().saveAs("rt")))
            .exec(record("authorize"))
            .doIf(session -> "AUTHORIZED".equals(session.getString("status")))
            .then(randomSwitch().on(percent(70.0).then(capture), percent(30.0).then(cancel)));

    /**
     * €0.50 to €5.00, never ending in 13 cents: that amount is the neobank sandbox's switch for answering
     * late (NetworkController.LATE_ANSWER_CENTS), which the M1 demo uses to show a timeout. Left in, 1% of
     * payments would wait 3 s for the network to give up, by design, and hide the real latency.
     */
    private static int amount() {
        int amount = ThreadLocalRandom.current().nextInt(50, 501);
        return amount % 100 == 13 ? amount + 1 : amount;
    }

    private static List<OpenInjectionStep> injection() {
        return switch (prop("profile", "ramp")) {
            case "ramp" -> List.of(incrementUsersPerSec(number("step", 10))
                    .times(number("steps", 10))
                    .eachLevelLasting(Duration.ofSeconds(number("stepSeconds", 30)))
                    .separatedByRampsLasting(Duration.ofSeconds(5))
                    .startingFrom(number("start", 10)));
            case "steady" -> List.of(
                    rampUsersPerSec(1).to(number("rate", 50)).during(Duration.ofSeconds(60)),
                    constantUsersPerSec(number("rate", 50)).during(Duration.ofSeconds(number("seconds", 300))));
            // Normal traffic, a minute above the knee, then normal again: does the system come back?
            case "spike" -> List.of(
                    rampUsersPerSec(1).to(number("rate", 50)).during(Duration.ofSeconds(60)),
                    constantUsersPerSec(number("rate", 50)).during(Duration.ofSeconds(60)),
                    constantUsersPerSec(number("spike", 120)).during(Duration.ofSeconds(number("spikeSeconds", 60))),
                    constantUsersPerSec(number("rate", 50)).during(Duration.ofSeconds(number("seconds", 240))));
            default -> throw new IllegalArgumentException("profile is ramp, steady or spike");
        };
    }

    {
        setUp(payments.injectOpen(injection())).protocols(protocol);
    }

    /** Writes count, errors and percentiles per request to the file run.py reads ({@code timesFile}). */
    @Override
    public void after() {
        StringBuilder json = new StringBuilder("{");
        for (String name : new String[] {"authorize", "authorize hot", "capture", "cancel"}) {
            long[] times = TIMES.getOrDefault(name, new ConcurrentLinkedQueue<>()).stream()
                    .mapToLong(Long::longValue).sorted().toArray();
            long errors = ERRORS.getOrDefault(name, new AtomicLong()).get();
            json.append(json.length() > 1 ? "," : "").append('"').append(name).append("\":{\"count\":")
                    .append(times.length).append(",\"errors\":").append(errors);
            for (double p : new double[] {50, 95, 99, 99.9}) {
                json.append(",\"p").append(p == 99.9 ? "999" : String.valueOf((int) p)).append("\":")
                        .append(percentile(times, p));
            }
            json.append(",\"max\":").append(times.length == 0 ? 0 : times[times.length - 1]).append('}');
        }
        try {
            Files.writeString(Path.of(prop("timesFile", "target/times.json")), json.append('}'));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static long percentile(long[] sorted, double p) {
        if (sorted.length == 0) {
            return 0;
        }
        return sorted[Math.min(sorted.length - 1, (int) Math.ceil(p / 100 * sorted.length) - 1)];
    }
}
